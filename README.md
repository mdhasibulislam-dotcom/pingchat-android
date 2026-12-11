# PingChat — native Android app (v3.2.11, Supabase)

A real native Android app for PingChat, written in **Kotlin + Jetpack Compose
(Material 3)**. Since v3.0.0 the Android app runs on **Supabase** (Auth +
Postgres + Realtime + Storage) in the NEW project `tjsalnhtuqqigyhvgpnb`
("hasibulialam's Project") — it is a **SEPARATE system from the PingChat web
app**, which stays on its own Supabase project. Same package name, so v3.0.0
installs over v2.0.9, but **users must register fresh accounts** (Supabase
Auth is separate; old Firebase users, friends and chats do NOT carry over).

- Supabase project: `tjsalnhtuqqigyhvgpnb` — https://tjsalnhtuqqigyhvgpnb.supabase.co
- Push receiving only: Firebase project `ping-chat-fcda6` (FCM, via
  `app/google-services.json` — no other Firebase service)
- Package: `com.mdhasibulislam.pingchat`
- minSdk 24, targetSdk 37, AGP 9.1.1, Gradle 9.3.1, JVM 17

## What works in v3.2.11

- **Login / register with email OR username** (username availability check,
  forgot password) and **Continue with Google** (Google provider enabled in
  the Supabase console — see below). No phone-number login.
- **Chats list** — conversations with the other person, last message,
  Messenger-style time (`10:24 PM` / `Yesterday` / `Mon` / `Nov 16`), unread
  badges, **Chat / Active tabs** under the pill search bar.
- **1-to-1 text messaging** — realtime delivery, replies, reactions (6 emojis),
  copy, delete for me / for everyone, clear chat, long-press menu
  (press and hold a message ~half a second).
- **Photo + voice messages** — photos (gallery only, no video sending) and
  voice messages (max 120s) stay in the chat like normal messages and are
  permanently deleted 7 days after they were sent (server cleanup). Photo/
  voice work on the free tier — Supabase Storage needs no card. (View-once
  was removed in v3.1.0.) Since the 2026-12-05 security fix the media
  buckets are private: reads use short-lived signed URLs (see
  `data/MediaUrls.kt`), so app versions <= 3.2.5 lose media display until
  they update.
- **Read ticks, 3 states** — sent = single grey tick, delivered = double
  grey tick (sticky once the other person is online), seen = double blue
  tick (only when they actually look at the chat, not from a backgrounded
  open chat). Ticks sit inside the bubble, bottom-right (WhatsApp style).
- **Group chats** (v3.1.0) — create groups, admin/member roles, group
  name/photo, sender names on bubbles, push to every member. Calls stay
  1-to-1.
- **Chat extras** (v3.1.0+) — message edit, forward, in-chat search, pin
  message, pin/mute/archive chats, per-chat auto-delete timer.
- **Stories** (v3.1.0, views/reactions/replies v3.2.2) — 12-hour stories,
  viewer list, reactions, story replies as normal chat messages.
- **Privacy & Security** (v3.1.0+) — block/unblock, restricted/muted lists,
  who-can-message/call/add-me controls, read-receipt and typing-indicator
  toggles, last-seen visibility, active sessions.
- **Two-factor authentication** (v3.2.0) — TOTP enrolment and a code
  challenge on sign-in; calls stay off while the challenge is pending.
  (Server-side AAL enforcement in RLS is still an open item.)
- **More** — public profile with cover photo and QR code, call history,
  notifications screen, appearance settings (accent colour, font size),
  unfriend, date of birth at registration, and a server-driven minimum
  version gate (`pingchat_app_config`, see setup below).
- **Typing indicator** — the other person's small (28px) profile photo
  followed by three waving dots, no name. Time labels are Messenger-style
  centred separators (`Today at 10:24 PM`, `Yesterday at …`, date + time at
  day boundaries, plain time after a 20+ minute pause).
- **Friends** — People directory with pill search, friend requests (send /
  accept / decline / cancel), profile preview dialog (private profiles show
  full info only to friends or while a request is pending).
- **Profile** — photo upload to Supabase Storage (`avatars/{uid}/...`), edit
  name / bio / public-private, member-since date, friends & chats counts.
  The top-bar avatar opens Profile; the bottom-nav tab is **Settings**.
- **Settings** — dark theme, public profile switch, ringtone switch,
  notifications info (FCM), change password, log out (log out lives only
  here, like the web app).
- **Real audio / video calls (WebRTC)** — same OpenRelay TURN relay as the
  web app, so calls work between two phones on mobile data. Signaling runs
  over Realtime Broadcast (private per-user topics `user-<uid>` since
  2026-12-11). 30s
  no-answer → missed, busy → auto-decline, mute / speaker / camera / flip.
  Audio mode shows the big avatar + name + timer; video shows remote
  fullscreen + local preview corner.

## Supabase setup — do this BEFORE the build will work live

All of this is in the Supabase dashboard for project
**tjsalnhtuqqigyhvgpnb** ("hasibulialam's Project"):

1. **Run every SQL file in `database/` in this exact order** (SQL Editor →
   New query → paste the whole file → Run, one file at a time). Each file
   is idempotent, but the ORDER matters — later files build on (and in
   places deliberately undo) earlier ones:

   | # | File | What it adds |
   |---|------|--------------|
   | 1 | `schema-supabase-v3.sql` | Base tables, RLS, RPCs, Realtime, Storage buckets |
   | 2 | `migration-username-login.sql` | `pingchat_email_for_username` for username login |
   | 3 | `fix-photo-viewonce.sql` | Photo message kind + view-once consume (historical, see warning) |
   | 4 | `migration-message-kept.sql` | View-once Keep option (historical, removed again by #9) |
   | 5 | `migration-avatar-limit-10mb.sql` | Avatars bucket limit 2 MB → 10 MB |
   | 6 | `migration-call-history.sql` | Per-user call history table |
   | 7 | `migration-v310-groups.sql` | Group chats + participant roles |
   | 8 | `migration-v310-chat-features.sql` | Edit/forward/pin, chat pin/mute/archive |
   | 9 | `migration-v310-media-expiry.sql` | View-once removed; photo/voice deleted after 7 days |
   | 10 | `migration-v310-privacy.sql` | Privacy settings, blocks, reports |
   | 11 | `migration-v310-profile.sql` | Cover photo, profile views, verified flag |
   | 12 | `migration-v310-stories.sql` | 12-hour stories + stories bucket |
   | 13 | `migration-v320-privacy-toggles.sql` | Read-receipt / typing / who-can-add toggles |
   | 14 | `migration-v322-dob.sql` | Date-of-birth column |
   | 15 | `migration-v322-stories.sql` | Story views, reactions, replies |
   | 16 | `migration-v324-privacy-fixes.sql` | Privacy audit fixes |
   | 17 | `migration-v325-unfriend.sql` | Unfriend RPC |
   | 18 | `migration-security-fix-2026-12-05.sql` | **Security fix: private media buckets, locked-down RPCs/policies, public-profile view** |
   | 19 | `migration-c3-complete-2026-12-05.sql` | Hides `fcm_token`/`phone` columns (extracted §5 of #18) |
   | 20 | `migration-c3-my-profile-2026-12-05.sql` | `pingchat_my_profile` RPC (own full row) |
   | 21 | `migration-3.2.7-view-hardening-2026-12-05.sql` | Public-profile view NULL hardening |

   > ⚠️ **Warning — do not re-run old files on their own.** Files #1 and
   > #3 create the media buckets as **public** with public-read policies;
   > file #18 is what makes them private again. Re-running #1 or #3 after
   > #18 (or stopping halfway through this list) leaves chat photos and
   > voice messages publicly readable until #18 (and #19–#21) run again.
   > The same applies to #4 (view-once Keep): #9 removes it on purpose.
   > On the live project all 21 have already run — this list is for a
   > fresh project or disaster recovery.

   (PingChat-only project since 2026-11-19; the MCQ exam app moved to its
   own Supabase project on 2026-12-04. Never touch other projects' tables.)
2. **Version gate table** (used by `data/AppVersionGate.kt`; without it the
   gate fails open and old builds are never blocked). Run once:

   ```sql
   create table if not exists public.pingchat_app_config (
     key text primary key,
     value text not null
   );
   insert into public.pingchat_app_config (key, value)
     values ('min_version_code', '29'), ('update_url', '')
     on conflict (key) do update set value = excluded.value;
   alter table public.pingchat_app_config enable row level security;
   drop policy if exists "app config is public" on public.pingchat_app_config;
   create policy "app config is public" on public.pingchat_app_config
     for select using (true);
   ```

   `min_version_code` 29 = v3.2.7 (see the comment in `AppVersionGate.kt`
   for why); set `update_url` to the real download link when one exists —
   empty shows no button.
3. **Authentication → Sign In / Providers → Email**: keep **Confirm email
   ON** (verified live 2026-12-05) so new accounts must confirm their
   email before signing in — the app shows the verification screen.
   (An old version of this README said OFF — that was wrong.)
4. **Authentication → Sign In / Providers → Google → Enable**, with the
   OAuth Web client (client ID + secret) from Google Cloud. Add the
   Supabase callback URL
   `https://tjsalnhtuqqigyhvgpnb.supabase.co/auth/v1/callback` to that
   OAuth client's Authorized redirect URIs. The app's Web client ID is the
   constant `GOOGLE_WEB_CLIENT_ID` in `data/SupabaseClient.kt`.
5. That's it — no keys to paste anywhere. The publishable key in
   `data/SupabaseClient.kt` is public client config
   and is committed **on purpose**. Never add a service_role key or any
   secret here.
6. **Private Realtime channels — apply the SQL BEFORE/WITH this
   release.** Since 2026-12-11 the app joins call signaling, typing
   and presence as PRIVATE channels on exactly these topics (shared
   with the web client): call signaling to a user `user-<uid>`,
   typing `conv-<conversation_id>`, presence `presence-global`. The
   client sends its session JWT via Realtime `setAuth`, and the
   server authorizes each join against `realtime.messages` policies.
   **Until the backend SQL with policies for these topics is applied
   on the live project, those joins are refused** — calls will not
   connect signaling, typing indicators and online presence will not
   work (chat message delivery itself is unaffected). So: apply that
   SQL first (or in the same release window), then ship this build.
   Only after every client (Android + web) is on private channels,
   turn **OFF** "Allow public access to channels" in the dashboard
   (Realtime settings) — doing it earlier breaks older builds.

## Push notifications (FCM via the send-push Edge Function)

On sign-in the app saves its FCM token to `pingchat_profiles.fcm_token`,
and `PingChatMessagingService` shows incoming messages/calls as
notifications (app logo as the image, Reply from the notification bar,
Open chat). **Sending** is the already-deployed Supabase Edge Function
`send-push` (project `tjsalnhtuqqigyhvgpnb`): the sender's phone calls it
via `PushSender.kt`, and it sends a **data-only** FCM message to the
recipient's token. The Firebase service-account key lives as a Supabase
secret — never in the app. Delivery is FCM (project `ping-chat-fcda6`,
`app/google-services.json` is FCM config only in v3.0.0). The function
trusts the JWT claims it decodes because the gateway verifies the
signature first — `supabase/config.toml` pins `verify_jwt = true` for
`send-push` so a CLI redeploy cannot turn that off; if you ever deploy
from the dashboard instead, check "Verify JWT" is ON there too.

## Building

Requirements: JDK 17, Android SDK with platform 37 + build-tools 36.0.0.

```bash
export JAVA_HOME=<path to JDK 17>
export ANDROID_HOME=<path to Android SDK>
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions (`.github/workflows/android.yml`) runs on every push to
`main`, every pull request against `main`, and manual dispatch: lint
(blocking), unit tests (`testDebugUnitTest`), then debug + release APKs
as workflow artifacts (`pingchat-debug-apk`, `pingchat-release-apk`).
Debug builds use the standard debug key (a local, git-ignored
`app/debug.keystore` if present, otherwise the auto-generated one) and
need no secrets. Release builds are signed ONLY with the owner's real
release keystore from CI secrets — see "Release signing" below. There
is no fallback: a release build without the signing secrets fails with
a clear error instead of silently using the public debug key (the old
tracked `debug.keystore.enc` was removed from the repo on 2026-12-11;
it still exists in git history, which is exactly why that key must
never sign a release again).

## Release signing (owner: do this once)

The release keystore is YOUR signing identity. It is never committed
to this repo and nobody else should create it for you. Losing it means
you can never update the app under the same identity again — back it
up somewhere safe (password manager / encrypted backup), together with
its passwords.

1. Create the keystore on your own computer (JDK 17 provides
   `keytool`). Replace the placeholders; choose strong passwords and
   remember them — you will type them again in step 3:

   ```bash
   keytool -genkeypair -v \
     -keystore pingchat-release.keystore \
     -alias <YOUR_KEY_ALIAS> \
     -keyalg RSA -keysize 2048 -validity 10000
   ```

   `keytool` asks for a keystore password, your name/organisation
   details, and a key password (press Enter to reuse the keystore
   password, or set a different one — either way, record both).
   Keep `pingchat-release.keystore` OUTSIDE the repo folder so it can
   never be committed by accident (`*.keystore` is git-ignored too).

2. Base64-encode it for GitHub (one line, no wrapping):

   ```bash
   # Linux:
   base64 -w 0 pingchat-release.keystore > keystore-base64.txt
   # macOS:
   base64 -i pingchat-release.keystore | tr -d '\n' > keystore-base64.txt
   # Windows PowerShell:
   # [Convert]::ToBase64String([IO.File]::ReadAllBytes("pingchat-release.keystore")) | Out-File -Encoding ascii keystore-base64.txt
   ```

3. In the GitHub repo: **Settings → Secrets and variables → Actions →
   New repository secret**, add exactly these four secrets:

   | Secret name | Value |
   |---|---|
   | `KEYSTORE_BASE64` | the whole contents of `keystore-base64.txt` |
   | `KEYSTORE_PASSWORD` | the keystore password from step 1 |
   | `KEY_ALIAS` | the alias you chose (`<YOUR_KEY_ALIAS>`) |
   | `KEY_PASSWORD` | the key password from step 1 |

   Then delete `keystore-base64.txt`. CI decodes the keystore into the
   runner's temp folder and passes `KEYSTORE_PATH`,
   `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` to Gradle
   (`app/build.gradle.kts` reads only those environment variables).
   To build a release locally instead, set the same four variables
   (with `KEYSTORE_PATH` pointing at your keystore file) and run
   `./gradlew assembleRelease`.

4. **Warning — new key = reinstall for existing users.** Builds up to
   3.2.10 were signed with the public debug key. Android only installs
   an update over an existing app when the signing key matches, so the
   first release signed with your new keystore will NOT install over
   the old APK: every existing user must uninstall the old app first,
   then install the new one (accounts/chats live on the server, so
   they just log in again; local app data is lost). Tell users this
   before publishing that build. From then on, always sign with this
   same keystore so updates install normally.

## Project layout

```
app/src/main/java/com/mdhasibulislam/pingchat/
  MainActivity.kt          Navigation (auth / main / chat / settings / MFA), call overlays
  PingChatApp.kt           Application (no setup needed — Supabase client is lazy)
  data/
    SupabaseClient.kt      Supabase client + Google Web client ID + realtime channel cache
    Models.kt              Profile, Conversation, ChatMessage, Friendship, tick logic, …
    StoryModels.kt         Story view/reaction/reply models + compact count format
    TimeFormat.kt          Messenger-style time labels (robust OffsetDateTime parse)
    Prefs.kt               SharedPreferences (theme, accent, ringtone, muted chats)
    AuthRepository.kt      sign in/up (email/username/Google), MFA, FCM token save
    SessionManager.kt      GoTrue sessionStatus, presence, online users, messages feed
    ChatRepository.kt      conversations, messages (paged), ticks, typing, reactions
    GroupRepository.kt     group create/members/admin
    StoryRepository.kt     stories, views, reactions, replies
    PrivacyRepository.kt   privacy settings, blocks, sessions, auto-delete
    MediaUrls.kt           signed URLs for the private media buckets (C1 fix)
    FriendsRepository.kt   directory (paged), friend requests, statuses
    ProfileRepository.kt   profile load/save, avatar/cover upload (Supabase Storage)
    CallRepository.kt      pingchat_calls table + Realtime Broadcast signaling
    CallModels.kt          call signaling payloads
    CallManager.kt         WebRTC peer connection + call state (one call at a time)
    CallForegroundService.kt  keeps a call alive in the background
    AppVersionGate.kt      server-driven minimum-version force update
    PushSender.kt          send-push Edge Function call (free push sending)
    PingChatMessagingService.kt  FCM push receiver (message/call notifications)
    NotificationReplyReceiver.kt inline reply from the notification bar
    VoicePlaybackManager.kt   voice message playback + mini player state
  ui/
    theme/                 Colours, typography, PingChatTheme
    components/            Avatar, TickIcon, TypingIndicator, voice bubble/recorder/player
    viewmodel/             Auth, Chats, Chat, People, Profile, Call, CallHistory
    screens/               Auth, Chats, Chat, People, Profile, Settings, Call,
                           Groups, Stories, Privacy & Security, Two-factor,
                           Appearance, Notifications, public profile, legal texts
app/src/test/              JVM unit tests (TimeFormat, tick logic, models)
database/                  21 SQL files — run in the order in "Supabase setup" above
supabase/
  config.toml              pins verify_jwt = true for send-push
  functions/send-push/     Edge Function that sends FCM pushes
docs/
  webapp-spec.md           spec of the web app (v1.0.5-era reference)
```

## Not yet

- Play Store listing. (Release signing now requires the owner's own
  keystore in CI secrets — see "Release signing" above; until those
  secrets are added, CI release builds fail on purpose.)
- Server-side MFA (AAL) enforcement in RLS — the 2FA gate is currently
  enforced by the app UI plus calls staying off while pending.
- Group calls (calls are 1-to-1 only).
- Credential Manager migration for Google Sign-In (legacy API for now,
  see the TODO in `MainActivity.kt`).

## History

- v1.0.0–v1.0.5 (2026-11-17): Supabase (old project) — replaced by v2.
- v2.0.0–v2.0.9 (2026-11-17/19): Firebase (Auth + Firestore + Storage + FCM).
  Photo/voice were blocked — Firebase Storage needs the Blaze plan (card).
- v3.0.0 (2026-11-19): back to Supabase, on the NEW project
  `tjsalnhtuqqigyhvgpnb`. Storage is free there, so photo/voice work;
  calls moved to Realtime Broadcast (fixes the v2 M3 ICE-candidate bug);
  username login added; phone login deliberately not added.
