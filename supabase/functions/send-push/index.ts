// Supabase Edge Function: send-push
// Free push sending for PingChat (Android / Firebase). The sender's phone
// calls this function; the function checks the sender may push to the
// recipient, looks the recipient's FCM token up server-side, then sends
// the push via FCM HTTP v1 with the Firebase service-account key.
//
// C3 (2026-12-05) — the old contract (POST { token, title, body }) let
// anyone with the public anon key send a fake push to ANY token, because
// the token came from the request body and profiles exposed every
// fcm_token. The new contract is POST { recipientId, title, body, data? }:
//   - The caller authenticates with their own USER session JWT
//     (Authorization: Bearer <access token>). The gateway already
//     verified the signature ("Verify JWT" is ON); this function decodes
//     the payload and requires role "authenticated" + a user UUID sub.
//     The anon key (role "anon") is rejected — it is public.
//   - The recipient's fcm_token is looked up HERE with the service_role
//     key (SUPABASE_SERVICE_ROLE_KEY) and never leaves the server.
//   - The sender may push only to (a) an accepted friend, (b) someone
//     sharing a conversation, or (c) someone they sent a pending friend
//     request to. Everyone else gets 403.
//   - Best-effort per-sender rate limit (30 / 60s, in-memory sliding
//     window). It is per-isolate, not a strict global limit.
//   - Requests that still send `token` get a 400 naming the new contract.
// Secrets (set in Supabase, NEVER in code or git):
//   FIREBASE_SERVICE_ACCOUNT_JSON — the whole service-account JSON for
//   project ping-chat-fcda6.
//   SUPABASE_URL / SUPABASE_SERVICE_ROLE_KEY — reserved vars, set by
//   Supabase automatically, NOT custom secrets.
// POST { recipientId, title, body, data? } -> { ok: true, name } or { error }
const PROJECT_ID = "ping-chat-fcda6";
const FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging";

// --- C3 limits ---
const TITLE_MAX = 200;
const BODY_MAX = 4000; // same cap as a chat message
const RATE_LIMIT_MAX = 30; // sends per sender per window
const RATE_LIMIT_WINDOW_MS = 60_000;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function b64url(bytes: Uint8Array): string {
  let s = "";
  bytes.forEach((b) => (s += String.fromCharCode(b)));
  return btoa(s).replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", "");
}

function b64urlDecode(s: string): string {
  const bytes = Uint8Array.from(
    atob(s.replaceAll("-", "+").replaceAll("_", "/")),
    (c) => c.charCodeAt(0),
  );
  return new TextDecoder().decode(bytes);
}

async function getAccessToken(sa: any): Promise<string> {
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: "RS256", typ: "JWT" };
  const claim = { iss: sa.client_email, scope: FCM_SCOPE, aud: "https://oauth2.googleapis.com/token", exp: now + 3600, iat: now };
  const enc = (o: unknown) => b64url(new TextEncoder().encode(JSON.stringify(o)));
  const unsigned = `${enc(header)}.${enc(claim)}`;
  const pem = sa.private_key.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replace(/\s/g, "");
  const raw = Uint8Array.from(atob(pem), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey("pkcs8", raw, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(unsigned));
  const jwt = `${unsigned}.${b64url(new Uint8Array(sig))}`;
  const res = await fetch("https://oauth2.googleapis.com/token", { method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" }, body: new URLSearchParams({ grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion: jwt }) });
  const j = await res.json();
  if (!j.access_token) { throw new Error("token exchange failed: " + JSON.stringify(j)); }
  return j.access_token;
}

/** Decode a JWT payload WITHOUT verifying (the gateway already verified
 *  the signature). Returns null when the token is not a JWT. */
function jwtPayload(token: string): Record<string, unknown> | null {
  const parts = token.split(".");
  if (parts.length !== 3) return null;
  try {
    return JSON.parse(b64urlDecode(parts[1])) as Record<string, unknown>;
  } catch {
    return null;
  }
}

// Best-effort per-sender rate limit: one in-memory window per isolate.
// Edge Functions run many isolates, so a determined sender could spread
// requests across them — this only stops casual abuse; the authz checks
// below are the real backstop. Old entries are pruned on every call so
// the map cannot grow without bound.
const rateLimits = new Map<string, number[]>();
function rateLimited(senderId: string): boolean {
  const now = Date.now();
  const hits = (rateLimits.get(senderId) ?? []).filter((t) => now - t < RATE_LIMIT_WINDOW_MS);
  if (hits.length >= RATE_LIMIT_MAX) {
    rateLimits.set(senderId, hits);
    return true;
  }
  hits.push(now);
  rateLimits.set(senderId, hits);
  return false;
}

function restHeaders(serviceRoleKey: string): Record<string, string> {
  return {
    apikey: serviceRoleKey,
    Authorization: `Bearer ${serviceRoleKey}`,
    "Content-Type": "application/json",
  };
}

async function restGet(url: string, serviceRoleKey: string): Promise<unknown> {
  const res = await fetch(url, { headers: restHeaders(serviceRoleKey) });
  if (!res.ok) throw new Error(`db lookup failed: ${res.status}`);
  return await res.json();
}

/** May the sender push to the recipient? (a) accepted friends either
 *  direction, (b) pending friend request FROM the sender, (c) they share
 *  a conversation (1-to-1 or group). Checked in that order — the cheap
 *  single-row queries first. */
async function mayPushTo(
  senderId: string,
  recipientId: string,
  supabaseUrl: string,
  serviceRoleKey: string,
): Promise<boolean> {
  const base = `${supabaseUrl}/rest/v1`;
  // (a) accepted friends, either direction.
  const friendsParams = new URLSearchParams({
    select: "id",
    status: "eq.accepted",
    limit: "1",
    or: `(and(requester_id.eq.${senderId},addressee_id.eq.${recipientId}),and(requester_id.eq.${recipientId},addressee_id.eq.${senderId}))`,
  });
  const friends = await restGet(
    `${base}/pingchat_friendships?${friendsParams}`,
    serviceRoleKey,
  ) as unknown[];
  if (friends.length > 0) return true;
  // (b) I sent them a pending friend request (friend-request push).
  const pendingParams = new URLSearchParams({
    select: "id",
    status: "eq.pending",
    limit: "1",
    requester_id: `eq.${senderId}`,
    addressee_id: `eq.${recipientId}`,
  });
  const pending = await restGet(
    `${base}/pingchat_friendships?${pendingParams}`,
    serviceRoleKey,
  ) as unknown[];
  if (pending.length > 0) return true;
  // (c) we share a conversation: my conversation ids, then does the
  // recipient sit in any of them? (limit 1000: nobody has that many.)
  const myConvs = await restGet(
    `${base}/pingchat_conversation_participants?${new URLSearchParams({ select: "conversation_id", user_id: `eq.${senderId}`, limit: "1000" })}`,
    serviceRoleKey,
  ) as { conversation_id: string }[];
  if (myConvs.length === 0) return false;
  const ids = myConvs.map((r) => r.conversation_id).join(",");
  const shared = await restGet(
    `${base}/pingchat_conversation_participants?${new URLSearchParams({ select: "conversation_id", limit: "1", user_id: `eq.${recipientId}`, conversation_id: `in.(${ids})` })}`,
    serviceRoleKey,
  ) as unknown[];
  return shared.length > 0;
}

/** The recipient's FCM token, looked up server-side (service_role
 *  bypasses RLS). Null when there is no row or no token — the caller
 *  must not distinguish the two. */
async function recipientToken(
  recipientId: string,
  supabaseUrl: string,
  serviceRoleKey: string,
): Promise<string | null> {
  const params = new URLSearchParams({ select: "fcm_token", id: `eq.${recipientId}` });
  const rows = await restGet(
    `${supabaseUrl}/rest/v1/pingchat_profiles?${params}`,
    serviceRoleKey,
  ) as { fcm_token: string | null }[];
  return rows[0]?.fcm_token ?? null;
}

function jsonError(error: string, status: number): Response {
  return new Response(JSON.stringify({ error }), { status, headers: { "Content-Type": "application/json" } });
}

Deno.serve(async (req) => {
  if (req.method !== "POST") { return new Response("Method not allowed", { status: 405 }); }
  try {
    let body: unknown;
    try {
      body = await req.json();
    } catch {
      return jsonError("invalid JSON body", 400);
    }
    if (body === null || typeof body !== "object" || Array.isArray(body)) {
      return jsonError("object body required", 400);
    }
    const b = body as Record<string, unknown>;
    // Old clients still send `token` — tell them the contract changed.
    if ("token" in b) {
      return jsonError("token is no longer accepted; send recipientId instead of token", 400);
    }
    const recipientId = typeof b.recipientId === "string" ? b.recipientId.trim() : "";
    const title = typeof b.title === "string" ? b.title.trim() : "";
    const msgBody = typeof b.body === "string" ? b.body.trim() : "";
    const data = b.data ?? {};
    if (!UUID_RE.test(recipientId)) return jsonError("recipientId must be a user id", 400);
    if (!title || title.length > TITLE_MAX) return jsonError("title required, max 200 chars", 400);
    if (!msgBody || msgBody.length > BODY_MAX) return jsonError("body required, max 4000 chars", 400);
    if (typeof data !== "object" || data === null || Array.isArray(data)) {
      return jsonError("data must be an object", 400);
    }
    // Authenticate: the gateway verified the signature; require a real
    // user session. The anon key has role "anon" and no user sub, so it
    // is rejected here even though it passes the gateway. Never trust a
    // sender id from the body.
    const auth = req.headers.get("Authorization") ?? "";
    const match = /^Bearer\s+(.+)$/.exec(auth);
    const payload = match ? jwtPayload(match[1]) : null;
    const senderId = payload?.sub;
    const role = payload?.role;
    const exp = typeof payload?.exp === "number" ? payload.exp : 0;
    if (
      role !== "authenticated" ||
      typeof senderId !== "string" ||
      !UUID_RE.test(senderId) ||
      (exp !== 0 && exp * 1000 <= Date.now())
    ) {
      return jsonError("a signed-in user token is required", 401);
    }
    if (senderId === recipientId) {
      return jsonError("cannot push to yourself", 400);
    }
    if (rateLimited(senderId)) {
      return jsonError("too many pushes, try again later", 429);
    }
    const supabaseUrl = Deno.env.get("SUPABASE_URL");
    const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
    if (!supabaseUrl || !serviceRoleKey) {
      return jsonError("server not configured", 500);
    }
    if (!await mayPushTo(senderId, recipientId, supabaseUrl, serviceRoleKey)) {
      return jsonError("not allowed to push to this user", 403);
    }
    const token = await recipientToken(recipientId, supabaseUrl, serviceRoleKey);
    if (!token) {
      return jsonError("recipient has no push token", 404);
    }
    const saJson = Deno.env.get("FIREBASE_SERVICE_ACCOUNT_JSON");
    if (!saJson) { return jsonError("server not configured", 500); }
    const sa = JSON.parse(saJson);
    const access = await getAccessToken(sa);
    const dataOut: Record<string, string> = {};
    for (const [k, v] of Object.entries(data as Record<string, unknown>)) { dataOut[k] = typeof v === "string" ? v : String(v); }
    dataOut.title = title;
    dataOut.body = msgBody;
    const fcm = await fetch(`https://fcm.googleapis.com/v1/projects/${PROJECT_ID}/messages:send`, { method: "POST", headers: { Authorization: `Bearer ${access}`, "Content-Type": "application/json" }, body: JSON.stringify({ message: { token, data: dataOut, android: { priority: "high" } } }) });
    const out = await fcm.json();
    if (!fcm.ok) { return new Response(JSON.stringify({ error: out }), { status: fcm.status }); }
    return new Response(JSON.stringify({ ok: true, name: out.name }), { headers: { "Content-Type": "application/json" } });
  } catch (e) { return new Response(JSON.stringify({ error: String(e) }), { status: 500 }); }
});
