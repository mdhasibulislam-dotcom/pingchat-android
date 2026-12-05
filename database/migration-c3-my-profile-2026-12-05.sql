-- ============================================================
-- C3 — নিজের পুরো profile row পড়ার RPC (pingchat_my_profile)
--
-- কেন লাগে: migration-c3-complete-2026-12-05.sql-এর column revoke-এর
-- পর phone / fcm_token / date_of_birth base table থেকে NOBODY পড়তে
-- পারে — owner-ও না (column GRANT role-ভিত্তিক, row-ভিত্তিক না)।
-- কিন্তু নিজের phone/DOB নিজেরই লাগে (Edit Profile pre-fill, নিজের
-- Profile screen)। তাই এই RPC: SECURITY DEFINER হয়ে শুধু caller-এর
-- নিজের row ফেরত দেয় — অন্যের row কখনো না। client-এ loadOwnProfile()
-- (ProfileRepository.kt) এই RPC ডাকে, না পেলে public view-এ fallback
-- করে। §5-এর NOTE-এ যেটা "পরে যোগ করতে হবে" বলা ছিল, সেটাই এটা।
--
-- C5b-এর মতো: PUBLIC execute কাড়া, শুধু authenticated-কে দেওয়া।
-- Idempotent: আবার চালালে একই ফল।
-- ============================================================

CREATE OR REPLACE FUNCTION public.pingchat_my_profile()
RETURNS public.pingchat_profiles
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
  SELECT * FROM public.pingchat_profiles WHERE id = auth.uid();
$$;

REVOKE EXECUTE ON FUNCTION public.pingchat_my_profile() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.pingchat_my_profile() TO authenticated;

-- যাচাই (SQL editor-এ):
--   SELECT proname FROM pg_proc WHERE proname = 'pingchat_my_profile';
--     → ১ row (function আছে)
--   SELECT grantee, privilege_type FROM information_schema.routine_privileges
--     WHERE routine_name = 'pingchat_my_profile';
--     → শুধু authenticated-এর EXECUTE (PUBLIC নেই)
