package com.mdhasibulislam.pingchat.data

import android.util.Log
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
 * C3 NOTE (2026-12-05): this still sends only the publishable key —
 * the function cannot tell WHO is calling, and it looks the
 * recipient's fcm_token up from the request body. The function-side
 * fix (JWT verify + server-side token lookup by recipient ID + rate
 * limit) is dashboard work — the function source is not in this repo.
 * Until then, do NOT hide fcm_token from the client (push would break);
 * see database/migration-security-fix-2026-12-05.sql §5.
 */
object PushSender {
    private const val TAG = "PushSender"

    // The publishable key lives in ONE place (Supabase.ANON_KEY) — this
    // file used to carry its own copy, which drifted out of sync.
    private val FUNCTION_URL = "${Supabase.URL}/functions/v1/send-push"

    /** Send attempts: first try + 2 retries with backoff (mobile drops). */
    private const val MAX_ATTEMPTS = 3

    suspend fun sendPush(
        token: String,
        title: String,
        body: String,
        data: Map<String, String> = emptyMap()
    ): Boolean {
        return withContext(Dispatchers.IO) {
            var lastError: Exception? = null
            repeat(MAX_ATTEMPTS) { attempt ->
                try {
                    val payload = JSONObject().apply {
                        put("token", token)
                        put("title", title)
                        put("body", body)
                        put("data", JSONObject(data))
                    }
                    val conn = (URL(FUNCTION_URL).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("apikey", Supabase.ANON_KEY)
                        setRequestProperty("Authorization", "Bearer ${Supabase.ANON_KEY}")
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
                    // 4xx (bad token, bad request) never heals on retry.
                    if (code in 400..499) {
                        Log.w(TAG, "send-push rejected ($code) for token ${token.take(8)}…")
                        return@withContext false
                    }
                    Log.w(TAG, "send-push failed ($code), attempt ${attempt + 1}/$MAX_ATTEMPTS")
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
