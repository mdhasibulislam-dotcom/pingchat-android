-- ============================================================
-- 3.2.7 — profile view hardening (2026-12-05)
--
-- বাগ: pingchat_profiles_public view-তে private profile-এর online
-- NULL আসে (is_public = false হলে)। Client-এর Profile model-এ
-- online ছিল non-nullable Boolean — kotlinx.serialization-এ
-- explicit null থাকলে default কাজ করে না, পুরো list-এর decode
-- fail করে emptyList() ফেরত আসত। তাই All Users / All Friends
-- খালি দেখাত, যদিও ডাটাবেজে ৬ জন ইউজার আর accepted বন্ধুত্ব ছিল।
-- Client-এ online এখন nullable (Models.kt) — এই migration-টা
-- দ্বিতীয় সুরক্ষা: full_name কখনো NULL এলে '' হয়ে যাবে, যাতে
-- non-nullable String ফিল্ডেও একই সমস্যা আর না হয়।
-- Idempotent: আবার চালালে একই ফল।
-- ============================================================

CREATE OR REPLACE VIEW public.pingchat_profiles_public
WITH (security_invoker = true) AS
SELECT
  p.id,
  p.username,
  COALESCE(p.full_name, '') AS full_name,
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

-- যাচাই (SQL editor-এ, SET ROLE authenticated দিয়ে):
--   SELECT count(*) FROM pingchat_profiles_public;  → 6
--   SELECT username, online FROM pingchat_profiles_public
--     WHERE username = 'pingchat';  → online NULL (আগের মতোই)
