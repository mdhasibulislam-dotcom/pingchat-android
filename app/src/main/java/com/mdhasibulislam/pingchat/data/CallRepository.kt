package com.mdhasibulislam.pingchat.data

import android.util.Log
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.broadcast
import io.github.jan.supabase.realtime.broadcastFlow
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.decodeRecordOrNull
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.realtime
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Calls: the `pingchat_calls` table (call history + status) + Realtime
 * Broadcast signaling (v3.0.0) on private per-user channels
 * (2026-12-11; per-call `call:<callId>` topics before that).
 *
 * Signaling TO a user runs on the private topic `user-<uid>` (see
 * RealtimeTopics, shared with the web client): I receive on my own
 * `user-<myId>` topic and send answers, ICE candidates and
 * end/decline signals to the PEER's `user-<peerId>` topic. The
 * realtime.messages policies are what make this safe — only the
 * owner may receive on `user-<uid>`, and only a signed-in user who
 * is not blocked by the owner may send to it. Payloads are unchanged
 * ({callId, sdp/candidate, from:{id,name}}), and receivers still
 * filter by callId and verify `from` against the call's peer, so a
 * signal for another call (or from a third party) is ignored.
 * SEQUENCING: private joins are refused until those policies are
 * applied on the server — apply the backend SQL before/with the
 * release that ships this client (see RealtimeTopics).
 * The OFFER is the pingchat_calls row
 * itself, discovered by the callee via postgres_changes on
 * pingchat_calls (RLS-protected: the SELECT policy only lets a user see
 * rows where they are caller or callee) + the 10s ringing sweep + the
 * FCM push for a closed app.
 *
 * The calls row is still written (ringing + offer SDP, then status
 * updates) so call history exists and so a callee whose app was closed
 * can still find a ringing call when it opens (see incomingOfferFlow).
 *
 * Early ICE candidates (generated while createOffer runs, before the
 * row exists) are BUFFERED in the repository and flushed once the row
 * is ready — markCallRowReady() is called by insertCall (caller) and
 * by onOffer (callee, after the row is verified). A candidate sent
 * before the row exists can never reach a peer that does not know the
 * callId yet, so queuing is the only correct behaviour.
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

    /** Call ids whose pingchat_calls row exists (insertCall succeeded for
     *  the caller, or the offer arrived + was verified for the callee).
     *  Outgoing ICE candidates for a call NOT in this set are buffered
     *  in [pendingOutgoingCandidates] and flushed by [markCallRowReady]
     *  — see the class KDoc. Guarded by synchronised blocks: sendCandidate
     *  is called from WebRTC's observer threads via CallManager's scope. */
    private val rowReadyCalls = mutableSetOf<String>()
    private val pendingOutgoingCandidates = mutableMapOf<String, MutableList<IceCandidateJson>>()

    /** callId -> the OTHER party's user id, for routing signals to
     *  `user-<peerId>`. Filled by insertCall (caller: the callee) and
     *  markCallRowReady (callee: the caller); resolvePeerId falls back
     *  to the pingchat_calls row when a signal is sent before either
     *  ran (e.g. a busy auto-decline). Guarded by the same synchronised
     *  blocks as [pendingOutgoingCandidates]. */
    private val peerByCall = mutableMapOf<String, String>()

    /** Serialises joins of one user channel: the answer, candidate and
     *  status flows all call userChannel() concurrently, and without
     *  this one could drop the channel as "not subscribed" while
     *  another was still mid-join. */
    private val callChannelMutex = Mutex()

    /**
     * The pingchat_calls row for [callId] exists now — flush any ICE
     * candidates that were generated before it did (caller: insertCall
     * just succeeded; callee: the offer was verified against the row).
     * Safe to call twice; a second call is a no-op.
     */
    suspend fun markCallRowReady(callId: String, peerId: String? = null) {
        val queued = synchronized(pendingOutgoingCandidates) {
            if (peerId != null) peerByCall[callId] = peerId
            rowReadyCalls.add(callId)
            pendingOutgoingCandidates.remove(callId)?.toList().orEmpty()
        }
        queued.forEach { sendCandidateNow(callId, it) }
    }

    /** Forget one call's row-ready state + queued candidates (call ended). */
    fun clearCall(callId: String) {
        synchronized(pendingOutgoingCandidates) {
            rowReadyCalls.remove(callId)
            pendingOutgoingCandidates.remove(callId)
            peerByCall.remove(callId)
        }
    }

    // ---------- calls table ----------

    /**
     * Create the ringing call row with the caller's SDP offer. Returns
     * the row (null on failure).
     *
     * R1 (v3.2.8): the row IS the offer — no broadcast is sent. The
     * callee discovers it via postgres_changes on pingchat_calls (live)
     * + the ringing sweep (app opened later) + the FCM push (app
     * closed). On success the row is marked ready, flushing any ICE
     * candidates generated during createOffer.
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (row != null) markCallRowReady(callId, calleeId)
        return row
    }

    private suspend fun updateCall(callId: String, patch: Map<String, Any?>) {
        try {
            client.from("pingchat_calls").update({
                patch.forEach { (key, value) -> set(key, value) }
            }) {
                filter { eq("id", callId) }
            }
        } catch (e: CancellationException) {
            throw e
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
        } catch (e: CancellationException) {
            throw e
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
        } catch (e: CancellationException) {
            throw e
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
        } catch (e: CancellationException) {
            throw e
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
        } catch (e: CancellationException) {
            throw e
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
        } catch (e: CancellationException) {
            throw e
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    // ---------- signaling transport (Realtime Broadcast, private) ----------

    /** The private channel for signals addressed TO [userId]:
     *  `user-<uid>` (see RealtimeTopics). I join my OWN topic to
     *  receive; I join the PEER's topic only to send (the
     *  realtime.messages INSERT policy allows a non-blocked signed-in
     *  sender, the SELECT policy lets only the owner receive, so
     *  joining the peer's topic never lets me read their signals).
     *  The join is CONFIRMED (block = true waits for the server's
     *  SUBSCRIBED reply) and VERIFIED: RealtimeChannels marks a channel
     *  subscribed even when its 10s join times out (withTimeoutOrNull
     *  swallows the timeout, so the catch that clears the flag never
     *  runs) — collecting broadcasts on such a half-joined channel
     *  silently receives nothing, forever. A join that does not confirm
     *  drops the channel and retries, so the next attempt really
     *  re-joins; null after 3 attempts means the callers retry later
     *  instead of collecting on a dead channel. A refused join is also
     *  what happens until the realtime.messages policies for these
     *  topics are applied on the server (see RealtimeTopics). */
    private suspend fun userChannel(userId: String): RealtimeChannel? {
        val name = RealtimeTopics.user(userId)
        return callChannelMutex.withLock {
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

    /** My own signaling channel (receive side), null when signed out. */
    private suspend fun myChannel(): RealtimeChannel? {
        val me = myId() ?: return null
        return userChannel(me)
    }

    /**
     * The other party of [callId], for routing to `user-<peerId>`:
     * the registered peer if known, else the pingchat_calls row
     * (caller_id/callee_id — RLS only lets a party read it). Null
     * when neither knows (row not created yet / not a party), in
     * which case the signal cannot be routed and is dropped.
     */
    private suspend fun resolvePeerId(callId: String): String? {
        synchronized(pendingOutgoingCandidates) { peerByCall[callId] }
            ?.let { return it }
        val me = myId() ?: return null
        val row = try {
            client.from("pingchat_calls").select {
                filter { eq("id", callId) }
            }.decodeSingleOrNull<CallRow>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return null
        val peer = if (row.callerId == me) row.calleeId else row.callerId
        synchronized(pendingOutgoingCandidates) { peerByCall[callId] = peer }
        return peer
    }

    /**
     * Send one signal to the peer's `user-<peerId>` topic. Payload
     * shapes are unchanged ({callId, ..., from:{id,name}}). On
     * failure the cached channel is dropped and retried once on a
     * fresh channel (a mobile connection drop can leave a dead
     * cached channel); returns false only if both fail — or if the
     * peer cannot be resolved at all.
     */
    private suspend fun sendToPeer(callId: String, event: String, payload: Any): Boolean {
        val peerId = resolvePeerId(callId) ?: return false
        suspend fun attempt(): Boolean {
            val channel = userChannel(peerId) ?: return false
            return try {
                when (payload) {
                    is CallAnswerPayload -> channel.broadcast(event, payload)
                    is IceCandidatePayload -> channel.broadcast(event, payload)
                    is CallSignalPayload -> channel.broadcast(event, payload)
                    else -> return false
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }
        if (attempt()) return true
        RealtimeChannels.drop(RealtimeTopics.user(peerId))
        return attempt()
    }

    /** My own id as a signal sender (C6, 2026-12-05): every signal I
     *  send carries `from` so the receiver can check it against the
     *  call's peer. Name is empty here — only the id is verified;
     *  the offer already carries the real name (insertCall). */
    private fun myPeerInfo(): CallPeerInfo = CallPeerInfo(myId() ?: "", "")

    /** Callee: the callee's SDP answer for one call. Returns false when it could not be sent.
     *  The answer travels to the caller's `user-<uid>` topic; the row update
     *  is kept as well (call history + the caller's postgres_changes
     *  watcher could read it, but the broadcast is the live path). */
    suspend fun sendAnswer(callId: String, answer: SdpJson): Boolean {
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        return sendToPeer(callId, "call-answer", CallAnswerPayload(callId, answer, myPeerInfo()))
    }

    /**
     * One ICE candidate for the peer (broadcast to `user-<peerId>`).
     * If the call row does not exist yet (candidates generated
     * during createOffer, before insertCall), the candidate is QUEUED
     * and flushed by markCallRowReady() — the peer cannot know this
     * callId before the row exists, so sending now would lose it.
     */
    suspend fun sendCandidate(callId: String, candidate: IceCandidateJson) {
        val ready = synchronized(pendingOutgoingCandidates) {
            if (callId in rowReadyCalls) true
            else {
                pendingOutgoingCandidates.getOrPut(callId) { mutableListOf() }.add(candidate)
                false
            }
        }
        if (ready) sendCandidateNow(callId, candidate)
    }

    /** Broadcast one queued/ready candidate to the peer's topic. */
    private suspend fun sendCandidateNow(callId: String, candidate: IceCandidateJson) {
        sendToPeer(callId, "ice-candidate", IceCandidatePayload(callId, candidate, myPeerInfo()))
    }

    /** Tell the other side the call ended/declined (broadcast + row status). */
    suspend fun sendCallEnd(callId: String, status: String) {
        val event = if (status == "declined") "call-decline" else "call-end"
        sendToPeer(callId, event, CallSignalPayload(callId, myPeerInfo()))
        try {
            client.from("pingchat_calls").update({
                set("status", status)
            }) {
                filter { eq("id", callId) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // best-effort; markEnded/markDeclined also writes the status
        }
    }

    /** Drop every call channel (sign-out): my own + peers' user
     *  topics and the postgres_changes offer/status feeds. */
    suspend fun closeChannels() {
        RealtimeChannels.dropPrefix("user-")
        RealtimeChannels.dropPrefix("calls-")
        synchronized(pendingOutgoingCandidates) {
            rowReadyCalls.clear()
            pendingOutgoingCandidates.clear()
            peerByCall.clear()
        }
    }

    // ---------- incoming-signal flows ----------

    /**
     * Ringing calls for me (callee side). Emits one offer per new call.
     *
     * R1: the offer is discovered via postgres_changes INSERT on
     * pingchat_calls (filter callee_id = me, RLS-protected) on the
     * `calls-offers` channel — there is NO call-offer broadcast any
     * more. The flow object is created BEFORE subscribing (the join
     * payload is built from the filters registered so far — a filter
     * created after the join never reaches the server). The 10s sweep
     * below also catches a call that started while this app was closed
     * (push tap opens the app after the live event already went out) —
     * any still-ringing row for me from the last 7 days is emitted once
     * when collection starts if it is still inside the 30s ring window,
     * or marked missed (with a history entry) if the ring already timed
     * out while the app was closed.
     *
     * The flow NEVER completes while the caller collects it: if the
     * channel cannot be joined yet it retries instead of returning
     * (a completed flow used to end the incoming-call watch silently
     * for the rest of the session), and the still-ringing rows are
     * re-swept every 10s as a safety net. Duplicate offers are
     * de-duplicated by callId.
     */
    @OptIn(SupabaseInternal::class)
    fun incomingOfferFlow(): Flow<CallOfferPayload> = flow {
        val seen = mutableSetOf<String>()
        suspend fun emitOffer(payload: CallOfferPayload) {
            if (seen.add(payload.callId)) emit(payload)
        }
        val me = myId() ?: return@flow
        while (true) {
            sweepRingingOffers().forEach { emitOffer(it) }
            // Create the change flow BEFORE subscribing (see KDoc).
            val channel = try {
                RealtimeChannels.get("calls-offers") {
                    client.realtime.channel("calls-offers") { isPrivate = true }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (channel == null) {
                delay(5_000)
                continue
            }
            val inserts = channel.postgresChangeFlow<PostgresAction.Insert>("public") {
                table = "pingchat_calls"
                filter = "callee_id=eq.$me"
            }
            try {
                RealtimeChannels.ensureSubscribed("calls-offers")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
            if (channel.status.value != RealtimeChannel.Status.SUBSCRIBED) {
                RealtimeChannels.drop("calls-offers")
                delay(5_000)
                continue
            }
            try {
                merge(
                    inserts.map { },
                    flow {
                        while (true) {
                            delay(10_000)
                            emit(Unit)
                        }
                    }
                ).collect {
                    sweepRingingOffers().forEach { emitOffer(it) }
                }
            } catch (e: CancellationException) {
                throw e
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
                offers += CallOfferPayload(
                    callId = row.id,
                    conversationId = row.conversationId,
                    from = CallPeerInfo(row.callerId, row.callerName ?: ""),
                    kind = row.kind,
                    sdp = offer
                )
            }
            offers
        } catch (e: CancellationException) {
            throw e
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * A ringing call that went away (caller hung up / call ended while we
     * were still ringing). Emits the call id to dismiss the dialog.
     *
     * R1: the signal is the calls row itself — postgres_changes UPDATE
     * on pingchat_calls (filter callee_id = me) on the `calls-status`
     * channel. The new row is decoded; only rows that moved to
     * "declined" or "ended" are emitted, with `from` taken from the ROW
     * (trusted — the caller_id on the row, not a broadcast claim).
     * Retries the subscribe like [incomingOfferFlow] instead of ending
     * silently when the channel cannot be joined yet.
     */
    @OptIn(SupabaseInternal::class)
    fun incomingCancelFlow(): Flow<CallSignalPayload> = flow {
        val me = myId() ?: return@flow
        while (true) {
            val channel = try {
                RealtimeChannels.get("calls-status") {
                    client.realtime.channel("calls-status") { isPrivate = true }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (channel == null) {
                delay(5_000)
                continue
            }
            // Create the change flow BEFORE subscribing (see
            // incomingOfferFlow's KDoc — same ordering rule).
            val updates = channel.postgresChangeFlow<PostgresAction.Update>("public") {
                table = "pingchat_calls"
                filter = "callee_id=eq.$me"
            }
            try {
                RealtimeChannels.ensureSubscribed("calls-status")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
            if (channel.status.value != RealtimeChannel.Status.SUBSCRIBED) {
                RealtimeChannels.drop("calls-status")
                delay(5_000)
                continue
            }
            try {
                updates.collect { action ->
                    val row = action.decodeRecordOrNull<CallRow>() ?: return@collect
                    if (row.calleeId != me) return@collect
                    if (row.status != "declined" && row.status != "ended") return@collect
                    emit(
                        CallSignalPayload(
                            callId = row.id,
                            from = CallPeerInfo(row.callerId, row.callerName ?: "")
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
            delay(5_000)
        }
    }

    /** The callee's SDP answer for one call (caller side).
     *  Collected on my own `user-<myId>` topic, filtered by callId
     *  (CallManager also verifies `from` is the call's peer). */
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
            delay(3_000)
        }
    }

    /**
     * Terminal status of one call (caller side): emits "declined" or
     * "ended" once the peer sends it (broadcast to my `user-<myId>`).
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
            delay(3_000)
        }
    }

    /** The peer's ICE candidates for one call, in arrival order.
     *  Collected on my own `user-<myId>` topic, filtered by callId. */
    @OptIn(SupabaseInternal::class)
    fun candidatesFlow(callId: String): Flow<IceCandidatePayload> = flow {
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
            delay(3_000)
        }
    }
}
