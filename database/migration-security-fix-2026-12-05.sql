-- ============================================================
-- PingChat Android — security / bug fix migration (2026-12-05)
-- Claude-এর full audit (5 Dec 2026) থেকে বাগের ফিক্স।
-- Target: https://tjsalnhtuqqigyhvgpnb.supabase.co ("hasibulialam's Project")
-- Run in: Supabase Dashboard > SQL Editor > New query. IDEMPOTENT —
-- safe to run again (DROP ... IF EXISTS / CREATE ... OR REPLACE /
-- ON CONFLICT / guarded DO blocks — আগের migration-গুলোর মতোই)।
--
-- এই ফাইলে যা আছে (Bangla comment-এ নম্বর দেওয়া):
--   C1  chat-photos / voice-messages / stories bucket private +
--       participant/friend-based SELECT policy + signed URL (client:
--       MediaUrls.kt — 1 ঘণ্টার signed URL, read-এর সময় resolve)।
--   C2  friendships-এ direct INSERT/UPDATE বন্ধ — শুধু RPC।
--   C3  fcm_token লুকানো — SQL-এর অংশটুকু এখানে COMMENT-OUT করা
--       আছে (এখন চালাবে না — নিচে §4 দেখো)।
--   C4  pingchat_profiles_public view — phone / fcm_token /
--       date_of_birth বাদ, private profile-এর online/last_seen NULL।
--   C5  delete_message_for_everyone-এ NULL-auth guard + সব RPC থেকে
--       PUBLIC execute তুলে নেওয়া (anon শুধু ২টা login function)।
--   C6  realtime.messages RLS + calls INSERT-এ block check।
--   M2  username lowercase + pattern CHECK + lower() unique index।
--   M6  messages INSERT-এ media_url domain check + body limit +
--       deleted_by খালি থাকতে হবে।
--   M7  participants-এ direct INSERT বন্ধ — শুধু RPC।
--   SMALL  conversations-এ direct INSERT বন্ধ; blocks SELECT শুধু
--       blocker-ই দেখবে; last-message preview guard trigger।
--
-- যা এই ফাইলে NEI (কারণসহ — রিপোর্টে বিস্তারিত আছে):
--   C7  OUTDATED — MCQ app আর এই project-এ নেই (4 Dec 2026 আলাদা
--       project pywbcfkggrxkkcjsjdot-এ গেছে); করার কিছু নেই।
--   M1  pingchat_email_for_username anon-এ খোলা রাখা হলো — login-এর
--       সময় caller anon থাকে বলে authenticated-only করলে login
--       ভাঙবে; এটা Supabase-এর documented pattern (রিপোর্ট দেখো)।
--   M5  view-once ইতিমধ্যে v3.1.0-এ তোলা হয়েছে; 7-day cleanup
--       (pingchat_cleanup_expired_media) + pg_cron আগেই আছে;
--       FLAG_SECURE client-side (MainActivity.kt)।
--   C4-এর "Confirm email OFF" দাবি ভুল — dashboard-এ Confirm email
--       ON আছে বলে 5 Dec 2026 live verify করা হয়েছে; এখানে কিছু
--       বদলানো হয়নি।
--
-- DEPLOY-এর পর dashboard-এ যা করতে হবে (এই ফাইলে হয় না):
--   1. Storage > buckets: chat-photos / voice-messages / stories
--      private হয়েছে কিনা দেখো (এই ফাইলই করে দেয় — শুধু verify)।
--   2. Realtime Settings > "Allow public access to channels" OFF করো
--      — তবে শুধু সব user নতুন app (v3.2.6+) আপডেট করার পর; OFF
--      করলে পুরনো app-এর (<=3.2.5) realtime একদম বন্ধ হয়ে যাবে।
--   3. Calls smoke test: ১টা audio + ১টা video call, offer/answer/
--      candidate/end সব ঠিক আছে কিনা; group rename + photo/voice
--      send + story upload/view/reply — নিচের §8-এর নোট দেখো।
-- ============================================================

-- ============================================================
-- §0. HELPER — block / conversation / live-call চেক
-- (SECURITY DEFINER, যাতে policy-র ভেতর থেকে RLS-এ না আটকায়;
--  আগের pingchat_is_conversation_participant-এর মতো pattern।)
-- ============================================================

-- C1/C6: p_blocker_id কি p_blocked_id-কে block করেছে?
CREATE OR REPLACE FUNCTION public.pingchat_is_blocked(p_blocker_id uuid, p_blocked_id uuid)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
  SELECT EXISTS (
    SELECT 1 FROM public.pingchat_blocks
    WHERE blocker_id = p_blocker_id AND blocked_id = p_blocked_id
  );
$$;
GRANT EXECUTE ON FUNCTION public.pingchat_is_blocked(uuid, uuid) TO authenticated;

-- C1: caller আর p_user_id কি একই conversation-এর participant?
-- (1-to-1 হোক বা group — photo/voice ফাইল দেখার অধিকার এটাই ঠিক করে।)
CREATE OR REPLACE FUNCTION public.pingchat_shares_conversation_with(p_user_id uuid)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
  SELECT EXISTS (
    SELECT 1 FROM public.pingchat_conversation_participants p1
    JOIN public.pingchat_conversation_participants p2
      ON p2.conversation_id = p1.conversation_id
    WHERE p1.user_id = auth.uid()
      AND p2.user_id = p_user_id
  );
$$;
GRANT EXECUTE ON FUNCTION public.pingchat_shares_conversation_with(uuid) TO authenticated;

-- C6: caller আর p_user_id-এর মধ্যে কি এখন live (ringing/accepted) call আছে?
CREATE OR REPLACE FUNCTION public.pingchat_has_live_call_with(p_user_id uuid)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
  SELECT EXISTS (
    SELECT 1 FROM public.pingchat_calls
    WHERE status IN ('ringing', 'accepted')
      AND ((caller_id = auth.uid() AND callee_id = p_user_id)
        OR (caller_id = p_user_id AND callee_id = auth.uid()))
  );
$$;
GRANT EXECUTE ON FUNCTION public.pingchat_has_live_call_with(uuid) TO authenticated;

-- ============================================================
-- §1. C1 — chat-photos / voice-messages / stories bucket PRIVATE
-- public SELECT policy তুলে participant/friend-based policy দেওয়া হলো।
-- avatars / covers bucket যেমন ছিল তেমনই public থাকবে (profile photo /
-- cover সবাই দেখে — এটাই design)।
-- লেখা (INSERT/UPDATE/DELETE, নিজের folder-এ) আগের মতোই আছে।
-- ============================================================

-- --- chat-photos: private + participant-only read ---
INSERT INTO storage.buckets (id, name, public)
VALUES ('chat-photos', 'chat-photos', false)
ON CONFLICT (id) DO UPDATE SET public = EXCLUDED.public;

DROP POLICY IF EXISTS "pingchat_photo_public_read" ON storage.objects;
-- আগের public read-এর বদলে: নিজের ফাইল, অথবা যার সাথে একই
-- conversation-এ আছি তার ফাইল — তবে block থাকলে কেউ কাউকে দেখবে না।
-- (signed URL দিয়ে পড়া হয় — MediaUrls.kt; URL ছাড়া সরাসরি
--  ডাউনলোড করতে গেলেও এই policy-ই চেক হয়।)
DROP POLICY IF EXISTS "pingchat_photo_read_participant" ON storage.objects;
CREATE POLICY "pingchat_photo_read_participant" ON storage.objects
  FOR SELECT TO authenticated USING (
    bucket_id = 'chat-photos'
    AND (
      (storage.foldername(name))[1] = auth.uid()::text
      OR (
        public.pingchat_shares_conversation_with((storage.foldername(name))[1]::uuid)
        AND NOT public.pingchat_is_blocked(auth.uid(), (storage.foldername(name))[1]::uuid)
        AND NOT public.pingchat_is_blocked((storage.foldername(name))[1]::uuid, auth.uid())
      )
    )
  );

-- --- voice-messages: private + participant-only read ---
INSERT INTO storage.buckets (id, name, public)
VALUES ('voice-messages', 'voice-messages', false)
ON CONFLICT (id) DO UPDATE SET public = EXCLUDED.public;

DROP POLICY IF EXISTS "pingchat_voice_public_read" ON storage.objects;
DROP POLICY IF EXISTS "pingchat_voice_read_participant" ON storage.objects;
CREATE POLICY "pingchat_voice_read_participant" ON storage.objects
  FOR SELECT TO authenticated USING (
    bucket_id = 'voice-messages'
    AND (
      (storage.foldername(name))[1] = auth.uid()::text
      OR (
        public.pingchat_shares_conversation_with((storage.foldername(name))[1]::uuid)
        AND NOT public.pingchat_is_blocked(auth.uid(), (storage.foldername(name))[1]::uuid)
        AND NOT public.pingchat_is_blocked((storage.foldername(name))[1]::uuid, auth.uid())
      )
    )
  );

-- --- stories: private + friend-or-self read (row policy-র মতোই) ---
INSERT INTO storage.buckets (id, name, public)
VALUES ('stories', 'stories', false)
ON CONFLICT (id) DO UPDATE SET public = EXCLUDED.public;

DROP POLICY IF EXISTS "pingchat_stories_public_read" ON storage.objects;
DROP POLICY IF EXISTS "pingchat_stories_read_friend" ON storage.objects;
CREATE POLICY "pingchat_stories_read_friend" ON storage.objects
  FOR SELECT TO authenticated USING (
    bucket_id = 'stories'
    AND public.pingchat_is_friend_or_self((storage.foldername(name))[1]::uuid)
    AND NOT public.pingchat_is_blocked(auth.uid(), (storage.foldername(name))[1]::uuid)
    AND NOT public.pingchat_is_blocked((storage.foldername(name))[1]::uuid, auth.uid())
  );

-- ============================================================
-- §2. C2 — friendships-এ direct INSERT/UPDATE বন্ধ, শুধু RPC
-- (send/respond/remove_friend RPC আছে; cancelFriendRequest direct
--  DELETE ব্যবহার করে — DELETE grant থাকছে।)
-- ============================================================

REVOKE INSERT, UPDATE ON public.pingchat_friendships FROM authenticated;

-- ============================================================
-- §3. M7 — participants-এ direct INSERT বন্ধ, শুধু RPC
-- (get_or_create_conversation + group RPC-গুলো SECURITY DEFINER —
--  তারাই participant row বানায়; client কোথাও direct INSERT করে না।)
-- ============================================================

REVOKE INSERT ON public.pingchat_conversation_participants FROM authenticated;

-- ============================================================
-- §4. SMALL — conversations-এ direct INSERT বন্ধ
-- (conversation বানায় শুধু get_or_create_conversation /
--  pingchat_create_group RPC; খালি conversation spam বন্ধ হবে।
--  UPDATE grant থাকছে — client সরাসরি last-message preview +
--  auto_delete আপডেট করে; নিচে §12-এর trigger সেটা গার্ড করে।)
-- ============================================================

REVOKE INSERT ON public.pingchat_conversations FROM authenticated;

-- ============================================================
-- §5. C3 — fcm_token লুকানো (এখন চালাবে না — COMMENT-OUT)
-- কেন এখন না: client-এর ৫ জায়গা (CallManager.startCall,
-- ChatViewModel.notifyPeer, ChatScreen, NotificationReplyReceiver,
-- PeopleViewModel) peer-এর fcm_token পড়ে push পাঠায়। এই revoke
-- চালালে push ভাঙবে। সিকোয়েন্স:
--   ১. send-push Edge Function ঠিক করো (JWT verify + recipient ID
--      দিয়ে server-side token lookup + rate limit) — dashboard-এর কাজ,
--      এই repo-তে function-এর source নেই।
--   ২. client push পাঠানো বন্ধ করে function-কে recipient ID দেবে।
--   ৩. তখন নিচের ব্লকটা uncomment করে চালাবে + client profile read
--      pingchat_profiles_public view-এ বদলাবে (§6)।
-- ============================================================
-- REVOKE SELECT ON public.pingchat_profiles FROM authenticated;
-- GRANT SELECT (
--   id, username, full_name, bio, avatar_url, cover_photo_url,
--   city, education, status_line, social_links, theme_color,
--   is_public, online, last_seen, created_at, updated_at,
--   is_verified
-- ) ON public.pingchat_profiles TO authenticated;
-- -- NOTE: phone / fcm_token / date_of_birth ইচ্ছে করেই বাদ —
-- -- ওগুলো শুধু নিজের row-তে লাগে (own profile read/write আলাদা
-- -- policy দিয়ে পরে যোগ করতে হবে)।

-- ============================================================
-- §6. C4 — public profile view (phone / fcm_token / DOB বাদ)
-- security_invoker: caller-এর RLS-ই চলবে; view শুধু safe column
-- দেখায়। private profile (is_public = false) হলে online/last_seen
-- NULL আসবে — is_public এখন DB-তেও enforce হয়, শুধু UI-তে না।
-- Client এখনও এই view ব্যবহার করে না — §5-এর ধাপ ২-৩ শেষ হলে
-- profile read-গুলো এই view-এ বদলাবে।
-- ============================================================

CREATE OR REPLACE VIEW public.pingchat_profiles_public
WITH (security_invoker = true) AS
SELECT
  p.id,
  p.username,
  p.full_name,
  p.bio,
  p.avatar_url,
  p.cover_photo_url,
  p.city,
  p.education,
  p.status_line,
  p.social_links,
  p.theme_color,
  p.is_public,
  CASE WHEN p.is_public THEN p.online ELSE NULL END AS online,
  CASE WHEN p.is_public THEN p.last_seen ELSE NULL END AS last_seen,
  p.created_at,
  p.updated_at,
  p.is_verified
FROM public.pingchat_profiles p;

GRANT SELECT ON public.pingchat_profiles_public TO authenticated;

-- ============================================================
-- §7. C5 — delete_message_for_everyone-এ NULL-auth guard +
-- সব RPC থেকে PUBLIC execute তুলে নেওয়া
-- ============================================================

-- C5a: auth.uid() NULL হলে আগের IF (v_sender <> auth.uid()) NULL
-- হতো — IF false ধরে DELETE চলত। এখন শুরুতেই guard।
CREATE OR REPLACE FUNCTION public.pingchat_delete_message_for_everyone(p_message_id uuid)
RETURNS text
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
  v_media text;
  v_sender uuid;
BEGIN
  IF auth.uid() IS NULL THEN
    RAISE EXCEPTION 'not authenticated';
  END IF;
  SELECT media_path, sender_id INTO v_media, v_sender
  FROM public.pingchat_messages WHERE id = p_message_id;
  IF NOT FOUND THEN RAISE EXCEPTION 'message not found'; END IF;
  IF v_sender <> auth.uid() THEN
    RAISE EXCEPTION 'only the sender can delete this message for everyone';
  END IF;
  DELETE FROM public.pingchat_messages WHERE id = p_message_id;
  RETURN v_media;
END;
$$;

-- C5b: Postgres-এ function default-এ PUBLIC execute পায় (explicit
-- GRANT TO authenticated সেটা কাড়ে না)। সব pingchat_* function থেকে
-- PUBLIC কাড়া হলো, তারপর নিচে explicit grant।
DO $$
DECLARE
  r record;
BEGIN
  FOR r IN
    SELECT p.proname, pg_get_function_identity_arguments(p.oid) AS args
    FROM pg_proc p
    JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
      AND p.proname LIKE 'pingchat\_%' ESCAPE '\'
  LOOP
    EXECUTE format('REVOKE EXECUTE ON FUNCTION public.%I(%s) FROM PUBLIC', r.proname, r.args);
  END LOOP;
END $$;

-- C5c: explicit re-grant — anon শুধু login-এর ২টা function-এ;
-- authenticated বাকি সব client function-এ। Denylist-এ যেগুলো আছে
-- সেগুলো client কখনও ডাকে না: pg_cron cleanup (postgres চালায়),
-- trigger function (trigger-ই চালায়), আর মৃত consume_voice_message
-- (v3.1.0-এ drop করা — ভুলেও আবার খুলবে না)।
GRANT EXECUTE ON FUNCTION public.pingchat_is_username_available(text) TO anon, authenticated;
GRANT EXECUTE ON FUNCTION public.pingchat_email_for_username(text) TO anon, authenticated;

DO $$
DECLARE
  r record;
  v_denylist text[] := ARRAY[
    'pingchat_cleanup_auto_delete',
    'pingchat_cleanup_expired_media',
    'pingchat_cleanup_expired_stories',
    'pingchat_cleanup_inactive_accounts',
    'pingchat_on_message_created',
    'pingchat_set_updated_at',
    'pingchat_consume_voice_message',
    'pingchat_guard_conversation_preview'
  ];
BEGIN
  FOR r IN
    SELECT p.proname, pg_get_function_identity_arguments(p.oid) AS args
    FROM pg_proc p
    JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
      AND p.proname LIKE 'pingchat\_%' ESCAPE '\'
      AND NOT (p.proname = ANY(v_denylist))
      AND p.proname NOT IN ('pingchat_is_username_available', 'pingchat_email_for_username')
  LOOP
    EXECUTE format('GRANT EXECUTE ON FUNCTION public.%I(%s) TO authenticated', r.proname, r.args);
  END LOOP;
END $$;

-- ============================================================
-- §8. C6 — Realtime RLS (realtime.messages) + calls INSERT-এ block check
-- Client সব channel এখন private=true দিয়ে খোলে (CallManager /
-- CallRepository / ChatRepository / FriendsRepository /
-- StoryRepository) — RLS ছাড়া private channel কাজ করে না।
--
-- সতর্কতা (smoke test-এর কারণ):
--  * calls topic-এ join/send ইচ্ছে করেই শিথিল রাখা হয়েছে (যেকোনো
--    authenticated user): caller ICE candidate পাঠায় call row
--    বানানোর আগেই (v2-র M3 bug — early candidate হারালে media
--    জোড়া লাগে না)। তাই calls channel-এ আসল spoof-বিরোধী
--    চেক client-side: onOffer DB row দিয়ে caller verify করে
--    (CallManager.kt), answer/candidate-এ callId + from চেক হয়।
--    এই policy anon-কে আটকায় + block করা user-কে আটকায়।
--  * room/typing-এ শুধু participant-ই join/send করতে পারে।
--  * messages-feed / friendships-feed / stories-feed-এ যেকোনো
--    authenticated user join করতে পারে — আসল row delivery-তে
--    table-এর RLS-ই ফিল্টার করে (নিজের conversation/friend/story
--    ছাড়া কিছু আসে না)।
--  * "online" presence-এ যেকোনো authenticated user join করতে পারে
--    (presence payload-এ শুধু id + নাম থাকে; per-peer visibility
--    UI-তে pingchat_get_privacy_visibility দিয়ে চেক হয়)।
-- Deploy-এর পর অবশ্যই: ১টা audio + ১টা video call, typing,
-- presence, feed — কিছু ভাঙলে এই §8-এর policy-গুলো DROP করে
-- rollback করা যাবে (নামগুলো নিচে দেওয়া আছে)।
-- ============================================================

-- NOTE (2026-12-05, verified live): RLS is ALREADY enabled on
-- realtime.messages (relrowsecurity = true), and the table is owned
-- by supabase_realtime_admin, NOT postgres — so the dashboard (which
-- runs as postgres) CANNOT run ALTER TABLE on it (42501). The ALTER
-- line that used to be here was removed; only the policies below
-- are needed, and CREATE POLICY on this table IS allowed for
-- postgres via supautils.

-- (GRANT লাইনও বাদ — authenticated-এর SELECT/INSERT/UPDATE
-- আগে থেকেই আছে, live দেখা হয়েছে 2026-12-05।)

-- --- calls:<userId> — join: যেকোনো authenticated user (উপরের নোট দেখো) ---
DROP POLICY IF EXISTS "pingchat_realtime_calls_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_calls_select" ON realtime.messages
  FOR SELECT TO authenticated USING (
    split_part(topic, ':', 1) = 'calls'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
  );

-- --- calls:<userId> — send: নিজের channel-এ নয় + callee আমাকে block করেনি ---
DROP POLICY IF EXISTS "pingchat_realtime_calls_insert" ON realtime.messages;
CREATE POLICY "pingchat_realtime_calls_insert" ON realtime.messages
  FOR INSERT TO authenticated WITH CHECK (
    split_part(topic, ':', 1) = 'calls'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    AND split_part(topic, ':', 2)::uuid <> auth.uid()
    AND extension = 'broadcast'
    AND NOT public.pingchat_is_blocked(split_part(topic, ':', 2)::uuid, auth.uid())
  );

-- --- room:<conversationId> — শুধু participant (Postgres Changes) ---
DROP POLICY IF EXISTS "pingchat_realtime_room_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_room_select" ON realtime.messages
  FOR SELECT TO authenticated USING (
    split_part(topic, ':', 1) = 'room'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    AND public.pingchat_is_conversation_participant(split_part(topic, ':', 2)::uuid)
  );

-- --- typing:<conversationId> — শুধু participant (broadcast) ---
DROP POLICY IF EXISTS "pingchat_realtime_typing_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_typing_select" ON realtime.messages
  FOR SELECT TO authenticated USING (
    split_part(topic, ':', 1) = 'typing'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    AND public.pingchat_is_conversation_participant(split_part(topic, ':', 2)::uuid)
  );
DROP POLICY IF EXISTS "pingchat_realtime_typing_insert" ON realtime.messages;
CREATE POLICY "pingchat_realtime_typing_insert" ON realtime.messages
  FOR INSERT TO authenticated WITH CHECK (
    split_part(topic, ':', 1) = 'typing'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    AND extension = 'broadcast'
    AND public.pingchat_is_conversation_participant(split_part(topic, ':', 2)::uuid)
  );

-- --- online (presence) — যেকোনো authenticated user ---
DROP POLICY IF EXISTS "pingchat_realtime_online_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_online_select" ON realtime.messages
  FOR SELECT TO authenticated USING (topic = 'online');
DROP POLICY IF EXISTS "pingchat_realtime_online_insert" ON realtime.messages;
CREATE POLICY "pingchat_realtime_online_insert" ON realtime.messages
  FOR INSERT TO authenticated WITH CHECK (topic = 'online');

-- --- feeds — যেকোনো authenticated user (row delivery table RLS ফিল্টার করে) ---
DROP POLICY IF EXISTS "pingchat_realtime_feeds_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_feeds_select" ON realtime.messages
  FOR SELECT TO authenticated USING (
    topic IN ('messages-feed', 'friendships-feed', 'stories-feed')
  );

-- --- C6: calls INSERT-এ block check (আগে শুধু caller_id = auth.uid() ছিল) ---
DROP POLICY IF EXISTS "pingchat_calls_insert_caller" ON public.pingchat_calls;
CREATE POLICY "pingchat_calls_insert_caller" ON public.pingchat_calls
  FOR INSERT TO authenticated WITH CHECK (
    caller_id = auth.uid()
    AND NOT public.pingchat_is_blocked(callee_id, auth.uid())
  );

-- ============================================================
-- §9. M2 — username lowercase + pattern (guarded: পুরনো ভুল row
-- থাকলে constraint বসবে না — তখন রিপোর্টে দেখে হাতে ঠিক করতে হবে)
-- ============================================================

DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'pingchat_profiles_username_lowercase'
  ) AND NOT EXISTS (
    SELECT 1 FROM public.pingchat_profiles
    WHERE username <> lower(username)
       OR username !~ '^[a-z0-9_]{3,20}$'
  ) THEN
    ALTER TABLE public.pingchat_profiles
      ADD CONSTRAINT pingchat_profiles_username_lowercase
      CHECK (username = lower(username) AND username ~ '^[a-z0-9_]{3,20}$');
  END IF;
END $$;

DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_indexes
    WHERE schemaname = 'public'
      AND indexname = 'pingchat_profiles_username_lower_unique'
  ) AND NOT EXISTS (
    SELECT lower(username) FROM public.pingchat_profiles
    GROUP BY lower(username) HAVING count(*) > 1
  ) THEN
    CREATE UNIQUE INDEX pingchat_profiles_username_lower_unique
      ON public.pingchat_profiles (lower(username));
  END IF;
END $$;

-- ============================================================
-- §10. M6 + SMALL — messages INSERT policy: media_url domain check,
-- body length limit, deleted_by খালি (আগের participant + block
-- চেকগুলো হুবহু রাখা হয়েছে — শুধু ৩টা শর্ত যোগ হলো)
-- ============================================================

DROP POLICY IF EXISTS "pingchat_messages_insert_participant" ON public.pingchat_messages;
CREATE POLICY "pingchat_messages_insert_participant" ON public.pingchat_messages
  FOR INSERT TO authenticated WITH CHECK (
    sender_id = auth.uid()
    AND public.pingchat_is_conversation_participant(pingchat_messages.conversation_id)
    AND NOT EXISTS (
      SELECT 1 FROM public.pingchat_blocks b
      JOIN public.pingchat_conversation_participants p ON p.user_id = b.blocker_id
      WHERE p.conversation_id = pingchat_messages.conversation_id
        AND p.user_id <> auth.uid()
        AND b.blocked_id = auth.uid()
    )
    AND NOT EXISTS (
      SELECT 1 FROM public.pingchat_blocks b
      JOIN public.pingchat_conversation_participants p ON p.user_id = b.blocked_id
      WHERE p.conversation_id = pingchat_messages.conversation_id
        AND p.user_id <> auth.uid()
        AND b.blocker_id = auth.uid()
    )
    -- M6: media_url শুধু নিজের Storage domain-এর URL হতে পারে
    -- (signed URL-ও এই pattern-এ মেলে: /object/sign/...; text
    --  message-এ media_url NULL থাকে)।
    AND (
      media_url IS NULL
      OR media_url LIKE 'https://tjsalnhtuqqigyhvgpnb.supabase.co/storage/v1/object/%'
    )
    -- M6: body length limit (chat message — 4000 যথেষ্ট; লম্বা paste
    -- পাঠাতে হলে এই সংখ্যাটা বাড়াতে হবে)।
    AND char_length(body) <= 4000
    -- SMALL: নতুন message-এ deleted_by বসানো যাবে না (খালি থাকবে)।
    AND COALESCE(deleted_by, '{}') = '{}'
  );

-- ============================================================
-- §11. SMALL — blocks SELECT শুধু blocker-ই দেখবে
-- (আগে blocked ব্যক্তিও দেখতে পেত সে blocked — এটাই leak ছিল।
--  Client-এ PrivacyRepository.amBlockedBy() এখন সবসময় false দেয়;
--  server-side block enforcement (RPC/policy) আগের মতোই আছে।)
-- ============================================================

DROP POLICY IF EXISTS "pingchat_blocks_select_party" ON public.pingchat_blocks;
CREATE POLICY "pingchat_blocks_select_party" ON public.pingchat_blocks
  FOR SELECT TO authenticated USING (blocker_id = auth.uid());

-- ============================================================
-- §12. SMALL — last-message preview guard trigger
-- RLS policy OLD/NEW তুলনা করতে পারে না, তাই trigger: direct
-- UPDATE-এ শুধু last_message* + auto_delete বদলাতে পারবে (client
-- এই ২টাই করে — ChatRepository.updateConversationPreview আর
-- PrivacyRepository.setConversationAutoDelete)। group_name /
-- group_avatar_url / is_group / created_by বদলাতে পারবে না।
-- SECURITY DEFINER RPC (pingchat_update_group) দিয়ে rename করলে
-- current_user 'postgres' হয়, তাই guard শুধু 'authenticated'
-- role-এর direct UPDATE-এ চলে — RPC ভাঙবে না।
-- ============================================================

CREATE OR REPLACE FUNCTION public.pingchat_guard_conversation_preview()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
  IF current_user = 'authenticated' AND (
    NEW.id IS DISTINCT FROM OLD.id
    OR NEW.created_at IS DISTINCT FROM OLD.created_at
    OR NEW.is_group IS DISTINCT FROM OLD.is_group
    OR NEW.group_name IS DISTINCT FROM OLD.group_name
    OR NEW.group_avatar_url IS DISTINCT FROM OLD.group_avatar_url
    OR NEW.created_by IS DISTINCT FROM OLD.created_by
  ) THEN
    RAISE EXCEPTION 'conversation fields other than the last-message preview and auto_delete cannot be changed directly';
  END IF;
  RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS pingchat_guard_conversation_preview ON public.pingchat_conversations;
CREATE TRIGGER pingchat_guard_conversation_preview
  BEFORE UPDATE ON public.pingchat_conversations
  FOR EACH ROW EXECUTE FUNCTION public.pingchat_guard_conversation_preview();

-- ============================================================
-- DONE. Verify in the dashboard:
--   Storage > buckets: chat-photos / voice-messages / stories = private;
--     avatars / covers = public (আগের মতো)।
--   Authentication > Policies > realtime.messages: উপরের 8টা policy আছে।
--   Database > Tables > pingchat_profiles_public view আছে।
--   SQL: SELECT * FROM storage.buckets WHERE id IN
--     ('chat-photos','voice-messages','stories'); → public = false.
-- Rollback (§8 ভাঙলে): DROP POLICY pingchat_realtime_* ON realtime.messages;
--   (RLS disable করা যাবে না — টেবিলের মালিক supabase_realtime_admin;
--   policy DROP-ই যথেষ্ট, RLS চালু থাকলেও policy না থাকলে কিছু আসে না।)
-- ============================================================
