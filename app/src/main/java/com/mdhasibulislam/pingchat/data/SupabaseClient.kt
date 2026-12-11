package com.mdhasibulislam.pingchat.data

import com.google.firebase.messaging.FirebaseMessaging
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.FlowType
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.realtime
import io.github.jan.supabase.serializer.KotlinXSerializer
import io.github.jan.supabase.storage.Storage
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

/**
 * The Supabase backend for v3.0.0 — the NEW project "hasibulialam's Project"
 * (tjsalnhtuqqigyhvgpnb). PingChat-only since 2026-11-19: the MCQ exam app
 * used to share this project but moved to its own Supabase project on
 * 2026-12-04 (and its tables were deleted from here on 2026-11-19), so
 * PingChat tables are all prefixed `pingchat_` (see
 * database/schema-supabase-v3.sql) and nothing else is touched.
 *
 * Only the PUBLISHABLE key lives here; it is safe in client code because
 * every table is protected by Row Level Security. NEVER put a secret /
 * service_role key in this project.
 *
 * Push RECEIVING still uses Firebase Cloud Messaging (firebase-messaging +
 * app/google-services.json, project ping-chat-fcda6) — FCM only, no other
 * Firebase service. Push SENDING goes through the send-push Edge Function
 * (see PushSender.kt).
 */
object Supabase {
    const val URL = "https://tjsalnhtuqqigyhvgpnb.supabase.co"

    /** Supabase publishable key — public client config, safe to embed. */
    const val ANON_KEY = "sb_publishable__lkX_8sN9yDzjoJFwd_A9A_2zOiaA0f"

    /**
     * Google Sign-In needs the OAuth *Web* client ID — the same Web client
     * already in app/google-services.json (Firebase project ping-chat-fcda6,
     * type 3 oauth_client). The Supabase Auth Google provider must be
     * configured with this client (ID + secret) in the Supabase dashboard;
     * the callback is https://tjsalnhtuqqigyhvgpnb.supabase.co/auth/v1/callback.
     * A client ID is public config, not a secret.
     */
    const val GOOGLE_WEB_CLIENT_ID =
        "103915029688-riiqgn5o2a5sa6goq5tjtr0c3nulvak4.apps.googleusercontent.com"

    val client by lazy {
        createSupabaseClient(URL, ANON_KEY) {
            // R9 (v3.2.8): tolerate unknown / null fields instead of
            // failing a WHOLE list decode because one row grew a column
            // (the 3.2.7 People-tab outage: one private profile returned
            // online = null and the entire friends list decoded to
            // nothing). ignoreUnknownKeys drops columns the models do
            // not know; coerceInputValues substitutes a field's default
            // when the server sends null for a non-nullable type.
            defaultSerializer = KotlinXSerializer(Json {
                ignoreUnknownKeys = true
                coerceInputValues = true
            })
            // R8 (v3.2.8): PKCE login flow. Auth email links now carry
            // a `?code=` instead of tokens in the URL fragment, so a
            // leaked link cannot be replayed as a session (the old
            // session-fixation hole — any app could claim the custom
            // scheme and read the fragment). The code verifier is kept
            // in persistent Settings by supabase-kt, so the exchange
            // still works when the app was killed before the link is
            // tapped. Old implicit links already in flight still work:
            // MainActivity falls back to importAuthToken when there is
            // no `code` parameter.
            install(Auth) {
                flowType = FlowType.PKCE
            }
            install(Postgrest)
            install(Realtime)
            install(Storage)
        }
    }

    /**
     * Wait until the restored session is known (cold process, e.g. the
     * notification-reply receiver). Returns true when signed in.
     * GoTrue restores the saved session asynchronously, so currentUserOrNull()
     * alone can be null for a moment after the app starts.
     */
    suspend fun awaitSignedIn(timeoutMs: Long = 8000): Boolean {
        return try {
            withTimeoutOrNull(timeoutMs) {
                client.auth.sessionStatus.first {
                    it is SessionStatus.Authenticated ||
                        it is SessionStatus.NotAuthenticated ||
                        it is SessionStatus.RefreshFailure
                }
                client.auth.currentSessionOrNull() != null
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Hand the current session JWT to Realtime (setAuth) so the
     * realtime.messages authorization policies can identify this user
     * on PRIVATE channels (auth.uid() in the policy). Called before
     * every channel join (RealtimeChannels.ensureSubscribed) and on
     * sign-in (SessionManager), so a refreshed token is picked up too.
     * Best-effort: with no session the token is cleared (null), and a
     * failure here must not crash the caller — the join itself will
     * then fail visibly instead of silently joining as anon.
     */
    suspend fun refreshRealtimeAuth() {
        try {
            client.realtime.setAuth(client.auth.currentAccessTokenOrNull())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // best-effort; see KDoc
        }
    }

    /** This device's FCM token (null when Firebase Messaging has none yet). */
    suspend fun fcmToken(): String? {
        return try {
            FirebaseMessaging.getInstance().token.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Private Realtime channel topics (2026-12-11, shared with the web
 * client — do not rename one side only):
 *  - call signaling TO a user:  `user-<uid>`   (only that user may
 *    receive; the peer sends answer/ICE/end signals to this topic)
 *  - typing in a conversation:  `conv-<conversation_id>` (participants
 *    only, both directions)
 *  - presence:                  `presence-global` (any signed-in user)
 *
 * SEQUENCING: these channels are joined with isPrivate = true, so
 * they only work once the matching realtime.messages policies exist
 * on the server. Apply the backend SQL (policies for exactly these
 * topics) BEFORE or WITH the release that ships this client — until
 * then private joins are refused and call signaling / typing /
 * presence silently do not connect (the rest of the app, including
 * message delivery over the feed channels, is unaffected). Turning
 * OFF "Allow public access to channels" in the dashboard is the
 * final enforcement step, after all clients use private channels.
 */
internal object RealtimeTopics {
    fun user(userId: String): String = "user-$userId"
    fun conversation(conversationId: String): String = "conv-$conversationId"
    const val PRESENCE: String = "presence-global"
}

/**
 * One Realtime channel per name, subscribed once. Supabase channels are
 * cheap, but creating a second channel with the same name (or subscribing
 * twice) drops events, so every repository goes through here.
 */
internal object RealtimeChannels {
    private val channels = mutableMapOf<String, RealtimeChannel>()
    private val subscribed = mutableSetOf<String>()
    private val mutex = Mutex()

    suspend fun get(name: String, create: () -> RealtimeChannel): RealtimeChannel {
        return mutex.withLock { channels.getOrPut(name, create) }
    }

    /** Subscribe once (10s timeout); later calls for the same name are no-ops. */
    suspend fun ensureSubscribed(name: String, block: Boolean = false) {
        val channel = mutex.withLock { channels[name] } ?: return
        val first = mutex.withLock { subscribed.add(name) }
        if (!first) return
        // Private channels are authorized against realtime.messages
        // policies using this JWT — set it BEFORE joining, every time
        // (covers first sign-in, token refresh and re-joins alike).
        Supabase.refreshRealtimeAuth()
        // v3.1.1: withTimeoutOrNull returns null on timeout WITHOUT
        // throwing, so the old code kept the name marked subscribed even
        // though the join never confirmed — the watch then sat on a
        // half-joined channel forever. Clear the flag on timeout too.
        val joined = try {
            withTimeoutOrNull(10_000) { channel.subscribe(block) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (joined == null) {
            mutex.withLock { subscribed.remove(name) }
        }
    }

    suspend fun drop(name: String) {
        val channel = mutex.withLock {
            subscribed.remove(name)
            channels.remove(name)
        }
        if (channel != null) {
            try {
                channel.unsubscribe()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
        }
    }

    suspend fun dropPrefix(prefix: String) {
        val names = mutex.withLock { channels.keys.filter { it.startsWith(prefix) } }
        names.forEach { drop(it) }
    }

    suspend fun dropAll() {
        val names = mutex.withLock { channels.keys.toList() }
        names.forEach { drop(it) }
    }
}

/** The models keep ISO strings; these convert epoch millis when needed. */
fun millisToIso(millis: Long?): String? =
    millis?.let { Instant.ofEpochMilli(it).toString() }

fun millisToIsoOrEmpty(millis: Long?): String =
    millis?.let { Instant.ofEpochMilli(it).toString() } ?: ""

fun nowMillis(): Long = System.currentTimeMillis()

fun nowIso(): String = Instant.now().toString()
