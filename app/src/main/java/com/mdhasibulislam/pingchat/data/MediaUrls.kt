package com.mdhasibulislam.pingchat.data

import io.github.jan.supabase.storage.storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds

/**
 * Signed URLs for the PRIVATE media buckets (C1 security fix,
 * 2026-12-05): chat-photos / voice-messages / stories are private now,
 * so the old publicUrl() links are dead. Every read resolves a
 * short-lived signed URL from the stored media_path instead.
 *
 * - Chat photo/voice: 1 hour, cached in memory (refresh when < 5 min
 *   left). loadMessages / loadPinnedMessage resolve on every load, so a
 *   chat left open refreshes its URLs on the next message.
 * - Stories: the row stores a 12-hour signed URL at upload time
 *   (StoryRepository.uploadStory) — a story lives 12h, so that URL is
 *   valid for the story's whole life and needs no resolving here.
 * - Story replies: the message's story_media_url is the story's own
 *   12h signed URL (valid until the story expires — the file dies
 *   with the story anyway).
 *
 * Old app versions (<= 3.2.5) read media_url only and do NOT resolve:
 * they lose photo/voice/story display once the buckets flip private.
 * Those users must update to this version.
 */
object MediaUrls {
    /** Chat media signed URLs live 1 hour. */
    const val CHAT_URL_TTL_SECONDS = 3600L

    /** Story media signed URLs live 12 hours (= the story's lifetime). */
    const val STORY_URL_TTL_SECONDS = 12 * 3600L

    /** Refresh a cached URL when less than this is left. */
    private const val REFRESH_WITHIN_MILLIS = 5 * 60 * 1000L

    private data class Cached(val url: String, val expiresAtMillis: Long)

    private val cache = mutableMapOf<String, Cached>()
    private val mutex = Mutex()

    /**
     * Fresh signed URL for one file (cached per bucket+path).
     * Null when the path is blank or signing failed (offline, or the
     * file is already deleted by the 7-day expiry).
     */
    suspend fun signedUrl(bucket: String, path: String): String? {
        if (path.isBlank()) return null
        val key = "$bucket/$path"
        val now = System.currentTimeMillis()
        mutex.withLock {
            val hit = cache[key]
            if (hit != null && hit.expiresAtMillis - now > REFRESH_WITHIN_MILLIS) {
                return hit.url
            }
        }
        return try {
            val url = Supabase.client.storage.from(bucket)
                .createSignedUrl(path, CHAT_URL_TTL_SECONDS.seconds)
            mutex.withLock {
                cache[key] = Cached(
                    url,
                    System.currentTimeMillis() + CHAT_URL_TTL_SECONDS * 1000L
                )
            }
            url
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** One-off signed URL with a custom lifetime (stories: 12h at upload). */
    suspend fun signedUrlWithTtl(bucket: String, path: String, ttlSeconds: Long): String? {
        if (path.isBlank()) return null
        return try {
            Supabase.client.storage.from(bucket).createSignedUrl(path, ttlSeconds.seconds)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Resolve a stored group-avatar URL for display (v3.2.8).
     *
     * TEST result (code reading): group photos uploaded since 5 Dec 2026
     * live in the PUBLIC 'avatars' bucket and their URL works as-is —
     * no signed URL needed, and this function returns such URLs
     * untouched. Older groups point at the 'chat-photos' bucket, which
     * went PRIVATE in the C1 security fix — those public URLs are dead,
     * so mint a 1h signed URL from the stored path instead. Returns null
     * when the stored URL is blank or signing fails (the UI then falls
     * back to group initials, never a broken image).
     */
    suspend fun resolveGroupAvatarUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val marker = "/chat-photos/"
        val idx = url.indexOf(marker)
        if (idx < 0) return url
        val path = url.substring(idx + marker.length)
            .substringBefore("?")
            .substringBefore("#")
        if (path.isBlank()) return null
        return signedUrl("chat-photos", path)
    }

    /** Bucket for a chat message's media (kind decides — paths carry no bucket). */
    fun bucketForMessage(message: ChatMessage): String? = when (message.kind) {
        "photo" -> "chat-photos"
        "voice" -> "voice-messages"
        else -> null
    }

    /**
     * Copy of [message] with a fresh signed URL in mediaUrl (no-op for
     * text messages, messages without a path, or when signing fails —
     * the old stored mediaUrl is kept then, so a just-sent photo still
     * shows its 1h send-time URL).
     */
    suspend fun resolveMessage(message: ChatMessage): ChatMessage {
        val bucket = bucketForMessage(message) ?: return message
        val path = message.mediaPath ?: return message
        val url = signedUrl(bucket, path) ?: return message
        return message.copy(mediaUrl = url)
    }

    /** Resolve a whole loaded list (loadMessages / pinned banner). */
    suspend fun resolveMessages(messages: List<ChatMessage>): List<ChatMessage> {
        if (messages.isEmpty()) return messages
        return messages.map { resolveMessage(it) }
    }
}
