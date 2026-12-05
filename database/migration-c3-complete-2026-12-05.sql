-- ============================================================
-- C3 — fcm_token লুকানো (migration-security-fix-2026-12-05.sql-এর
-- §5 ব্লক, এখানে আলাদা করে চালানোর জন্য)
--
-- কেন এতদিন চালানো হয়নি: client-এর ৬ জায়গা (CallManager.startCall,
-- ChatViewModel.notifyPeer, ChatScreen, NotificationReplyReceiver,
-- PeopleViewModel) peer-এর fcm_token পড়ে push পাঠাত। এই revoke
-- চালালে push ভাঙত। সিকোয়েন্স এখন শেষ:
--   ১. send-push Edge Function ঠিক হয়েছে (JWT verify + recipient ID
--      দিয়ে server-side token lookup + rate limit) —
--      supabase/functions/send-push/index.ts।
--   ২. client আর token পাঠায় না, recipient ID দেয় (PushSender.kt)।
--   ৩. client profile read বদলেছে: অন্যের profile
--      pingchat_profiles_public view থেকে, নিজেরটা pingchat_my_profile
--      RPC থেকে (database/migration-c3-my-profile-2026-12-05.sql)।
--      UPDATE/INSERT আগের মতোই base table-এ — শুধু SELECT বদলেছে।
--      (update/insert-এ RETURNING * ব্যবহার করলে চলবে না — সেটাও
--      client-এ ঠিক করা হয়েছে।)
--
-- যা করে: authenticated role থেকে pingchat_profiles-এর SELECT কেড়ে
-- শুধু safe column-গুলো ফেরত দেওয়া হলো। phone / fcm_token /
-- date_of_birth ইচ্ছে করেই বাদ — ওগুলো শুধু নিজের row-তে লাগে,
-- আর নিজের row পড়া হয় pingchat_my_profile RPC দিয়ে (আলাদা ফাইল)।
-- NOTE: column GRANT role-ভিত্তিক, row-ভিত্তিক না — owner-এরও এই
-- column-গুলো base table থেকে পড়া যাবে না; view/RPC-ই একমাত্র পথ।
-- Idempotent: আবার চালালে একই ফল (REVOKE/GRANT বারবার চালানো যায়)।
-- ============================================================

REVOKE SELECT ON public.pingchat_profiles FROM authenticated;
GRANT SELECT (
  id, username, full_name, bio, avatar_url, cover_photo_url,
  city, education, status_line, social_links, theme_color,
  is_public, online, last_seen, created_at, updated_at,
  is_verified
) ON public.pingchat_profiles TO authenticated;

-- যাচাই (SQL editor-এ, SET ROLE authenticated দিয়ে):
--   SELECT fcm_token FROM pingchat_profiles LIMIT 1;
--     → ERROR: permission denied (এটাই চাই)
--   SELECT * FROM pingchat_profiles LIMIT 1;
--     → ERROR: permission denied (select=* লুকানো column চায়)
--   SELECT id, username FROM pingchat_profiles LIMIT 1;
--     → row আসবে (granted column)
--   SELECT id, username FROM pingchat_profiles_public LIMIT 3;
--     → row আসবে, fcm_token column নেই
