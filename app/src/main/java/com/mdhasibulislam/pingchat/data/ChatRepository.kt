package com.mdhasibulislam.pingchat.data

import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.query.Count
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.broadcast
import io.github.jan.supabase.realtime.broadcastFlow
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.decodeRecord
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.realtime
import io.github.jan.supabase.realtime.track
import io.github.jan.supabase.storage.storage
import io.ktor.http.ContentType
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Chats list, messages, read ticks, typing, reactions, deletes — on
 * Supabase (v3.0.0).
 *
 * Layout (all tables prefixed pingchat_ — the project is PingChat-only
 * since 2026-11-19; the MCQ exam app moved to its own Supabase project
 * on 2026-12-04 and no longer shares this one):
 * - pingchat_conversations: last_message, last_message_at, last_message_kind,
 *   last_message_id, last_sender_id (denormalized preview, refreshed on send)
 * - pingchat_conversation_participants: conversation_id, user_id, last_read_at
 * - pingchat_messages: sender_id, body, kind (text/voice/photo), reply_to_id,
 *   media_url, media_path, deleted_by [uuid]
 *   (v3.1.0: photo/voice stay in the chat like normal messages; the
 *   server deletes them 7 days after they were sent — see
 *   database/migration-v310-media-expiry.sql. No view-once, no Keep.)
 * - pingchat_message_reactions: message_id, user_id, emoji (one row per user)
 * - Typing + presence are Realtime Broadcast / Presence — no tables.
 *
 * Timestamps are ISO strings in Postgres; the models keep ISO strings, so
 * TimeFormat / tick logic works unchanged. Conversations and messages are
 * sorted client-side where the query cannot order (all sorting runs after
 * the fetch, same as v2.0.3).
 */
class ChatRepository {
    private val client get() = Supabase.client
    private val privacyRepo = PrivacyRepository()

    fun myId(): String? = client.auth.currentUserOrNull()?.id

    /**
     * Load all conversations for the signed-in user — 1-to-1 AND groups —
     * with the caller's own pin/mute/archive flags.
     * Sort: pinned chats first, then newest message first (v3.1.0).
     * Archived chats are INCLUDED (flagged) — the ViewModel splits them
     * into the Archived section; a new message never unarchives.
     * Unread counting is unchanged (v3.0.2): peer messages newer than my
     * last_read_at — for groups, any member's message counts.
     */
    suspend fun loadConversations(): List<ConversationItem> {
        val me = myId() ?: return emptyList()

        val myParts = client.from("pingchat_conversation_participants").select {
            filter { eq("user_id", me) }
        }.decodeList<Participant>()
        if (myParts.isEmpty()) return emptyList()

        val convIds = myParts.map { it.conversationId }
        val myRead = myParts.associate { it.conversationId to it.lastReadAt }
        val myFlags = myParts.associateBy { it.conversationId }

        val convs = client.from("pingchat_conversations").select {
            filter { isIn("id", convIds) }
            order("last_message_at", Order.DESCENDING)
        }.decodeList<Conversation>()

        val others = client.from("pingchat_conversation_participants").select {
            filter {
                isIn("conversation_id", convIds)
                neq("user_id", me)
            }
        }.decodeList<Participant>()
        val peerIds = others.map { it.userId }.distinct()
        val peerProfiles = if (peerIds.isEmpty()) {
            emptyMap()
        } else {
            client.from("pingchat_profiles_public").select {
                filter { isIn("id", peerIds) }
            }.decodeList<Profile>().associateBy { it.id }
        }
        val peerRead = others.associate { it.conversationId to it.lastReadAt }

        // v3.2.8: old group photos point at the now-private 'chat-photos'
        // bucket — resolve those URLs to signed URLs once per load, so the
        // chat list never shows a dead avatar. New 'avatars'-bucket URLs
        // pass through untouched (see MediaUrls.resolveGroupAvatarUrl);
        // a signing failure yields null, so the row falls back to group
        // initials instead of a broken image.
        val groupAvatars = convs.filter { it.isGroup && !it.groupAvatarUrl.isNullOrBlank() }
            .associate { it.id to MediaUrls.resolveGroupAvatarUrl(it.groupAvatarUrl) }

        return convs.mapNotNull { conv ->
            val myPart = myFlags[conv.id] ?: return@mapNotNull null
            val convForItem =
                if (groupAvatars.containsKey(conv.id)) conv.copy(groupAvatarUrl = groupAvatars[conv.id])
                else conv
            val last = if (conv.lastMessageId.isNullOrBlank()) {
                null
            } else {
                ChatMessage(
                    id = conv.lastMessageId,
                    conversationId = conv.id,
                    senderId = conv.lastSenderId ?: "",
                    body = conv.lastMessage ?: "",
                    kind = conv.lastMessageKind ?: "text",
                    createdAt = conv.lastMessageAt ?: ""
                )
            }
            val unread = unreadCount(conv.id, myRead[conv.id])
            if (conv.isGroup) {
                // Group: no single peer — carry every member's profile so
                // the list can show the group name + member names.
                val members = others.filter { it.conversationId == conv.id }
                    .mapNotNull { peerProfiles[it.userId] }
                ConversationItem(
                    conversation = convForItem,
                    peer = null,
                    lastMessage = last,
                    myLastReadAt = myRead[conv.id],
                    peerLastReadAt = peerRead[conv.id],
                    unreadCount = unread,
                    memberProfiles = members,
                    isPinned = myPart.isPinned,
                    isMuted = myPart.isMuted,
                    isArchived = myPart.isArchived
                )
            } else {
                val peerPart = others.firstOrNull { it.conversationId == conv.id }
                    ?: return@mapNotNull null
                val peer = peerProfiles[peerPart.userId] ?: return@mapNotNull null
                ConversationItem(
                    conversation = conv,
                    peer = peer,
                    lastMessage = last,
                    myLastReadAt = myRead[conv.id],
                    peerLastReadAt = peerRead[conv.id],
                    unreadCount = unread,
                    isPinned = myPart.isPinned,
                    isMuted = myPart.isMuted,
                    isArchived = myPart.isArchived
                )
            }
        }.sortedWith(
            // Pinned first (then newest first, as loaded). Archived chats
            // keep their relative order inside the archived section.
            compareByDescending<ConversationItem> { it.isPinned }
                .thenByDescending { it.conversation.lastMessageAt ?: "" }
        )
    }

    /** Load one conversation row (group info for the chat header). */
    suspend fun loadConversation(conversationId: String): Conversation? {
        return try {
            val conv = client.from("pingchat_conversations").select {
                filter { eq("id", conversationId) }
            }.decodeSingleOrNull<Conversation>() ?: return null
            // v3.2.8: resolve an old chat-photos group avatar to a signed
            // URL (see loadConversations); 1-to-1 rows pass through.
            if (conv.isGroup) conv.copy(groupAvatarUrl = MediaUrls.resolveGroupAvatarUrl(conv.groupAvatarUrl))
            else conv
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** All member profiles of a conversation (sender names in group bubbles). */
    suspend fun loadMemberProfiles(conversationId: String): List<Profile> {
        return try {
            val parts = client.from("pingchat_conversation_participants").select {
                filter { eq("conversation_id", conversationId) }
            }.decodeList<Participant>()
            if (parts.isEmpty()) return emptyList()
            client.from("pingchat_profiles_public").select {
                filter { isIn("id", parts.map { it.userId }) }
            }.decodeList<Profile>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** The pinned message of a conversation, if any (banner above the chat).
     *  C1 (2026-12-05): resolves a fresh signed URL like loadMessages. */
    suspend fun loadPinnedMessage(conversationId: String): ChatMessage? {
        return try {
            val row = client.from("pingchat_messages").select {
                filter {
                    eq("conversation_id", conversationId)
                    eq("is_pinned", true)
                }
            }.decodeSingleOrNull<ChatMessage>() ?: return null
            MediaUrls.resolveMessage(row)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Fresh signed URL for one loaded message (photo viewer + voice
     * playback re-resolve on tap — a list loaded > 1h ago holds an
     * expired URL). Returns the stored mediaUrl when there is nothing
     * to resolve (text message, or signing failed).
     */
    suspend fun resolveMediaUrl(message: ChatMessage): String? {
        val resolved = MediaUrls.resolveMessage(message)
        return resolved.mediaUrl
    }

    // ---------- v3.1.0 chat features: edit / forward / pin ----------

    /** Edit my own text message (RPC: sender-only, text-only). */
    suspend fun editMessage(messageId: String, newBody: String): Boolean {
        return try {
            client.postgrest.rpc(
                "pingchat_edit_message",
                buildJsonObject {
                    put("p_message_id", messageId)
                    put("p_body", newBody.trim())
                }
            ).decodeAs<Boolean>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Forward a message into another conversation I belong to (RPC copies
     * the row with forwarded_from = original sender). Returns the new
     * message id, or null when it failed (e.g. view-once, not a member,
     * blocked). The caller checks PrivacyRepository.canForwardMessage
     * first — the RPC cannot know the original sender's forward setting.
     */
    suspend fun forwardMessage(messageId: String, targetConversationId: String): String? {
        return try {
            client.postgrest.rpc(
                "pingchat_forward_message",
                buildJsonObject {
                    put("p_message_id", messageId)
                    put("p_target_conversation_id", targetConversationId)
                }
            ).decodeAs<String?>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** Pin or unpin a message (RPC: any participant; one pinned per chat). */
    suspend fun setMessagePinned(messageId: String, pin: Boolean): Boolean {
        return try {
            client.postgrest.rpc(
                "pingchat_set_message_pinned",
                buildJsonObject {
                    put("p_message_id", messageId)
                    put("p_pin", pin)
                }
            ).decodeAs<Boolean>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    // ---------- v3.1.0 per-chat flags: pin / mute / archive ----------
    // These update the caller's OWN participant row — the v3 update-self
    // RLS policy already allows exactly that, so no new policy is needed.
    // A new message NEVER clears is_archived (only the user unarchives).

    private suspend fun setMyParticipantFlag(
        conversationId: String,
        flag: String,
        value: Boolean
    ): Boolean {
        val me = myId() ?: return false
        return try {
            client.from("pingchat_conversation_participants").update(
                {
                    set(flag, value)
                    set(
                        when (flag) {
                            "is_pinned" -> "pinned_at"
                            "is_muted" -> "muted_at"
                            else -> "archived_at"
                        },
                        if (value) Instant.now().toString() else null as String?
                    )
                }
            ) {
                filter {
                    eq("conversation_id", conversationId)
                    eq("user_id", me)
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /** Pin this chat to the top of the list (or unpin it). */
    suspend fun setChatPinned(conversationId: String, pinned: Boolean): Boolean =
        setMyParticipantFlag(conversationId, "is_pinned", pinned)

    /** Mute this chat: its push notifications are suppressed on-device
     *  (PingChatMessagingService checks the muted ids in Prefs) and the
     *  list shows it muted. Calls are NOT muted. */
    suspend fun setChatMuted(conversationId: String, muted: Boolean): Boolean =
        setMyParticipantFlag(conversationId, "is_muted", muted)

    /** Archive this chat: hidden from the list, shown under Archived.
     *  New messages do NOT unarchive it — only the user does. */
    suspend fun setChatArchived(conversationId: String, archived: Boolean): Boolean =
        setMyParticipantFlag(conversationId, "is_archived", archived)

    private suspend fun unreadCount(conversationId: String, myLastReadAt: String?): Int {
        val me = myId() ?: return 0
        return try {
            // RLS already hides messages I deleted for myself; the time
            // filter runs in the query (ISO strings compare correctly).
            // Head + exact count: the server counts, no message ids are
            // downloaded just to be counted on the phone.
            val result = client.from("pingchat_messages").select(Columns.list("id")) {
                head = true
                count(Count.EXACT)
                filter {
                    eq("conversation_id", conversationId)
                    neq("sender_id", me)
                    if (myLastReadAt != null) gt("created_at", myLastReadAt)
                }
            }
            result.countOrNull()?.toInt() ?: 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            0
        }
    }

    /** Latest messages of a conversation, oldest first.
     *  C1 (2026-12-05): photo/voice rows resolve a fresh 1h signed URL
     *  from media_path — the stored media_url is only the 1h send-time
     *  URL and goes stale, so never trust it after loading. */
    suspend fun loadMessages(conversationId: String, limit: Int = 200): List<ChatMessage> {
        return try {
            // Newest [limit] messages: descending + limit picks the latest
            // page, then reverse back to oldest-first for display.
            // (Ascending + limit returned the OLDEST page, so in a chat
            // with more than [limit] messages the new ones never loaded.)
            val rows = client.from("pingchat_messages").select {
                filter { eq("conversation_id", conversationId) }
                order("created_at", Order.DESCENDING)
                limit(limit.toLong())
            }.decodeList<ChatMessage>()
            MediaUrls.resolveMessages(rows.reversed())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** One page of messages OLDER than [beforeCreatedAt] (the oldest
     *  loaded message's created_at), oldest first — the "scroll up to
     *  load older" page behind [loadMessages]. Empty when there is
     *  nothing older (or on error, same as [loadMessages]). */
    suspend fun loadOlderMessages(
        conversationId: String,
        beforeCreatedAt: String,
        limit: Int = 200
    ): List<ChatMessage> {
        return try {
            val rows = client.from("pingchat_messages").select {
                filter {
                    eq("conversation_id", conversationId)
                    lt("created_at", beforeCreatedAt)
                }
                order("created_at", Order.DESCENDING)
                limit(limit.toLong())
            }.decodeList<ChatMessage>()
            MediaUrls.resolveMessages(rows.reversed())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** The other participant's profile + their last_read_at for one conversation. */
    suspend fun loadPeer(conversationId: String): Pair<Profile?, String?> {
        val me = myId() ?: return null to null
        return try {
            val other = client.from("pingchat_conversation_participants").select {
                filter {
                    eq("conversation_id", conversationId)
                    neq("user_id", me)
                }
            }.decodeSingleOrNull<Participant>() ?: return null to null
            val profile = client.from("pingchat_profiles_public").select {
                filter { eq("id", other.userId) }
            }.decodeSingleOrNull<Profile>()
            profile to other.lastReadAt
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null to null
        }
    }

    /** Reactions for the given messages, grouped by message id. */
    suspend fun loadReactions(
        conversationId: String,
        messageIds: List<String>
    ): Map<String, List<Reaction>> {
        if (messageIds.isEmpty()) return emptyMap()
        return try {
            client.from("pingchat_message_reactions").select {
                filter { isIn("message_id", messageIds) }
            }.decodeList<Reaction>().groupBy { it.messageId }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /**
     * Send a text message. Returns the inserted row (or null if it failed).
     * v3.2.2: [storyId]/[storyMediaUrl] attach a story to the message —
     * used ONLY for story replies (StoryRepository.sendStoryReply).
     * Normal messages pass nothing and behave exactly as before.
     */
    suspend fun sendMessage(
        conversationId: String,
        body: String,
        replyToId: String? = null,
        storyId: String? = null,
        storyMediaUrl: String? = null
    ): ChatMessage? {
        val me = myId() ?: return null
        return try {
            val sent = client.from("pingchat_messages").insert(
                buildJsonObject {
                    put("conversation_id", conversationId)
                    put("sender_id", me)
                    put("body", body)
                    put("kind", "text")
                    if (replyToId != null) put("reply_to_id", replyToId)
                    if (storyId != null) put("story_id", storyId)
                    if (storyMediaUrl != null) put("story_media_url", storyMediaUrl)
                }
            ) { select() }.decodeSingleOrNull<ChatMessage>()
            if (sent != null) {
                updateConversationPreview(conversationId, body, "text", sent.id, me)
            }
            sent
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Mark a conversation read (only when the user is actually looking at
     * it). [readUpTo] is the watermark: every message created at or before
     * it counts as read. It MUST be a server timestamp (the newest loaded
     * message's created_at) — unreadCount compares created_at (server
     * time) against last_read_at, so the old device-clock Instant.now()
     * left the newest message unread whenever the device clock trailed
     * the server, and re-opening the chat re-wrote the same lagging time
     * so the badge never cleared. Falls back to device time only when
     * the caller has no server timestamp (no messages loaded yet).
     * Returns true when the update landed, so the caller can tell the
     * chats list to re-read (a participants UPDATE fires no feed tick).
     */
    suspend fun markRead(conversationId: String, readUpTo: Instant? = null): Boolean {
        val me = myId() ?: return false
        return try {
            client.from("pingchat_conversation_participants").update(
                { set("last_read_at", (readUpTo ?: Instant.now()).toString()) }
            ) {
                filter {
                    eq("conversation_id", conversationId)
                    eq("user_id", me)
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // read markers are best-effort
            false
        }
    }

    /**
     * Send a photo: upload to the PRIVATE 'chat-photos' bucket at
     * <userId>/<uuid>.<ext>, then insert a kind='photo' message.
     * C1 (2026-12-05): the bucket is private — the stored media_url is
     * a 1h signed URL (not a public link); readers resolve a fresh one
     * from media_path via MediaUrls. The photo stays in the chat like
     * a normal message; the server deletes it 7 days after it was sent
     * (migration-v310-media-expiry.sql).
     */
    suspend fun sendPhoto(conversationId: String, bytes: ByteArray, mime: String): ChatMessage? {
        val me = myId() ?: return null
        val ext = when (mime) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> "jpg"
        }
        return try {
            val path = "$me/${UUID.randomUUID()}.$ext"
            client.storage.from("chat-photos").upload(path, bytes) {
                this.contentType = ContentType.parse(mime)
            }
            val url = MediaUrls.signedUrl("chat-photos", path) ?: return null
            insertMediaMessage(conversationId, me, "photo", url, path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** Send a voice message: upload the .m4a bytes, then insert.
     *  C1 (2026-12-05): same 1h signed URL as sendPhoto — the
     *  'voice-messages' bucket is private now. */
    suspend fun sendVoice(conversationId: String, bytes: ByteArray): ChatMessage? {
        val me = myId() ?: return null
        return try {
            val path = "$me/${UUID.randomUUID()}.m4a"
            client.storage.from("voice-messages").upload(path, bytes) {
                this.contentType = ContentType.parse("audio/mp4")
            }
            val url = MediaUrls.signedUrl("voice-messages", path) ?: return null
            insertMediaMessage(conversationId, me, "voice", url, path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun insertMediaMessage(
        conversationId: String,
        me: String,
        kind: String,
        url: String,
        path: String
    ): ChatMessage? {
        return try {
            val sent = client.from("pingchat_messages").insert(
                buildJsonObject {
                    put("conversation_id", conversationId)
                    put("sender_id", me)
                    put("body", "")
                    put("kind", kind)
                    put("media_url", url)
                    put("media_path", path)
                }
            ) { select() }.decodeSingleOrNull<ChatMessage>()
            if (sent != null) {
                updateConversationPreview(
                    conversationId,
                    if (kind == "photo") "Photo" else "Voice message",
                    kind,
                    sent.id,
                    me
                )
            }
            sent
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun updateConversationPreview(
        conversationId: String,
        preview: String,
        kind: String,
        messageId: String,
        senderId: String
    ) {
        try {
            client.from("pingchat_conversations").update({
                set("last_message", preview)
                set("last_message_at", Instant.now().toString())
                set("last_message_kind", kind)
                set("last_message_id", messageId)
                set("last_sender_id", senderId)
            }) {
                filter { eq("id", conversationId) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // preview is best-effort; the message itself is already saved
        }
    }

    /** Best-effort removal of a deleted media file from Storage.
     * [bucket] is the top folder ("chat-photos" / "voice-messages"). */
    suspend fun deleteMedia(bucket: String, path: String) {
        try {
            client.storage.from(bucket).delete(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // cleanup is best-effort; the row is already gone
        }
    }

    /**
     * Find the 1-to-1 conversation with another user, or create it (friend-gated).
     * v3.2.4 (bug 1): a NEWLY created conversation inherits MY
     * auto-delete default (Privacy & Security > Auto-Delete Messages):
     * the server RPC inserts the row with auto_delete = 'off' and
     * cannot take a timer, so the default is applied right after
     * creation (see [applyAutoDeleteDefault]). Every call site
     * (ChatScreen, PeopleViewModel, StoryRepository) goes through
     * here, so the default applies on all creation paths.
     */
    suspend fun getOrCreateConversation(otherUserId: String): String {
        val conversationId = client.postgrest.rpc(
            "pingchat_get_or_create_conversation",
            buildJsonObject { put("p_user_id", otherUserId) }
        ).decodeAs<String>()
        applyAutoDeleteDefault(conversationId)
        return conversationId
    }

    /**
     * v3.2.4 (bug 1a): apply my auto-delete default to a conversation
     * that was JUST created by [getOrCreateConversation] above.
     * Only when ALL of these hold, so an existing chat is never
     * touched and a per-chat timer is never overwritten:
     * - my default is not Off (nothing to apply otherwise);
     * - the row's auto_delete is still 'off' (no timer set yet);
     * - the row's created_at is within ~2 minutes of now (it was
     *   created by this very call; up to 5 minutes into the future
     *   is allowed for device-clock skew — server time leads).
     * Best-effort: any failure here must never break opening a chat
     * (the conversation id is already in hand).
     */
    private suspend fun applyAutoDeleteDefault(conversationId: String) {
        try {
            val default = privacyRepo.loadMySettings().autoDelete
            if (default == AutoDeleteTimer.OFF) return
            val row = client.from("pingchat_conversations").select {
                filter { eq("id", conversationId) }
            }.decodeSingleOrNull<JsonObject>() ?: return
            val current = AutoDeleteTimer.fromDb(
                row["auto_delete"]?.jsonPrimitive?.contentOrNull
            )
            if (current != AutoDeleteTimer.OFF) return
            val createdAt = TimeFormat.parse(
                row["created_at"]?.jsonPrimitive?.contentOrNull
            ) ?: return
            val ageSeconds = Duration.between(createdAt, Instant.now()).seconds
            if (ageSeconds < -300 || ageSeconds > 120) return
            privacyRepo.setConversationAutoDelete(conversationId, default)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // best-effort: opening the chat matters, the timer does not
        }
    }

    suspend fun deleteForMe(conversationId: String, messageId: String): Boolean {
        return try {
            client.postgrest.rpc(
                "pingchat_delete_message_for_me",
                buildJsonObject { put("p_message_id", messageId) }
            ).decodeAs<Boolean>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    suspend fun deleteForEveryone(conversationId: String, messageId: String) {
        // The RPC deletes the row and returns its media_path (or null) so
        // the file can be removed from Storage as well.
        val mediaPath = try {
            client.postgrest.rpc(
                "pingchat_delete_message_for_everyone",
                buildJsonObject { put("p_message_id", messageId) }
            ).decodeAs<String?>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw e
        }
        if (!mediaPath.isNullOrBlank()) {
            val bucket = if (mediaPath.endsWith(".m4a", ignoreCase = true) ||
                mediaPath.endsWith(".mp3", ignoreCase = true) ||
                mediaPath.endsWith(".webm", ignoreCase = true) ||
                mediaPath.endsWith(".ogg", ignoreCase = true)
            ) {
                "voice-messages"
            } else {
                "chat-photos"
            }
            deleteMedia(bucket, mediaPath)
        }
    }

    suspend fun clearChat(conversationId: String) {
        client.postgrest.rpc(
            "pingchat_clear_chat_for_me",
            buildJsonObject { put("p_conversation_id", conversationId) }
        )
    }

    /** Toggle my reaction on a message (same emoji again removes it). */
    suspend fun toggleReaction(conversationId: String, messageId: String, emoji: String) {
        val me = myId() ?: return
        val mine = client.from("pingchat_message_reactions").select {
            filter {
                eq("message_id", messageId)
                eq("user_id", me)
            }
        }.decodeSingleOrNull<Reaction>()
        if (mine != null && mine.emoji == emoji) {
            client.from("pingchat_message_reactions").delete {
                filter {
                    eq("message_id", messageId)
                    eq("user_id", me)
                }
            }
        } else {
            client.from("pingchat_message_reactions").upsert(
                Reaction(messageId = messageId, userId = me, emoji = emoji)
            ) { onConflict = "message_id,user_id" }
        }
    }

    // ---------- realtime ----------

    /** Room channel for one open chat (cached, subscribed once).
     *  C6 (2026-12-05): private — RLS on realtime.messages allows
     *  only participants (see migration-security-fix-2026-12-05.sql).
     *  CI must verify the `isPrivate = true` config compiles against
     *  supabase-kt 3.9.0 (the VM cannot run Gradle). */
    private suspend fun roomChannel(conversationId: String): RealtimeChannel {
        val name = "room:$conversationId"
        val channel = RealtimeChannels.get(name) {
            client.realtime.channel(name) { isPrivate = true }
        }
        RealtimeChannels.ensureSubscribed(name)
        return channel
    }

    /** Typing channel for one open chat (cached, subscribed once).
     *  Private topic `conv-<conversation_id>` (2026-12-11, shared
     *  with the web client — see RealtimeTopics): realtime.messages
     *  policies allow only conversation participants to send/receive.
     *  Until those policies are applied on the server the join is
     *  refused and typing simply does not show (best-effort). */
    private suspend fun typingChannel(conversationId: String): RealtimeChannel {
        val name = RealtimeTopics.conversation(conversationId)
        val channel = RealtimeChannels.get(name) {
            client.realtime.channel(name) { isPrivate = true }
        }
        RealtimeChannels.ensureSubscribed(name)
        return channel
    }

    /** Live messages of one conversation, oldest first. */
    fun messagesFlow(conversationId: String): Flow<List<ChatMessage>> = callbackFlow {
        val scope = this
        val channel = try {
            roomChannel(conversationId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            close(e)
            return@callbackFlow
        }
        val job = scope.launch {
            merge(
                channel.postgresChangeFlow<PostgresAction.Insert>("public") {
                    table = "pingchat_messages"
                    filter = "conversation_id=eq.$conversationId"
                },
                channel.postgresChangeFlow<PostgresAction.Update>("public") {
                    table = "pingchat_messages"
                    filter = "conversation_id=eq.$conversationId"
                },
                channel.postgresChangeFlow<PostgresAction.Delete>("public") {
                    table = "pingchat_messages"
                    filter = "conversation_id=eq.$conversationId"
                }
            ).collect {
                trySend(loadMessages(conversationId))
            }
        }
        trySend(loadMessages(conversationId))
        awaitClose { job.cancel() }
    }

    /** The other participant's last_read_at (ISO string), live. */
    fun peerReadFlow(conversationId: String): Flow<String?> = callbackFlow {
        val scope = this
        val channel = try {
            roomChannel(conversationId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            close(e)
            return@callbackFlow
        }
        val job = scope.launch {
            channel.postgresChangeFlow<PostgresAction.Update>("public") {
                table = "pingchat_conversation_participants"
                filter = "conversation_id=eq.$conversationId"
            }.collect { action ->
                val userId = action.record["user_id"]?.toString()?.trim('"')
                if (userId != null && userId != myId()) {
                    trySend(
                        action.record["last_read_at"]?.toString()?.trim('"')
                            ?.takeIf { it != "null" }
                    )
                }
            }
        }
        awaitClose { job.cancel() }
    }

    /** Typing events from the peer (broadcast on the typing channel). */
    @OptIn(SupabaseInternal::class)
    fun typingFlow(conversationId: String): Flow<TypingPayload> = callbackFlow {
        val scope = this
        val channel = try {
            typingChannel(conversationId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            close(e)
            return@callbackFlow
        }
        val job = scope.launch {
            channel.broadcastFlow<TypingPayload>("typing").collect { trySend(it) }
        }
        awaitClose { job.cancel() }
    }

    /** Typing-stop events from the peer. */
    @OptIn(SupabaseInternal::class)
    fun typingStopFlow(conversationId: String): Flow<TypingPayload> = callbackFlow {
        val scope = this
        val channel = try {
            typingChannel(conversationId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            close(e)
            return@callbackFlow
        }
        val job = scope.launch {
            channel.broadcastFlow<TypingPayload>("typing-stop").collect { trySend(it) }
        }
        awaitClose { job.cancel() }
    }

    /** Tell the peer I am typing (broadcast, best-effort). */
    suspend fun sendTyping(conversationId: String, payload: TypingPayload) {
        try {
            typingChannel(conversationId).broadcast("typing", payload)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // typing is best-effort
        }
    }

    /** Tell the peer I stopped typing (broadcast, best-effort). */
    suspend fun sendTypingStop(conversationId: String, payload: TypingPayload) {
        try {
            typingChannel(conversationId).broadcast("typing-stop", payload)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // typing is best-effort
        }
    }

    // ---------- presence (who is online) + global feed (SessionManager) ----------

    /**
     * The `presence-global` presence channel (private, any signed-in
     * user — see RealtimeTopics). Presence key = user id (same as the
     * web app).
     *
     * Creation only — this does NOT subscribe. The presence listener must be
     * attached BEFORE subscribing (see SessionManager.startPresence): the
     * server sends the full presence_state — everyone already online — as
     * soon as we subscribe, and presenceChangeFlow only emits changes that
     * arrive after the listener is attached. Subscribe with
     * [subscribePresence], after the collector is running.
     */
    suspend fun presenceChannel(myId: String): RealtimeChannel {
        return RealtimeChannels.get(RealtimeTopics.PRESENCE) {
            client.realtime.channel(RealtimeTopics.PRESENCE) {
                presence { key = myId }
                // C6 (2026-12-05): private channel — any authenticated
                // user may join; per-peer visibility stays UI-enforced.
                isPrivate = true
            }
        }
    }

    /**
     * Subscribe the presence channel (blocks until SUBSCRIBED, 10s cap in
     * RealtimeChannels). Call only AFTER the presenceFlow collector is
     * attached — never before.
     */
    suspend fun subscribePresence() {
        RealtimeChannels.ensureSubscribed(RealtimeTopics.PRESENCE, block = true)
    }

    /** Emits (joinedUserIds, leftUserIds) on every presence change. */
    fun presenceFlow(channel: RealtimeChannel): Flow<Pair<Set<String>, Set<String>>> =
        channel.presenceChangeFlow().map { action ->
            action.joins.keys to action.leaves.keys
        }

    suspend fun trackPresence(channel: RealtimeChannel, state: PresenceState) {
        try {
            channel.track(state)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // best-effort
        }
    }

    /** Global feed: INSERT / UPDATE / DELETE on pingchat_messages. Caller must subscribe.
     *  C6 (2026-12-05): private — any authenticated user may join; the
     *  rows actually delivered are still filtered by the messages
     *  table RLS (own conversations only). */
    suspend fun messagesFeedChannel(): RealtimeChannel {
        val channel = RealtimeChannels.get("messages-feed") {
            client.realtime.channel("messages-feed") { isPrivate = true }
        }
        RealtimeChannels.ensureSubscribed("messages-feed")
        return channel
    }

    fun messagesInsertFlow(channel: RealtimeChannel): Flow<ChatMessage> =
        channel.postgresChangeFlow<PostgresAction.Insert>("public") {
            table = "pingchat_messages"
        }.map { it.decodeRecord<ChatMessage>() }

    fun messagesUpdateFlow(channel: RealtimeChannel): Flow<ChatMessage> =
        channel.postgresChangeFlow<PostgresAction.Update>("public") {
            table = "pingchat_messages"
        }.map { it.decodeRecord<ChatMessage>() }

    fun messagesDeleteFlow(channel: RealtimeChannel): Flow<String> =
        channel.postgresChangeFlow<PostgresAction.Delete>("public") {
            table = "pingchat_messages"
        }.map { it.oldRecord["id"]?.toString()?.trim('"') ?: "" }

    /** Drop a cached channel (sign-out). */
    suspend fun dropChannel(name: String) = RealtimeChannels.drop(name)

    /** Drop every chat channel (sign-out). */
    suspend fun dropAllChannels() = RealtimeChannels.dropAll()
}
