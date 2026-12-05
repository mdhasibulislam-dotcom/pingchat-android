package com.mdhasibulislam.pingchat.data

import android.util.Log
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.broadcast
import io.github.jan.supabase.realtime.broadcastFlow
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.realtime
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Calls: the `pingchat_calls` table (call history + status) + Realtime
 * Broadcast signaling (v3.0.0).
 *
 * Signaling runs on channels `calls:<userId>` — I receive call-offer /
 * call-answer / ice-candidate / call-decline / call-end on MY channel, and
 * send each signal to the PEER's channel. There is no document that must
 * exist first, so the v2 M3 bug (the caller's first ICE candidates lost
 * while the call doc did not exist yet) cannot happen: the peer channel is
 * subscribed before the first candidate is sent.
 *
 * The calls row is still written (ringing + offer SDP, then status
 * updates) so call history exists and so a callee whose app was closed
 * can still find a ringing call when it opens (see incomingOfferFlow).
 */
class CallRepository {
    private val client get() = Supabase.client

    fun myId(): String? = client.auth.currentUserOrNull()?.id

    companion object {
        private const val TAG = "CallRepository"

        /** 30s ring, then the call is marked missed. */
        const val CALL_TIMEOUT_MS = 30_000L

        /**
         * ICE servers — identical to the web app (js/call-config.js):
         * Google free STUN + the free OpenRelay TURN relay, so calls work
         * between two phones on mobile data (carrier NAT), where STUN
         * alone cannot carry media.
         */
        val ICE_SERVERS = listOf(
            IceServer("stun:stun.l.google.com:19302"),
            IceServer("stun:stun1.l.google.com:19302"),
            IceServer("stun:stun2.l.google.com:19302"),
            IceServer("stun:stun3.l.google.com:19302"),
            IceServer("stun:stun4.l.google.com:19302"),
            IceServer("stun:openrelay.metered.ca:80"),
            IceServer("turn:openrelay.metered.ca:80", "openrelayproject", "openrelayproject"),
            IceServer("turn:openrelay.metered.ca:80?transport=tcp", "openrelayproject", "openrelayproject"),
            IceServer("turn:openrelay.metered.ca:443", "openrelayproject", "openrelayproject"),
            IceServer("turns:openrelay.metered.ca:443?transport=tcp", "openrelayproject", "openrelayproject")
        )
    }

    /** One ICE server entry (urls + optional TURN username/credential). */
    data class IceServer(val urls: String, val username: String? = null, val credential: String? = null)

    /** callId -> peer user id, so signals know where to go. */
    private val callPeers = mutableMapOf<String, String>()

    /** Serialises joins of my own channel: the offer, cancel and
     *  per-call flows all call myChannel() concurrently, and without
     *  this one could drop the channel as "not subscribed" while
     *  another was still mid-join. */
    private val myChannelMutex = Mutex()

    /** Remember the peer for a call before the first ICE candidate exists (M3). */
    fun setCallPeer(callId: String, peerId: String) {
        callPeers[callId] = peerId
    }

    // ---------- calls table ----------

    /**
     * Create the ringing call row with the caller's SDP offer, then
     * broadcast the offer to the callee. Returns the row (null on failure).
     */
    suspend fun insertCall(
        callId: String,
        conversationId: String?,
        callerId: String,
        calleeId: String,
        kind: String,
        callerName: String,
        offer: SdpJson
    ): CallRow? {
        callPeers[callId] = calleeId
        val row = try {
            client.from("pingchat_calls").insert(
                buildJsonObject {
                    put("id", callId)
                    if (conversationId != null) put("conversation_id", conversationId)
                    put("caller_id", callerId)
                    put("callee_id", calleeId)
                    put("caller_name", callerName)
                    put("kind", kind)
                    put("status", "ringing")
                    put("offer_sdp", buildJsonObject {
                        put("type", offer.type)
                        put("sdp", offer.sdp)
                    })
                }
            ) { select() }.decodeSingleOrNull<CallRow>()
        } catch (e: Exception) {
            null
        }
        if (row != null) {
            // Ring the callee even if their app is open: the broadcast is
            // the live offer. (The FCM push in CallManager covers a
            // closed app; the sweep in incomingOfferFlow covers the rest.)
            sendToPeer(
                calleeId,
                "call-offer",
                CallOfferPayload(
                    callId = callId,
                    conversationId = conversationId,
                    from = CallPeerInfo(callerId, callerName),
                    kind = kind,
                    sdp = offer
                )
            )
        }
        return row
    }

    private suspend fun updateCall(callId: String, patch: Map<String, Any?>) {
        try {
            client.from("pingchat_calls").update({
                patch.forEach { (key, value) -> set(key, value) }
            }) {
                filter { eq("id", callId) }
            }
        } catch (e: Exception) {
            // v3.2.3: never swallow this silently again — a failed status
            // update leaves the row "ringing", and the 10s sweep then
            // re-logs the same missed call every cycle (19 rows from 3
            // calls on 2026-11-21). The call itself still works, but the
            // failure must be visible in logcat.
            Log.w(TAG, "updateCall failed for $callId: ${e.message}")
        }
    }

    /** Callee accepted: status accepted + started_at. */
    suspend fun markAccepted(callId: String) {
        updateCall(callId, mapOf("status" to "accepted", "started_at" to Instant.now().toString()))
    }

    /** Call declined (manual decline, or the busy auto-decline). */
    suspend fun markDeclined(callId: String) {
        updateCall(callId, mapOf("status" to "declined"))
    }

    /** Nobody answered within 30s. */
    suspend fun markMissed(callId: String) {
        updateCall(callId, mapOf("status" to "missed"))
    }

    /** Call finished: status ended + ended_at + duration in seconds. */
    suspend fun markEnded(callId: String, durationSeconds: Int?) {
        val patch = mutableMapOf<String, Any?>(
            "status" to "ended",
            "ended_at" to Instant.now().toString()
        )
        if (durationSeconds != null) patch["duration_seconds"] = durationSeconds
        updateCall(callId, patch)
    }

    // ---------- per-user call history (pingchat_call_history) ----------

    /**
     * Record one side's own history entry for a finished call. Best-effort:
     * history must never break the call itself. The row belongs to
     * [userId], so deleting it later removes the history for that user
     * only — the other side keeps theirs.
     */
    suspend fun insertCallHistory(
        userId: String,
        callId: String,
        peerId: String,
        peerName: String?,
        kind: String,
        direction: String,
        status: String,
        startedAt: String?,
        endedAt: String?,
        durationSeconds: Int?
    ) {
        // v3.2.3: one call = ONE missed-history row per user. The 10s
        // ringing sweep re-processes a still-"ringing" row whenever
        // markMissed's update fails (see updateCall), so without this
        // check the same unanswered call was logged again every 10s.
        // Skip the insert when a missed row for this call already exists
        // for this user — this covers every recording path at once
        // (sweep, no-answer timer, busy auto-decline), since they all
        // funnel through here.
        if (status == "missed" && hasMissedHistoryRow(userId, callId)) return
        try {
            client.from("pingchat_call_history").insert(
                buildJsonObject {
                    put("user_id", userId)
                    put("call_id", callId)
                    put("peer_id", peerId)
                    if (peerName != null) put("peer_name", peerName)
                    put("kind", kind)
                    put("direction", direction)
                    put("status", status)
                    if (startedAt != null) put("started_at", startedAt)
                    if (endedAt != null) put("ended_at", endedAt)
                    if (durationSeconds != null) put("duration_seconds", durationSeconds)
                }
            )
        } catch (e: Exception) {
            // call history is best-effort
        }
    }

    /**
     * v3.2.3: true when this user already has a "missed" history row for
     * [callId]. The guard for the insert above — the check reads only
     * this user's own rows, which the history SELECT policy allows.
     */
    private suspend fun hasMissedHistoryRow(userId: String, callId: String): Boolean {
        return try {
            client.from("pingchat_call_history").select {
                filter {
                    eq("user_id", userId)
                    eq("call_id", callId)
                    eq("status", "missed")
                }
                limit(1)
            }.decodeList<CallHistoryRow>().isNotEmpty()
        } catch (e: Exception) {
            // Check failed (e.g. offline): fall through to the insert, so
            // a missed call is never lost because of the guard itself.
            false
        }
    }

    /** My history, newest first (last 100). */
    suspend fun loadCallHistoryRows(): List<CallHistoryRow> {
        val me = myId() ?: return emptyList()
        return try {
            client.from("pingchat_call_history").select {
                filter { eq("user_id", me) }
                order("created_at", Order.DESCENDING)
                limit(100)
            }.decodeList<CallHistoryRow>()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Profiles for a set of user ids (avatars + current names for history rows). */
    suspend fun loadProfilesByIds(ids: List<String>): Map<String, Profile> {
        if (ids.isEmpty()) return emptyMap()
        return try {
            client.from("pingchat_profiles_public").select {
                filter { isIn("id", ids.distinct()) }
            }.decodeList<Profile>().associateBy { it.id }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /** Delete ONE of my history entries (the other side keeps theirs). */
    suspend fun deleteCallHistory(id: String) {
        val me = myId() ?: return
        try {
            client.from("pingchat_call_history").delete {
                filter {
                    eq("id", id)
                    eq("user_id", me)
                }
            }
        } catch (e: Exception) {
            throw e
        }
    }

    /** The other side's profile (for the incoming-call screen). */
    suspend fun loadProfile(userId: String): Profile? {
        return try {
            client.from("pingchat_profiles_public").select {
                filter { eq("id", userId) }
            }.decodeSingleOrNull<Profile>()
        } catch (e: Exception) {
            null
        }
    }

    // ---------- signaling transport (Realtime Broadcast) ----------

    /** My own channel: I receive call-offer/answer/candidates on `calls:<myId>`.
     *  The join is CONFIRMED (block = true waits for the server's
     *  SUBSCRIBED reply) and VERIFIED: RealtimeChannels marks a channel
     *  subscribed even when its 10s join times out (withTimeoutOrNull
     *  swallows the timeout, so the catch that clears the flag never
     *  runs) — collecting broadcasts on such a half-joined channel
     *  silently receives nothing, forever. A join that does not confirm
     *  drops the channel and retries, so the next attempt really
     *  re-joins; null after 3 attempts means the callers retry later
     *  instead of collecting on a dead channel.
     *  C6 (2026-12-05): private channel — realtime.messages RLS applies
     *  (see migration-security-fix-2026-12-05.sql §8). NOTE: the calls
     *  topic policy is deliberately permissive (any authenticated user
     *  may join/send — the caller sends ICE candidates before the call
     *  row exists, so a party-only policy would drop them, the old M3
     *  bug). The real anti-spoofing is CallManager's DB-row check on
     *  offers + the callId/from checks on answers/candidates. */
    private suspend fun myChannel(): RealtimeChannel? {
        val me = myId() ?: return null
        val name = "calls:$me"
        return myChannelMutex.withLock {
            repeat(3) { attempt ->
                val channel = RealtimeChannels.get(name) {
                    client.realtime.channel(name) { isPrivate = true }
                }
                RealtimeChannels.ensureSubscribed(name, block = true)
                if (channel.status.value == RealtimeChannel.Status.SUBSCRIBED) return@withLock channel
                RealtimeChannels.drop(name)
                if (attempt < 2) delay(1_000)
            }
            null
        }
    }

    /**
     * The peer's channel, subscribed before use. subscribe() waits until
     * the channel is joined (or fails) so the first signals are not lost
     * on a fresh channel. A failed channel is never cached.
     * C6 (2026-12-05): private channel (same note as myChannel). */
    private suspend fun peerChannel(peerId: String): RealtimeChannel? {
        val name = "calls:$peerId"
        val channel = RealtimeChannels.get(name) {
            client.realtime.channel(name) { isPrivate = true }
        }
        val ok = withTimeoutOrNull(10_000) {
            try {
                RealtimeChannels.ensureSubscribed(name)
                true
            } catch (e: Exception) {
                false
            }
        } ?: false
        if (!ok) {
            RealtimeChannels.drop(name)
            return null
        }
        return channel
    }

    /**
     * Send one signal to the peer. On failure the cached channel is dropped
     * and retried once on a fresh channel (a mobile connection drop can
     * leave a dead cached channel); returns false only if both fail.
     */
    private suspend fun sendToPeer(peerId: String, event: String, payload: Any): Boolean {
        suspend fun attempt(): Boolean {
            val channel = peerChannel(peerId) ?: return false
            return try {
                when (payload) {
                    is CallOfferPayload -> channel.broadcast(event, payload)
                    is CallAnswerPayload -> channel.broadcast(event, payload)
                    is IceCandidatePayload -> channel.broadcast(event, payload)
                    is CallSignalPayload -> channel.broadcast(event, payload)
                    else -> return false
                }
                true
            } catch (e: Exception) {
                false
            }
        }
        if (attempt()) return true
        RealtimeChannels.drop("calls:$peerId")
        return attempt()
    }

    /** My own id as a signal sender (C6, 2026-12-05): every signal I
     *  send carries `from` so the receiver can check it against the
     *  call's peer. Name is empty here — only the id is verified;
     *  the offer already carries the real name (insertCall). */
    private fun myPeerInfo(): CallPeerInfo = CallPeerInfo(myId() ?: "", "")

    /** Callee: the callee's SDP answer for one call. Returns false when it could not be sent. */
    suspend fun sendAnswer(callId: String, answer: SdpJson): Boolean {
        val peerId = callPeers[callId] ?: return false
        // Save the answer on the call row too (call history), best-effort.
        try {
            client.from("pingchat_calls").update({
                set("answer_sdp", buildJsonObject {
                    put("type", answer.type)
                    put("sdp", answer.sdp)
                })
            }) {
                filter { eq("id", callId) }
            }
        } catch (e: Exception) {
        }
        return sendToPeer(peerId, "call-answer", CallAnswerPayload(callId, answer, myPeerInfo()))
    }

    /** One ICE candidate for the peer (broadcast — no document needed, M3). */
    suspend fun sendCandidate(callId: String, candidate: IceCandidateJson) {
        val peerId = callPeers[callId] ?: return
        sendToPeer(peerId, "ice-candidate", IceCandidatePayload(callId, candidate, myPeerInfo()))
    }

    /** Tell the other side the call ended/declined (broadcast + row status). */
    suspend fun sendCallEnd(callId: String, status: String) {
        val peerId = callPeers[callId]
        if (peerId != null) {
            val event = if (status == "declined") "call-decline" else "call-end"
            sendToPeer(peerId, event, CallSignalPayload(callId, myPeerInfo()))
        }
        try {
            client.from("pingchat_calls").update({
                set("status", status)
            }) {
                filter { eq("id", callId) }
            }
        } catch (e: Exception) {
            // best-effort; markEnded/markDeclined also writes the status
        }
    }

    /** Drop every call channel (sign-out). */
    suspend fun closeChannels() {
        RealtimeChannels.dropPrefix("calls:")
        callPeers.clear()
    }

    // ---------- incoming-signal flows on my own channel ----------

    /**
     * Ringing calls for me (callee side). Emits one offer per new call.
     * Broadcasts arrive live; the sweep below also catches a call that
     * started while this app was closed (push tap opens the app after the
     * broadcast already went out) — any still-ringing row for me from the
     * last 7 days is emitted once when collection starts if it is still
     * inside the 30s ring window, or marked missed (with a history entry)
     * if the ring already timed out while the app was closed.
     *
     * The flow NEVER completes while the caller collects it: if the
     * channel cannot be joined yet it retries instead of returning
     * (a completed flow used to end the incoming-call watch silently
     * for the rest of the session), and the still-ringing rows are
     * re-swept every 10s as a safety net — broadcast is fire-and-forget,
     * and a call push tapped while the app was already open never
     * re-rings on its own (the push only shows a notification; the
     * row is the truth). Duplicate offers are de-duplicated by callId.
     */
    @OptIn(SupabaseInternal::class)
    fun incomingOfferFlow(): Flow<CallOfferPayload> = flow {
        val seen = mutableSetOf<String>()
        suspend fun emitOffer(payload: CallOfferPayload) {
            callPeers[payload.callId] = payload.from.id
            if (seen.add(payload.callId)) emit(payload)
        }
        while (true) {
            sweepRingingOffers().forEach { emitOffer(it) }
            val channel = myChannel()
            if (channel == null) {
                delay(5_000)
                continue
            }
            try {
                merge(
                    channel.broadcastFlow<CallOfferPayload>("call-offer"),
                    flow {
                        while (true) {
                            delay(10_000)
                            sweepRingingOffers().forEach { emit(it) }
                        }
                    }
                ).collect { emitOffer(it) }
            } catch (e: Exception) {
                // collect ended (channel dropped) — loop re-subscribes
            }
            delay(5_000)
        }
    }

    /**
     * One sweep for still-ringing rows addressed to me (see
     * [incomingOfferFlow]). Rows older than the 30s ring timeout are
     * calls I missed while the app was closed: they will never ring
     * now, so they are marked missed (with a history entry) and never
     * returned. Best-effort — an empty list on any failure; live
     * broadcasts still work.
     */
    private suspend fun sweepRingingOffers(): List<CallOfferPayload> {
        val me = myId() ?: return emptyList()
        return try {
            val cutoff = Instant.now().minusSeconds(7 * 24 * 3600).toString()
            val ringing = client.from("pingchat_calls").select {
                filter {
                    eq("callee_id", me)
                    eq("status", "ringing")
                    gt("created_at", cutoff)
                }
            }.decodeList<CallRow>()
            val offers = mutableListOf<CallOfferPayload>()
            ringing.forEach { row ->
                val created = TimeFormat.parse(row.createdAt)
                val ageSeconds = if (created == null) 0
                    else java.time.Duration.between(created, Instant.now()).seconds
                if (ageSeconds >= CALL_TIMEOUT_MS / 1000) {
                    markMissed(row.id)
                    insertCallHistory(
                        userId = me,
                        callId = row.id,
                        peerId = row.callerId,
                        peerName = row.callerName,
                        kind = row.kind,
                        direction = "incoming",
                        status = "missed",
                        startedAt = null,
                        endedAt = null,
                        durationSeconds = null
                    )
                    return@forEach
                }
                val offer = row.offerSdp ?: return@forEach
                callPeers[row.id] = row.callerId
                offers += CallOfferPayload(
                    callId = row.id,
                    conversationId = row.conversationId,
                    from = CallPeerInfo(row.callerId, row.callerName ?: ""),
                    kind = row.kind,
                    sdp = offer
                )
            }
            offers
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * v3.1.1: load one still-ringing call row by id — used when a call
     * push arrives (PingChatMessagingService -> CallManager.onCallPush)
     * so the phone rings immediately instead of waiting for the 10s
     * sweep in [incomingOfferFlow]. Returns null when the row is gone,
     * no longer ringing, has no offer SDP, or is older than the ring
     * timeout (a stale row is the sweep's job to mark missed, never a
     * ring). Best-effort — null on any failure.
     */
    suspend fun loadRingingOffer(callId: String): CallOfferPayload? {
        return try {
            val me = myId() ?: return null
            val rows = client.from("pingchat_calls").select {
                filter {
                    eq("id", callId)
                    eq("callee_id", me)
                    eq("status", "ringing")
                }
            }.decodeList<CallRow>()
            val row = rows.firstOrNull() ?: return null
            val offer = row.offerSdp ?: return null
            val created = TimeFormat.parse(row.createdAt)
            val ageSeconds = if (created == null) 0
                else java.time.Duration.between(created, Instant.now()).seconds
            if (ageSeconds >= CALL_TIMEOUT_MS / 1000) return null
            CallOfferPayload(
                callId = row.id,
                conversationId = row.conversationId,
                from = CallPeerInfo(row.callerId, row.callerName ?: ""),
                kind = row.kind,
                sdp = offer
            )
        } catch (e: Exception) {
            null
        }
    }

    /**
     * A ringing call that went away (caller hung up / call ended while we
     * were still ringing). Emits the call id to dismiss the dialog.
     * Retries the subscribe like [incomingOfferFlow] instead of ending
     * silently when the channel cannot be joined yet.
     */
    @OptIn(SupabaseInternal::class)
    fun incomingCancelFlow(): Flow<CallSignalPayload> = flow {
        while (true) {
            val channel = myChannel()
            if (channel == null) {
                delay(5_000)
                continue
            }
            try {
                merge(
                    channel.broadcastFlow<CallSignalPayload>("call-cancel"),
                    channel.broadcastFlow<CallSignalPayload>("call-end")
                ).collect { emit(it) }
            } catch (e: Exception) {
            }
            delay(5_000)
        }
    }

    /** The callee's SDP answer for one call (caller side). */
    @OptIn(SupabaseInternal::class)
    fun answerFlow(callId: String): Flow<CallAnswerPayload> = flow {
        while (true) {
            val channel = myChannel()
            if (channel == null) {
                delay(3_000)
                continue
            }
            try {
                channel.broadcastFlow<CallAnswerPayload>("call-answer")
                    .filter { it.callId == callId }
                    .collect { emit(it) }
            } catch (e: Exception) {
            }
            delay(3_000)
        }
    }

    /**
     * Terminal status of one call (caller side): emits "declined" or
     * "ended" once the peer sends it.
     */
    @OptIn(SupabaseInternal::class)
    fun callStatusFlow(callId: String): Flow<String> = flow {
        while (true) {
            val channel = myChannel()
            if (channel == null) {
                delay(3_000)
                continue
            }
            try {
                merge(
                    channel.broadcastFlow<CallSignalPayload>("call-decline")
                        .map { "declined" to it.callId },
                    channel.broadcastFlow<CallSignalPayload>("call-end")
                        .map { "ended" to it.callId }
                ).filter { (_, id) -> id == callId }
                    .map { (status, _) -> status }
                    .collect { emit(it) }
            } catch (e: Exception) {
            }
            delay(3_000)
        }
    }

    /** The peer's ICE candidates for one call, in arrival order. */
    @OptIn(SupabaseInternal::class)
    fun candidatesFlow(callId: String, peerId: String): Flow<IceCandidatePayload> = flow {
        while (true) {
            val channel = myChannel()
            if (channel == null) {
                delay(3_000)
                continue
            }
            try {
                channel.broadcastFlow<IceCandidatePayload>("ice-candidate")
                    .filter { it.callId == callId }
                    .collect { emit(it) }
            } catch (e: Exception) {
            }
            delay(3_000)
        }
    }
}
