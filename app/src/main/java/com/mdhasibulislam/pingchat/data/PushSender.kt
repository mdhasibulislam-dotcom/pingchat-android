package com.mdhasibulislam.pingchat.data

import android.util.Log
import io.github.jan.supabase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Free push sending: the sender's phone calls our Supabase Edge Function
 * (free tier), which sends the FCM push with the Firebase service-account
 * key kept as a Supabase secret — the key never lives in the app, in
 * chat, or in git. FCM message delivery itself is free; no Blaze needed.
 *
 * C3 (2026-12-05): the function no longer takes a token. The client
 * sends the RECIPIENT's user id; the function checks the sender may push
 * to them (accepted friend, shared conversation, or a pending friend
 * request from the sender) and looks the recipient's fcm_token up
 * server-side with the service_role key. The call must carry the USER's
 * session token (Authorization: Bearer <access token>) — the function
 * rejects the public anon key (role "anon"), so the apikey header stays
 * the anon key but the Authorization header must be the session token.
 * GoTrue refreshes the stored session on the app's own requests, so by
 * the time a push is sent (right after a message/call/request) the token
 * is fresh; when there is no session the push is skipped (best-effort).
 */
object PushSender {
    private const val TAG = "PushSender"

    // The publishable key lives in ONE place (Supabase.ANON_KEY) — this
    // file used to carry its own copy, which drifted out of sync.
    private val FUNCTION_URL = "${Supabase.URL}/functions/v1/send-push"

    /** Send attempts: first try + 2 retries with backoff (mobile drops). */
    private const val MAX_ATTEMPTS = 3

    suspend fun sendPush(
        recipientId: String,
        title: String,
        body: String,
        data: Map<String, String> = emptyMap()
    ): Boolean {
        return withContext(Dispatchers.IO) {
            // No session (signed out, or the session has not restored yet)
            // means no push — the function would 401 anyway.
            var accessToken = try {
                Supabase.client.auth.currentAccessTokenOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: run {
                Log.w(TAG, "send-push: no session, skipping")
                return@withContext false
            }
            var refreshed = false
            var lastError: Exception? = null
            repeat(MAX_ATTEMPTS) { attempt ->
                try {
                    val payload = JSONObject().apply {
                        put("recipientId", recipientId)
                        put("title", title)
                        put("body", body)
                        put("data", JSONObject(data))
                    }
                    val conn = (URL(FUNCTION_URL).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("apikey", Supabase.ANON_KEY)
                        setRequestProperty("Authorization", "Bearer $accessToken")
                        doOutput = true
                        connectTimeout = 10_000
                        readTimeout = 10_000
                    }
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                        it.write(payload.toString())
                    }
                    val code = conn.responseCode
                    conn.disconnect()
                    if (code in 200..299) return@withContext true
                    // R6 client part (v3.2.8): a 401 means the session
                    // token expired between the check above and this
                    // request. Refresh the session ONCE and retry with
                    // the new token — an expired token heals, unlike
                    // every other 4xx, which never heals on retry.
                    if (code == 401 && !refreshed) {
                        refreshed = true
                        try {
                            Supabase.client.auth.refreshCurrentSession()
                            accessToken = Supabase.client.auth.currentAccessTokenOrNull()
                                ?: run {
                                    Log.w(TAG, "send-push: refresh left no session, giving up")
                                    return@withContext false
                                }
                            Log.w(TAG, "send-push: token refreshed after 401, retrying")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "send-push: session refresh failed: ${e.message}")
                            return@withContext false
                        }
                    } else if (code in 400..499) {
                        // 4xx (not allowed, no token, bad request) never heals on retry.
                        Log.w(TAG, "send-push rejected ($code) for recipient ${recipientId.take(8)}…")
                        return@withContext false
                    } else {
                        Log.w(TAG, "send-push failed ($code), attempt ${attempt + 1}/$MAX_ATTEMPTS")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    Log.w(TAG, "send-push error, attempt ${attempt + 1}/$MAX_ATTEMPTS: ${e.message}")
                }
                if (attempt < MAX_ATTEMPTS - 1) delay(1_000L * (attempt + 1))
            }
            Log.w(TAG, "send-push gave up after $MAX_ATTEMPTS attempts: ${lastError?.message}")
            false
        }
    }
}
