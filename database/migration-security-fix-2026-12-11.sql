-- ============================================================
-- *** NOT YET APPLIED — STAGING ONLY (prepared 2026-12-11) ***
-- PingChat Android — backend security fix migration (pingchat_* schema)
-- Target (when Hasibul approves): Supabase project "hasibulialam's Project"
--   (tjsalnhtuqqigyhvgpnb), SQL Editor. Do NOT run before reading the
--   companion web file header: the two apps share this ONE project but
--   use DISJOINT table sets (Android: pingchat_*; web: unprefixed), so
--   BOTH files must run — neither one alone covers the project.
--
-- RUN ORDER: after ALL existing pingchat-android/database/*.sql files
--   (schema-supabase-v3.sql, every migration-v31x/v32x, fix-photo-viewonce,
--   migration-security-fix-2026-12-05, migration-c3-*, migration-3.2.7-*,
--   migration-username-login, migration-call-history, migration-message-kept,
--   migration-avatar-limit-10mb). This file is LAST. Never re-run an older
--   file after it (schema-supabase-v3.sql / fix-photo-viewonce.sql recreate
--   PUBLIC storage read policies and loose friendships/participants policies).
--   Companion: pingchat-web-migration-fix.sql — run it in the same session,
--   either order (disjoint tables; shared storage buckets/realtime topics
--   use distinct policy names and OR together by design).
-- IDEMPOTENT: safe to re-run (DROP POLICY IF EXISTS / CREATE OR REPLACE /
--   REVOKE+GRANT / guarded DO blocks).
--
-- WHY (live-verified 2026-12-11 vs repo): buckets covers/avatars PUBLIC,
--   stories/chat-photos/voice-messages private but 0 storage policies shown;
--   Security Advisor: 1 error (Security Definer View pingchat_profiles_public)
--   + 46 warnings (incl. Public/Signed-In Can Execute SECURITY DEFINER
--   Function); no RLS policy references the AAL claim. Several fixes below
--   re-assert what migration-security-fix-2026-12-05.sql already intended —
--   live state does not match it, so they are repeated here on purpose.
--
-- FIXES: (1) friendships RPC-only, pending-only start, recipient-only accept
--   (2) participants: no direct INSERT, update guard (role/membership frozen),
--   mark-read RPC (3) n/a here: onesignal_send_push is web file; Android push
--   DB fns pingchat_may_push/notify_pingchat_push are already service_role-only
--   live — left untouched except search_path hardening if present
--   (4) profiles: column grants re-asserted, view security_invoker + private
--   fields nulled for non-friends (5) calls: friend/shared-conversation +
--   block check on INSERT, caller/callee frozen on UPDATE (6) storage policies
--   for private buckets + own-folder writes on public buckets (7) SECURITY
--   DEFINER execute/search_path hardening (8) length/validation + server-set
--   created_at/deleted_by (9) realtime.messages policies incl. call:<callId>,
--   calls-offers, calls-status (missing in repo SQL) (10) MFA AAL: OPTIONAL,
--   commented out at the end — design decision, NOT enabled.
-- ROLLBACK: commented section at the end of this file.
-- ============================================================

BEGIN;

-- ------------------------------------------------------------
-- §0. Helpers (re-asserted from migration-security-fix-2026-12-05 §0;
--     pingchat_is_conversation_participant / pingchat_is_friend_or_self
--     from schema-supabase-v3.sql / migration-v310-stories.sql)
-- ------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.pingchat_is_blocked(p_blocker_id uuid, p_blocked_id uuid)
RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public
AS $$
  SELECT EXISTS (SELECT 1 FROM public.pingchat_blocks
                 WHERE blocker_id = p_blocker_id AND blocked_id = p_blocked_id);
$$;

CREATE OR REPLACE FUNCTION public.pingchat_shares_conversation_with(p_user_id uuid)
RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public
AS $$
  SELECT EXISTS (
    SELECT 1 FROM public.pingchat_conversation_participants p1
    JOIN public.pingchat_conversation_participants p2
      ON p2.conversation_id = p1.conversation_id
    WHERE p1.user_id = auth.uid() AND p2.user_id = p_user_id);
$$;

CREATE OR REPLACE FUNCTION public.pingchat_is_friend_or_self(p_user_id uuid)
RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public
AS $$
  SELECT auth.uid() = p_user_id
    OR EXISTS (SELECT 1 FROM public.pingchat_friendships
               WHERE status = 'accepted'
                 AND ((requester_id = auth.uid() AND addressee_id = p_user_id)
                   OR (requester_id = p_user_id AND addressee_id = auth.uid())));
$$;

-- NEW: caller is a party of this call row (for call:<callId> realtime topic).
CREATE OR REPLACE FUNCTION public.pingchat_is_call_party(p_call_id uuid)
RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public
AS $$
  SELECT EXISTS (SELECT 1 FROM public.pingchat_calls
                 WHERE id = p_call_id
                   AND (caller_id = auth.uid() OR callee_id = auth.uid()));
$$;

-- ------------------------------------------------------------
-- §1. Friendships — RPC-only (pingchat_send_friend_request /
--     pingchat_respond_friend_request / pingchat_remove_friend keep working:
--     SECURITY DEFINER, they insert 'pending' and only the addressee can
--     accept/decline a pending row). Direct INSERT/UPDATE revoked, so a
--     client can no longer insert status='accepted' for a victim.
--     DELETE stays (cancel pending request; policy already pending+requester).
--     Source names: schema-supabase-v3.sql pingchat_friendships policies.
-- ------------------------------------------------------------
REVOKE INSERT, UPDATE ON public.pingchat_friendships FROM authenticated;
DROP POLICY IF EXISTS "pingchat_friendships_insert_requester" ON public.pingchat_friendships;
DROP POLICY IF EXISTS "pingchat_friendships_update_addressee" ON public.pingchat_friendships;
-- select/delete policies unchanged (pingchat_friendships_select_party,
-- pingchat_friendships_delete_requester).

-- ------------------------------------------------------------
-- §2. Conversation participants — membership only via
--     pingchat_get_or_create_conversation / pingchat_create_group /
--     pingchat_add_group_member (all SECURITY DEFINER). Direct INSERT
--     revoked; update-self policy kept (client updates last_read_at +
--     pin/mute/archive flags) but a guard trigger freezes membership
--     columns (conversation_id, user_id, role) for direct updates.
--     Columns: schema-supabase-v3.sql + migration-v310-chat-features.sql
--     (is_pinned/pinned_at/is_muted/muted_at/is_archived/archived_at)
--     + migration-v310-groups.sql (role).
-- ------------------------------------------------------------
REVOKE INSERT ON public.pingchat_conversation_participants FROM authenticated;
REVOKE INSERT ON public.pingchat_conversations FROM authenticated;
DROP POLICY IF EXISTS "pingchat_participants_insert_self" ON public.pingchat_conversation_participants;
DROP POLICY IF EXISTS "pingchat_conversations_insert_auth" ON public.pingchat_conversations;

CREATE OR REPLACE FUNCTION public.pingchat_guard_participant_update()
RETURNS trigger LANGUAGE plpgsql SET search_path = public
AS $$
BEGIN
  -- SECURITY DEFINER RPCs run as the function owner (postgres), so group
  -- role changes via pingchat_make_group_admin etc. are unaffected.
  IF current_user = 'authenticated' AND (
       NEW.conversation_id IS DISTINCT FROM OLD.conversation_id
    OR NEW.user_id         IS DISTINCT FROM OLD.user_id
    OR NEW.role            IS DISTINCT FROM OLD.role
  ) THEN
    RAISE EXCEPTION 'participant membership/role cannot be changed directly';
  END IF;
  RETURN NEW;
END;
$$;
DROP TRIGGER IF EXISTS pingchat_guard_participant_update ON public.pingchat_conversation_participants;
CREATE TRIGGER pingchat_guard_participant_update
  BEFORE UPDATE ON public.pingchat_conversation_participants
  FOR EACH ROW EXECUTE FUNCTION public.pingchat_guard_participant_update();

-- Mark-read RPC (touches only last_read_at; server clock, so a skewed
-- device clock cannot move the watermark). Client may adopt later;
-- direct update of last_read_at still works meanwhile.
CREATE OR REPLACE FUNCTION public.pingchat_mark_conversation_read(p_conversation_id uuid)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = public
AS $$
BEGIN
  IF auth.uid() IS NULL THEN RAISE EXCEPTION 'not authenticated'; END IF;
  UPDATE public.pingchat_conversation_participants
     SET last_read_at = now()
   WHERE conversation_id = p_conversation_id AND user_id = auth.uid();
  IF NOT FOUND THEN RAISE EXCEPTION 'not a participant of this conversation'; END IF;
END;
$$;

-- ------------------------------------------------------------
-- §3. Profiles — private columns (phone, fcm_token, date_of_birth) never
--     readable via base table (column grants, migration-c3-complete);
--     own row via pingchat_my_profile() (migration-c3-my-profile).
--     View: security_invoker=true (fixes Advisor ERROR) and private-profile
--     detail fields nulled unless public / self / accepted friend.
--     Directory fields (username, full_name, avatar_url, cover, is_verified)
--     stay visible — that is the app design. All nulled columns are
--     nullable in the client Profile model, so decode cannot break.
--     Column list verified: schema-supabase-v3.sql + migration-v310-profile
--     + migration-v322-dob.
-- ------------------------------------------------------------
REVOKE SELECT ON public.pingchat_profiles FROM authenticated;
REVOKE SELECT ON public.pingchat_profiles FROM anon;
GRANT SELECT (
  id, username, full_name, bio, avatar_url, cover_photo_url,
  city, education, status_line, social_links, theme_color,
  is_public, online, last_seen, created_at, updated_at, is_verified
) ON public.pingchat_profiles TO authenticated;

-- DROP+CREATE (not OR REPLACE): the live view is flagged security-definer,
-- so its definition may differ from the repo's and OR REPLACE could fail
-- on column mismatch. Inside this transaction the swap is atomic.
DROP VIEW IF EXISTS public.pingchat_profiles_public;
CREATE VIEW public.pingchat_profiles_public
WITH (security_invoker = true) AS
SELECT
  p.id,
  p.username,
  COALESCE(p.full_name, '') AS full_name,
  CASE WHEN p.is_public OR public.pingchat_is_friend_or_self(p.id)
       THEN p.bio ELSE NULL END AS bio,
  p.avatar_url,
  p.cover_photo_url,
  CASE WHEN p.is_public OR public.pingchat_is_friend_or_self(p.id)
       THEN p.city ELSE NULL END AS city,
  CASE WHEN p.is_public OR public.pingchat_is_friend_or_self(p.id)
       THEN p.education ELSE NULL END AS education,
  CASE WHEN p.is_public OR public.pingchat_is_friend_or_self(p.id)
       THEN p.status_line ELSE NULL END AS status_line,
  CASE WHEN p.is_public OR public.pingchat_is_friend_or_self(p.id)
       THEN p.social_links ELSE NULL END AS social_links,
  CASE WHEN p.is_public OR public.pingchat_is_friend_or_self(p.id)
       THEN p.theme_color ELSE NULL END AS theme_color,
  p.is_public,
  CASE WHEN p.is_public OR public.pingchat_is_friend_or_self(p.id)
       THEN p.online ELSE NULL END AS online,
  CASE WHEN p.is_public OR public.pingchat_is_friend_or_self(p.id)
       THEN p.last_seen ELSE NULL END AS last_seen,
  p.created_at,
  p.updated_at,
  p.is_verified
FROM public.pingchat_profiles p;

ALTER VIEW public.pingchat_profiles_public SET (security_invoker = true);
REVOKE SELECT ON public.pingchat_profiles_public FROM PUBLIC, anon;
GRANT SELECT ON public.pingchat_profiles_public TO authenticated;
-- NOTE: bio/city/etc. are still column-granted on the base table (the
-- security_invoker view needs caller SELECT on them), so a direct API
-- query on pingchat_profiles can still read a private profile's bio.
-- Closing that fully needs the view/RPC to be the only read path
-- (revoke those columns + security-definer RPC) — client change first;
-- see report. phone/fcm_token/date_of_birth are fully closed already.

-- ------------------------------------------------------------
-- §4. Calls — INSERT: caller is self, callee is an accepted friend or
--     shares a conversation (group member), no block either way, starts
--     'ringing'. UPDATE guard: caller/callee/conversation/kind/offer frozen
--     for direct updates (status, answer_sdp, started/ended/duration stay
--     client-writable — CallRepository uses exactly those).
--     Columns: schema-supabase-v3.sql pingchat_calls.
-- ------------------------------------------------------------
DROP POLICY IF EXISTS "pingchat_calls_insert_caller" ON public.pingchat_calls;
CREATE POLICY "pingchat_calls_insert_caller" ON public.pingchat_calls
  FOR INSERT TO authenticated WITH CHECK (
    caller_id = auth.uid()
    AND callee_id <> auth.uid()
    AND status = 'ringing'
    AND NOT public.pingchat_is_blocked(callee_id, auth.uid())
    AND NOT public.pingchat_is_blocked(auth.uid(), callee_id)
    AND (
      public.pingchat_is_friend_or_self(callee_id)
      OR public.pingchat_shares_conversation_with(callee_id)
    )
  );

CREATE OR REPLACE FUNCTION public.pingchat_guard_call_update()
RETURNS trigger LANGUAGE plpgsql SET search_path = public
AS $$
BEGIN
  IF current_user = 'authenticated' AND (
       NEW.id              IS DISTINCT FROM OLD.id
    OR NEW.conversation_id IS DISTINCT FROM OLD.conversation_id
    OR NEW.caller_id       IS DISTINCT FROM OLD.caller_id
    OR NEW.callee_id       IS DISTINCT FROM OLD.callee_id
    OR NEW.caller_name     IS DISTINCT FROM OLD.caller_name
    OR NEW.kind            IS DISTINCT FROM OLD.kind
    OR NEW.offer_sdp       IS DISTINCT FROM OLD.offer_sdp
    OR NEW.created_at      IS DISTINCT FROM OLD.created_at
  ) THEN
    RAISE EXCEPTION 'call parties/kind/offer cannot be changed directly';
  END IF;
  RETURN NEW;
END;
$$;
DROP TRIGGER IF EXISTS pingchat_guard_call_update ON public.pingchat_calls;
CREATE TRIGGER pingchat_guard_call_update
  BEFORE UPDATE ON public.pingchat_calls
  FOR EACH ROW EXECUTE FUNCTION public.pingchat_guard_call_update();

-- ------------------------------------------------------------
-- §5. Storage — private buckets stay private WITH policies (live shows
--     0 policies: signed URLs/downloads would all fail). Read: owner, or
--     someone sharing a conversation with the owner (chat media), or
--     friend-or-self (stories); never across a block. Write: own folder
--     only. Delete: owner, plus conversation participant for chat media
--     (view-once/consume cleanup by recipient via Storage API).
--     Public buckets avatars/covers: public read, own-folder write.
--     Policy names from schema-supabase-v3.sql §6, migration-v310-profile
--     (covers), migration-v310-stories (stories), security-fix §1 (read).
--     Web public-read names (voice_public_read/photo_public_read from
--     pingchat/database/schema.sql + fix-photo-viewonce.sql) dropped here
--     too — buckets are shared, a leftover public policy re-opens them.
-- ------------------------------------------------------------
UPDATE storage.buckets SET public = false
 WHERE id IN ('stories', 'chat-photos', 'voice-messages');
UPDATE storage.buckets SET public = true
 WHERE id IN ('avatars', 'covers');

DROP POLICY IF EXISTS "pingchat_photo_public_read" ON storage.objects;
DROP POLICY IF EXISTS "pingchat_voice_public_read" ON storage.objects;
DROP POLICY IF EXISTS "pingchat_stories_public_read" ON storage.objects;
DROP POLICY IF EXISTS "photo_public_read" ON storage.objects;
DROP POLICY IF EXISTS "voice_public_read" ON storage.objects;

-- chat-photos / voice-messages read (participant), regex-guarded cast.
DROP POLICY IF EXISTS "pingchat_photo_read_participant" ON storage.objects;
CREATE POLICY "pingchat_photo_read_participant" ON storage.objects
  FOR SELECT TO authenticated USING (
    bucket_id = 'chat-photos'
    AND CASE WHEN (storage.foldername(name))[1] ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
      THEN (storage.foldername(name))[1] = auth.uid()::text
        OR (public.pingchat_shares_conversation_with((storage.foldername(name))[1]::uuid)
            AND NOT public.pingchat_is_blocked(auth.uid(), (storage.foldername(name))[1]::uuid)
            AND NOT public.pingchat_is_blocked((storage.foldername(name))[1]::uuid, auth.uid()))
      ELSE false END
  );
DROP POLICY IF EXISTS "pingchat_voice_read_participant" ON storage.objects;
CREATE POLICY "pingchat_voice_read_participant" ON storage.objects
  FOR SELECT TO authenticated USING (
    bucket_id = 'voice-messages'
    AND CASE WHEN (storage.foldername(name))[1] ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
      THEN (storage.foldername(name))[1] = auth.uid()::text
        OR (public.pingchat_shares_conversation_with((storage.foldername(name))[1]::uuid)
            AND NOT public.pingchat_is_blocked(auth.uid(), (storage.foldername(name))[1]::uuid)
            AND NOT public.pingchat_is_blocked((storage.foldername(name))[1]::uuid, auth.uid()))
      ELSE false END
  );
-- stories read (friend-or-self).
DROP POLICY IF EXISTS "pingchat_stories_read_friend" ON storage.objects;
CREATE POLICY "pingchat_stories_read_friend" ON storage.objects
  FOR SELECT TO authenticated USING (
    bucket_id = 'stories'
    AND CASE WHEN (storage.foldername(name))[1] ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
      THEN public.pingchat_is_friend_or_self((storage.foldername(name))[1]::uuid)
        AND NOT public.pingchat_is_blocked(auth.uid(), (storage.foldername(name))[1]::uuid)
        AND NOT public.pingchat_is_blocked((storage.foldername(name))[1]::uuid, auth.uid())
      ELSE false END
  );

-- Own-folder write for every bucket (re-assert; names per bucket).
DO $$
DECLARE b text; p text;
BEGIN
  FOREACH b IN ARRAY ARRAY['avatars','covers','chat-photos','voice-messages','stories'] LOOP
    p := CASE b WHEN 'avatars' THEN 'pingchat_avatars'
                WHEN 'covers' THEN 'pingchat_covers'
                WHEN 'chat-photos' THEN 'pingchat_photo'
                WHEN 'voice-messages' THEN 'pingchat_voice'
                ELSE 'pingchat_stories' END;
    EXECUTE format('DROP POLICY IF EXISTS %I ON storage.objects', p || '_insert_own');
    EXECUTE format('CREATE POLICY %I ON storage.objects FOR INSERT TO authenticated
                    WITH CHECK (bucket_id = %L AND (storage.foldername(name))[1] = auth.uid()::text)',
                   p || '_insert_own', b);
    EXECUTE format('DROP POLICY IF EXISTS %I ON storage.objects', p || '_update_own');
    EXECUTE format('CREATE POLICY %I ON storage.objects FOR UPDATE TO authenticated
                    USING (bucket_id = %L AND (storage.foldername(name))[1] = auth.uid()::text)
                    WITH CHECK (bucket_id = %L AND (storage.foldername(name))[1] = auth.uid()::text)',
                   p || '_update_own', b, b);
    EXECUTE format('DROP POLICY IF EXISTS %I ON storage.objects', p || '_delete_own');
    EXECUTE format('CREATE POLICY %I ON storage.objects FOR DELETE TO authenticated
                    USING (bucket_id = %L AND (storage.foldername(name))[1] = auth.uid()::text)',
                   p || '_delete_own', b);
  END LOOP;
END $$;

-- Recipient/participant delete for chat media (consume cleanup).
DROP POLICY IF EXISTS "pingchat_photo_delete_participant" ON storage.objects;
CREATE POLICY "pingchat_photo_delete_participant" ON storage.objects
  FOR DELETE TO authenticated USING (
    bucket_id = 'chat-photos'
    AND CASE WHEN (storage.foldername(name))[1] ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
      THEN public.pingchat_shares_conversation_with((storage.foldername(name))[1]::uuid)
      ELSE false END
  );
DROP POLICY IF EXISTS "pingchat_voice_delete_participant" ON storage.objects;
CREATE POLICY "pingchat_voice_delete_participant" ON storage.objects
  FOR DELETE TO authenticated USING (
    bucket_id = 'voice-messages'
    AND CASE WHEN (storage.foldername(name))[1] ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
      THEN public.pingchat_shares_conversation_with((storage.foldername(name))[1]::uuid)
      ELSE false END
  );

-- Public read for avatars/covers only.
DROP POLICY IF EXISTS "pingchat_avatars_public_read" ON storage.objects;
CREATE POLICY "pingchat_avatars_public_read" ON storage.objects
  FOR SELECT TO public USING (bucket_id = 'avatars');
DROP POLICY IF EXISTS "pingchat_covers_public_read" ON storage.objects;
CREATE POLICY "pingchat_covers_public_read" ON storage.objects
  FOR SELECT TO public USING (bucket_id = 'covers');

-- ------------------------------------------------------------
-- §6. Messages validation + server-set columns.
--     INSERT policy = security-fix §10 (participant, blocks, media_url
--     domain, body <= 4000, deleted_by empty) + reply_to_id must belong
--     to the same conversation (cross-chat quote leak).
--     Guard trigger: on direct INSERT, created_at := now(),
--     deleted_by := '{}', consumed_at := NULL (client cannot backdate
--     or pre-delete for others). SECURITY DEFINER RPCs unaffected.
-- ------------------------------------------------------------
DROP POLICY IF EXISTS "pingchat_messages_insert_participant" ON public.pingchat_messages;
CREATE POLICY "pingchat_messages_insert_participant" ON public.pingchat_messages
  FOR INSERT TO authenticated WITH CHECK (
    sender_id = auth.uid()
    AND public.pingchat_is_conversation_participant(pingchat_messages.conversation_id)
    AND NOT EXISTS (
      SELECT 1 FROM public.pingchat_blocks b
      JOIN public.pingchat_conversation_participants p ON p.user_id = b.blocker_id
      WHERE p.conversation_id = pingchat_messages.conversation_id
        AND p.user_id <> auth.uid() AND b.blocked_id = auth.uid())
    AND NOT EXISTS (
      SELECT 1 FROM public.pingchat_blocks b
      JOIN public.pingchat_conversation_participants p ON p.user_id = b.blocked_id
      WHERE p.conversation_id = pingchat_messages.conversation_id
        AND p.user_id <> auth.uid() AND b.blocker_id = auth.uid())
    AND (media_url IS NULL
         OR media_url LIKE 'https://tjsalnhtuqqigyhvgpnb.supabase.co/storage/v1/object/%')
    AND char_length(body) <= 4000
    AND COALESCE(deleted_by, '{}') = '{}'
    AND (reply_to_id IS NULL OR EXISTS (
           SELECT 1 FROM public.pingchat_messages r
           WHERE r.id = reply_to_id
             AND r.conversation_id = pingchat_messages.conversation_id))
  );

CREATE OR REPLACE FUNCTION public.pingchat_guard_message_insert()
RETURNS trigger LANGUAGE plpgsql SET search_path = public
AS $$
BEGIN
  IF current_user = 'authenticated' THEN
    NEW.created_at := now();
    NEW.deleted_by := '{}';
    NEW.consumed_at := NULL;
  END IF;
  RETURN NEW;
END;
$$;
DROP TRIGGER IF EXISTS pingchat_guard_message_insert ON public.pingchat_messages;
CREATE TRIGGER pingchat_guard_message_insert
  BEFORE INSERT ON public.pingchat_messages
  FOR EACH ROW EXECUTE FUNCTION public.pingchat_guard_message_insert();

-- Username format (guarded like security-fix §9: skipped if legacy rows
-- would violate it — then fix those rows by hand first).
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint
                 WHERE conname = 'pingchat_profiles_username_lowercase')
     AND NOT EXISTS (SELECT 1 FROM public.pingchat_profiles
                     WHERE username <> lower(username)
                        OR username !~ '^[a-z0-9_]{3,20}$') THEN
    ALTER TABLE public.pingchat_profiles
      ADD CONSTRAINT pingchat_profiles_username_lowercase
      CHECK (username = lower(username) AND username ~ '^[a-z0-9_]{3,20}$');
  END IF;
END $$;

-- ------------------------------------------------------------
-- §7. SECURITY DEFINER hardening — every pingchat_* function:
--     search_path pinned; EXECUTE revoked from PUBLIC and anon;
--     re-granted to authenticated EXCEPT server-only functions
--     (cron cleanups, trigger fns, dead consume, push helpers if present).
--     The 2 login functions keep anon (username login happens logged-out;
--     known trade-off, migration-username-login.sql).
--     "Signed-In Can Execute" Advisor warnings for client RPCs are
--     expected and remain — each RPC checks auth.uid() internally.
-- ------------------------------------------------------------
DO $$
DECLARE
  r record;
  v_server_only text[] := ARRAY[
    'pingchat_cleanup_auto_delete','pingchat_cleanup_expired_media',
    'pingchat_cleanup_expired_stories','pingchat_cleanup_inactive_accounts',
    'pingchat_on_message_created','pingchat_set_updated_at',
    'pingchat_guard_conversation_preview','pingchat_guard_participant_update',
    'pingchat_guard_call_update','pingchat_guard_message_insert',
    'pingchat_consume_voice_message',
    'pingchat_may_push','notify_pingchat_push'];
  v_anon_ok text[] := ARRAY[
    'pingchat_is_username_available','pingchat_email_for_username'];
BEGIN
  FOR r IN
    SELECT p.proname, pg_get_function_identity_arguments(p.oid) AS args,
           p.proconfig
    FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
      AND (p.proname LIKE 'pingchat\_%' ESCAPE '\'
           OR p.proname = 'notify_pingchat_push')
  LOOP
    -- Pin search_path only where missing (some functions legitimately
    -- use public,storage / public,extensions — do not narrow those).
    IF r.proconfig IS NULL
       OR NOT EXISTS (SELECT 1 FROM unnest(r.proconfig) c
                      WHERE c LIKE 'search_path=%') THEN
      EXECUTE format('ALTER FUNCTION public.%I(%s) SET search_path = public',
                     r.proname, r.args);
    END IF;
    EXECUTE format('REVOKE EXECUTE ON FUNCTION public.%I(%s) FROM PUBLIC, anon',
                   r.proname, r.args);
    IF r.proname = ANY(v_server_only) THEN
      EXECUTE format('REVOKE EXECUTE ON FUNCTION public.%I(%s) FROM authenticated',
                     r.proname, r.args);
    ELSIF r.proname = ANY(v_anon_ok) THEN
      EXECUTE format('GRANT EXECUTE ON FUNCTION public.%I(%s) TO anon, authenticated',
                     r.proname, r.args);
    ELSE
      EXECUTE format('GRANT EXECUTE ON FUNCTION public.%I(%s) TO authenticated',
                     r.proname, r.args);
    END IF;
  END LOOP;
END $$;
-- pingchat_cleanup_expired_stories was GRANTed to authenticated in
-- migration-v310-stories.sql — the loop above revokes it (cron runs as
-- postgres and keeps working).

-- ------------------------------------------------------------
-- §8. Realtime private-channel authorization (realtime.messages).
--     Re-asserts security-fix §8, tightens calls:<userId> SELECT to the
--     owner only, and ADDS the topics the current client actually uses
--     but repo SQL never covered: call:<callId> (party only),
--     calls-offers / calls-status (feeds; row delivery is RLS-filtered).
--     NOTE: policies only bite on PRIVATE channels; dashboard
--     "Allow public access to channels" must be OFF to enforce, and that
--     breaks old app versions + the web app until they use private
--     channels — flip it only after client updates ship.
-- ------------------------------------------------------------
DROP POLICY IF EXISTS "pingchat_realtime_calls_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_calls_select" ON realtime.messages
  FOR SELECT TO authenticated USING (
    split_part(topic, ':', 1) = 'calls'
    AND split_part(topic, ':', 2) = auth.uid()::text);
DROP POLICY IF EXISTS "pingchat_realtime_calls_insert" ON realtime.messages;
CREATE POLICY "pingchat_realtime_calls_insert" ON realtime.messages
  FOR INSERT TO authenticated WITH CHECK (
    split_part(topic, ':', 1) = 'calls'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    AND split_part(topic, ':', 2)::uuid <> auth.uid()
    AND extension = 'broadcast'
    AND NOT public.pingchat_is_blocked(split_part(topic, ':', 2)::uuid, auth.uid()));

DROP POLICY IF EXISTS "pingchat_realtime_call_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_call_select" ON realtime.messages
  FOR SELECT TO authenticated USING (
    split_part(topic, ':', 1) = 'call'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    AND public.pingchat_is_call_party(split_part(topic, ':', 2)::uuid));
DROP POLICY IF EXISTS "pingchat_realtime_call_insert" ON realtime.messages;
CREATE POLICY "pingchat_realtime_call_insert" ON realtime.messages
  FOR INSERT TO authenticated WITH CHECK (
    split_part(topic, ':', 1) = 'call'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    AND extension = 'broadcast'
    AND public.pingchat_is_call_party(split_part(topic, ':', 2)::uuid));

DROP POLICY IF EXISTS "pingchat_realtime_room_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_room_select" ON realtime.messages
  FOR SELECT TO authenticated USING (
    split_part(topic, ':', 1) = 'room'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    AND public.pingchat_is_conversation_participant(split_part(topic, ':', 2)::uuid));
DROP POLICY IF EXISTS "pingchat_realtime_typing_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_typing_select" ON realtime.messages
  FOR SELECT TO authenticated USING (
    split_part(topic, ':', 1) = 'typing'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    AND public.pingchat_is_conversation_participant(split_part(topic, ':', 2)::uuid));
DROP POLICY IF EXISTS "pingchat_realtime_typing_insert" ON realtime.messages;
CREATE POLICY "pingchat_realtime_typing_insert" ON realtime.messages
  FOR INSERT TO authenticated WITH CHECK (
    split_part(topic, ':', 1) = 'typing'
    AND split_part(topic, ':', 2) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    AND extension = 'broadcast'
    AND public.pingchat_is_conversation_participant(split_part(topic, ':', 2)::uuid));

DROP POLICY IF EXISTS "pingchat_realtime_online_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_online_select" ON realtime.messages
  FOR SELECT TO authenticated USING (topic = 'online');
DROP POLICY IF EXISTS "pingchat_realtime_online_insert" ON realtime.messages;
CREATE POLICY "pingchat_realtime_online_insert" ON realtime.messages
  FOR INSERT TO authenticated WITH CHECK (topic = 'online');

DROP POLICY IF EXISTS "pingchat_realtime_feeds_select" ON realtime.messages;
CREATE POLICY "pingchat_realtime_feeds_select" ON realtime.messages
  FOR SELECT TO authenticated USING (
    topic IN ('messages-feed', 'friendships-feed', 'stories-feed',
              'calls-offers', 'calls-status'));

COMMIT;

-- ============================================================
-- §9. OPTIONAL — MFA AAL enforcement. *** DO NOT ENABLE YET ***
-- Design decision for Hasibul. Today MFA is a UI gate only: an AAL1
-- session (password known, TOTP not entered) passes every RLS policy.
-- Enforcing AAL2 in RLS is the real fix, BUT lockout risk is high:
--   * users WITH a verified TOTP factor who sign in on a client/flow
--     that never steps up to AAL2 (web app has no MFA step-up) would
--     lose ALL data access until they complete TOTP somewhere;
--   * a lost authenticator = locked out of data, not just the app UI;
--   * every policy on every pingchat_* table must carry the check
--     (restrictive policy per table, below) or the gap remains.
-- Safe pattern: restrictive policy requiring AAL2 only when the user
-- HAS a verified factor (auth.mfa_factors), so non-MFA users are
-- unaffected. Test with one MFA test account first; ship web MFA
-- step-up before enabling. Sketch (commented, per table):
--
-- CREATE POLICY "pingchat_mfa_aal2" ON public.pingchat_messages
--   AS RESTRICTIVE FOR ALL TO authenticated
--   USING (
--     NOT EXISTS (SELECT 1 FROM auth.mfa_factors f
--                 WHERE f.user_id = auth.uid() AND f.status = 'verified')
--     OR (auth.jwt() ->> 'aal') = 'aal2')
--   WITH CHECK (
--     NOT EXISTS (SELECT 1 FROM auth.mfa_factors f
--                 WHERE f.user_id = auth.uid() AND f.status = 'verified')
--     OR (auth.jwt() ->> 'aal') = 'aal2');
-- ... repeat for pingchat_profiles, pingchat_conversations,
-- pingchat_conversation_participants, pingchat_friendships,
-- pingchat_calls, pingchat_blocks, pingchat_stories, storage.objects.
-- Rollback: DROP POLICY "pingchat_mfa_aal2" ON <each table>;
-- ============================================================

-- ============================================================
-- ROLLBACK (commented — run manually only if this migration breaks prod;
-- each line restores the pre-migration repo state, NOT a secure state):
--   GRANT INSERT, UPDATE ON public.pingchat_friendships TO authenticated;
--   GRANT INSERT ON public.pingchat_conversation_participants TO authenticated;
--   GRANT INSERT ON public.pingchat_conversations TO authenticated;
--   DROP TRIGGER pingchat_guard_participant_update ON public.pingchat_conversation_participants;
--   DROP TRIGGER pingchat_guard_call_update ON public.pingchat_calls;
--   DROP TRIGGER pingchat_guard_message_insert ON public.pingchat_messages;
--   -- storage/realtime: DROP POLICY <name> ON storage.objects / realtime.messages
--   --   for each policy created above (names are in §5/§8);
--   -- view: re-run migration-3.2.7-view-hardening-2026-12-05.sql;
--   -- function grants: re-run migration-security-fix-2026-12-05.sql §7.
-- ============================================================
