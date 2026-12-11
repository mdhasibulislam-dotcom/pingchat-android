package com.mdhasibulislam.pingchat.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import kotlin.coroutines.resume
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.time.Instant
import java.util.UUID

/**
 * Real audio/video calls: WebRTC peer connection + Realtime Broadcast
 * signaling (v3.0.0 — private per-user topics `user-<uid>` since
 * 2026-12-11, see RealtimeTopics). One call at a time, app-wide:
 * the incoming-call dialog and the in-call screen are rendered from
 * MainScreen, whatever tab the user is on.
 *
 * Started once per sign-in from MainActivity (CallManager.start) and
 * stopped on sign-out. All WebRTC work happens on the calling thread
 * (main) for setup; media flows on WebRTC's own threads.
 *
 * NOTE: this is a separate Supabase system from the web app — native users
 * can only call other native (Supabase) users, not web users.
 */
object CallManager {
    private val repo = CallRepository()
    private val privacyRepo = PrivacyRepository()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _incoming = MutableStateFlow<IncomingCall?>(null)
    val incoming: StateFlow<IncomingCall?> = _incoming.asStateFlow()

    private val _session = MutableStateFlow<CallSession?>(null)
    val session: StateFlow<CallSession?> = _session.asStateFlow()

    private val _localVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val localVideoTrack: StateFlow<VideoTrack?> = _localVideoTrack.asStateFlow()

    private val _remoteVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteVideoTrack: StateFlow<VideoTrack?> = _remoteVideoTrack.asStateFlow()

    /** Short user-facing error (shown once by the UI, then cleared). */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun clearError() {
        _error.value = null
    }

    /** Post a short error for the UI to show once. */
    fun postError(message: String) {
        _error.value = message
    }

    // ---------- setup ----------

    private var appContext: Context? = null
    // @Volatile: these are written on the UI/main thread (start/stop)
    // and read from the signaling scope and WebRTC callback threads.
    @Volatile private var myId: String? = null
    private var ringtoneEnabled = true
    @Volatile private var started = false

    private val signalJobs = mutableListOf<Job>()
    private val callSignalJobs = mutableListOf<Job>()

    /** EGL context shared by the local preview + remote video renderers. */
    val eglContext: EglBase.Context? get() = eglBase?.eglBaseContext

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var capturer: CameraVideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var localVideoTrackObj: VideoTrack? = null
    private var ringtone: Ringtone? = null
    private var audioManager: AudioManager? = null

    @Volatile private var currentCallId: String? = null
    @Volatile private var currentPeerId: String? = null
    private var currentKind: String? = null
    private var currentConversationId: String? = null
    private var currentDirection: String? = null
    private var currentOffer: SdpJson? = null
    /** True once the pingchat_calls row for this call exists (insertCall
     *  succeeded for the caller, or the offer arrived for the callee) —
     *  only then is there a finished call worth recording in history. */
    private var callRowExists = false
    private var callStartedAtMillis: Long? = null
    private var noAnswerJob: Job? = null
    private var timerJob: Job? = null
    private val pendingCandidates = mutableListOf<IceCandidateJson>()

    /** Watch Realtime Broadcast for ringing calls addressed to me. */
    suspend fun start(context: Context, userId: String, prefs: Prefs) {
        if (started && myId == userId) return
        stop()
        started = true
        appContext = context.applicationContext
        myId = userId
        ringtoneEnabled = prefs.ringtoneEnabled
        // Job lists are mutated from both the UI thread (start/stop)
        // and the signaling scope (attach/detach) — guard every access.
        val offerJob = scope.launch { repo.incomingOfferFlow().collect { onOffer(it) } }
        val cancelJob = scope.launch { repo.incomingCancelFlow().collect { onCancel(it) } }
        synchronized(signalJobs) {
            signalJobs += offerJob
            signalJobs += cancelJob
        }
    }

    /** End any call and stop listening (sign-out). Suspends until the
     *  call channels are really dropped: stop() used to drop them in a
     *  fire-and-forget launch, so a start() that followed immediately
     *  (sign-out then sign-in in the same process) could subscribe its
     *  fresh call channels and then have the still-pending drop
     *  unsubscribe them again — the incoming-call watch sat on a
     *  dead channel forever, with no error and no retry. Awaiting the
     *  close here removes that race; both call sites (MainActivity's
     *  LaunchedEffect, and start() above) already run in a coroutine. */
    suspend fun stop() {
        val s = _session.value
        if (s != null && currentPeerId != null) {
            val callId = s.callId
            val duration = s.durationSec
            scope.launch {
                try {
                    repo.sendCallEnd(callId, "ended")
                    repo.markEnded(callId, duration)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                }
            }
        }
        try {
            repo.closeChannels()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        started = false
        val jobs = synchronized(signalJobs) {
            val copy = signalJobs.toList()
            signalJobs.clear()
            copy
        }
        jobs.forEach { it.cancel() }
        val callJobs = synchronized(callSignalJobs) {
            val copy = callSignalJobs.toList()
            callSignalJobs.clear()
            copy
        }
        callJobs.forEach { it.cancel() }
        noAnswerJob?.cancel()
        timerJob?.cancel()
        stopRingtone()
        endCallInternal(null)
        _incoming.value = null
        myId = null
    }

    /** Per-call listeners: answer (caller only), ICE candidates, end/decline.
     *  Idempotent per callId: the callee attaches these when the offer
     *  rings (onOffer) AND acceptCall attaches them again — without the
     *  guard the candidate/status flows would be collected twice. */
    private var listenersCallId: String? = null

    private fun attachCallListeners(callId: String, outgoing: Boolean) {
        if (listenersCallId == callId) return
        detachCallListeners()
        listenersCallId = callId
        val jobs = mutableListOf<Job>()
        if (outgoing) {
            jobs += scope.launch { repo.answerFlow(callId).collect { onAnswer(it) } }
        }
        jobs += scope.launch { repo.candidatesFlow(callId).collect { onCandidate(it) } }
        jobs += scope.launch { repo.callStatusFlow(callId).collect { onCallStatus(it) } }
        synchronized(callSignalJobs) { callSignalJobs += jobs }
    }

    private fun detachCallListeners() {
        val jobs = synchronized(callSignalJobs) {
            val copy = callSignalJobs.toList()
            callSignalJobs.clear()
            copy
        }
        jobs.forEach { it.cancel() }
        listenersCallId = null
    }

    // ---------- outgoing call ----------

    /**
     * Start an audio/video call to [peer]. Returns null on success, or a
     * short error message for the UI to toast. Caller must already have
     * checked the peer is online and the CAMERA + RECORD_AUDIO permission.
     */
    suspend fun startCall(peer: Profile, kind: String, conversationId: String): String? {
        val me = myId ?: return "You are not signed in."
        if (_session.value != null || _incoming.value != null) return "You are already in a call."
        // v3.1.0 Privacy — the CALLEE's Calls setting decides who may
        // call them (Everybody / Friends / Nobody); blocked either way
        // is also refused here, before any WebRTC setup or ringing.
        // Bounded: the check is several sequential network calls, and
        // without a timeout a stalled network left the tap doing
        // nothing at all (no Calling screen, no error) indefinitely.
        // A timeout fails OPEN, exactly like a check failure.
        val allowed = try {
            withTimeoutOrNull(10_000) { privacyRepo.canCallUser(peer.id) } ?: true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            true // on a check failure, do not block the call
        }
        if (!allowed) return "This person does not accept calls from you."
        val context = appContext ?: return "Call setup is not ready yet."
        val callId = UUID.randomUUID().toString()
        ensureFactory(context)
        if (!createLocalTracks(kind, context)) {
            return "Microphone/camera unavailable. Check the permission and try again."
        }
        val pc = makePeerConnection(callId, peer.id) ?: run {
            stopLocalTracks()
            return "Could not start call. Try again."
        }
        peerConnection = pc
        currentCallId = callId
        currentPeerId = peer.id
        currentKind = kind
        currentConversationId = conversationId
        currentDirection = "outgoing"
        // R1 (v3.2.8): ICE candidates are generated during createOffer /
        // setLocalDescription below, before insertCall runs — the repo
        // QUEUES them until the row exists (markCallRowReady in
        // insertCall flushes them), so none are lost.
        attachCallListeners(callId, outgoing = true)
        setAudioMode(kind)
        _session.value = CallSession(
            callId = callId, peer = peer, kind = kind,
            status = CallStatus.CALLING, direction = "outgoing",
            speakerOn = kind == "video"
        )
        val offer = withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine<SessionDescription?> { cont ->
                pc.createOffer(object : SdpObserver {
                    override fun onCreateSuccess(desc: SessionDescription) {
                        if (cont.isActive) cont.resume(desc)
                    }

                    override fun onCreateFailure(error: String) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onSetSuccess() {}
                    override fun onSetFailure(error: String) {}
                }, MediaConstraints())
            }
        }
        if (offer == null) {
            endCallInternal(null)
            return "Could not start call. Try again."
        }
        val localOk = withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine<Boolean> { cont ->
                pc.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onSetFailure(error: String) {
                        if (cont.isActive) cont.resume(false)
                    }

                    override fun onCreateSuccess(desc: SessionDescription) {}
                    override fun onCreateFailure(error: String) {}
                }, offer)
            }
        } ?: false
        if (!localOk) {
            endCallInternal(null)
            return "Could not start call. Try again."
        }
        val myName = SessionManager.profile.value?.fullName?.ifBlank {
            SessionManager.profile.value?.username
        } ?: "Someone"
        // The ringing call row IS the offer record: creating it rings the callee.
        val row = repo.insertCall(
            callId, conversationId, me, peer.id, kind, myName,
            SdpJson(offer.type.canonicalForm(), offer.description)
        )
        if (row == null) {
            endCallInternal(null)
            return "Could not reach the other side. Check your connection and try again."
        }
        callRowExists = true
        // M9 (v3.2.8): keep the call alive if the app is backgrounded —
        // the foreground service holds a mic/camera service type while
        // this call runs.
        startCallService(peer, kind)
        // WhatsApp-style ring: push the callee even if the app is closed.
        // C3: the function looks the callee's token up server-side.
        scope.launch {
            PushSender.sendPush(
                peer.id, myName,
                if (kind == "video") "Incoming video call" else "Incoming voice call",
                mapOf("type" to "call", "callId" to callId, "kind" to kind)
            )
        }
        startNoAnswerTimer(callId)
        return null
    }

    /**
     * v3.1.1: a call push arrived (FCM data message, type "call") —
     * load that call's ringing row right now and ring immediately
     * instead of waiting for the 10s sweep in incomingOfferFlow.
     * No-op when not started, already in a call, or already ringing
     * for this call; onOffer handles busy / privacy / duplicate cases.
     */
    fun onCallPush(callId: String) {
        if (!started) return
        scope.launch {
            if (_incoming.value?.callId == callId) return@launch
            if (_session.value != null) return@launch
            val offer = try {
                repo.loadRingingOffer(callId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: return@launch
            onOffer(offer)
        }
    }

    // ---------- incoming call ----------

    private fun onOffer(payload: CallOfferPayload) {
        scope.launch {
            // The same offer can arrive twice (live broadcast + the ringing
            // sweep in incomingOfferFlow) — never auto-decline my own call.
            if (_incoming.value?.callId == payload.callId) return@launch
            // C6 (2026-12-05): NEVER trust the broadcast's `from` — verify
            // the offer against the pingchat_calls row first. The row's
            // INSERT policy enforces caller_id = auth.uid(), so the row's
            // caller is the truth; a broadcast with no row (or a caller /
            // SDP that does not match the row) is forged or stale and is
            // ignored silently — no ring, no decline, no history row.
            // loadRingingOffer only returns rows addressed to me that are
            // still ringing with an offer SDP inside the 30s window.
            val verified = try {
                repo.loadRingingOffer(payload.callId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (verified == null || verified.from.id != payload.from.id ||
                verified.sdp != payload.sdp
            ) {
                return@launch
            }
            if (_session.value != null || _incoming.value != null) {
                // Busy: auto-decline so the caller is not left ringing.
                repo.sendCallEnd(payload.callId, "declined")
                repo.markDeclined(payload.callId)
                recordHistory(
                    callId = payload.callId, peerId = payload.from.id,
                    peerName = payload.from.name, kind = payload.kind,
                    direction = "incoming", status = "missed",
                    startedAtMillis = null, durationSec = null
                )
                return@launch
            }
            // v3.1.0 Privacy — MY Calls setting decides who may ring me
            // (Everybody / Friends / Nobody; blocked callers too). A
            // refused call is declined silently for the caller, never
            // rings here, and leaves no history row on my side.
            // Bounded like the caller-side check: a stalled network
            // must not leave a ringing call unanswered forever.
            val allowed = try {
                withTimeoutOrNull(10_000) { privacyRepo.canReceiveCallFrom(payload.from.id) } ?: true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                true // on a check failure, let the call ring
            }
            if (!allowed) {
                repo.sendCallEnd(payload.callId, "declined")
                repo.markDeclined(payload.callId)
                return@launch
            }
            val peerProfile = repo.loadProfile(payload.from.id)
            val peer = peerProfile ?: Profile(
                id = payload.from.id, username = "", fullName = payload.from.name
            )
            currentCallId = payload.callId
            currentPeerId = payload.from.id
            currentKind = payload.kind
            currentConversationId = payload.conversationId
            currentDirection = "incoming"
            currentOffer = payload.sdp
            callRowExists = true
            // R1 (v3.2.8): the row is verified, so this call is ready —
            // mark it and flush any of MY queued candidates. Then listen
            // for this call's ICE candidates + end/decline NOW, while it
            // is still ringing — not only in acceptCall. The caller's ICE
            // gathering runs during createOffer / setLocalDescription,
            // i.e. entirely inside the ringing window, and broadcast is
            // fire-and-forget: candidates sent before acceptCall attached
            // the listener were lost, so the callee's peer connection
            // never learned the caller's (relay) addresses and media
            // could never connect. attachCallListeners is idempotent per
            // callId, so the acceptCall attach below is a harmless no-op.
            scope.launch { repo.markCallRowReady(payload.callId, payload.from.id) }
            attachCallListeners(payload.callId, outgoing = false)
            _incoming.value = IncomingCall(
                callId = payload.callId,
                conversationId = payload.conversationId,
                peerId = payload.from.id,
                peerName = peer.fullName.ifBlank { peer.username }.ifBlank { payload.from.name },
                kind = payload.kind,
                offer = payload.sdp
            )
            startRingtone()
            noAnswerJob?.cancel()
            noAnswerJob = scope.launch {
                delay(CallRepository.CALL_TIMEOUT_MS)
                if (_incoming.value?.callId == payload.callId) {
                    stopRingtone()
                    _incoming.value = null
                    repo.markMissed(payload.callId)
                    recordHistory(
                        callId = payload.callId, peerId = payload.from.id,
                        peerName = payload.from.name, kind = payload.kind,
                        direction = "incoming", status = "missed",
                        startedAtMillis = null, durationSec = null
                    )
                    clearCurrent()
                }
            }
        }
    }

    /**
     * Accept the ringing incoming call. [acceptKind] is "audio" or "video"
     * (the user may answer a video offer as audio-only). Returns null on
     * success, or a short error message.
     */
    suspend fun acceptCall(acceptKind: String): String? {
        val inc = _incoming.value ?: return "No incoming call."
        val context = appContext ?: return "Call setup is not ready yet."
        noAnswerJob?.cancel()
        stopRingtone()
        _incoming.value = null
        val kind = acceptKind
        ensureFactory(context)
        if (!createLocalTracks(kind, context)) {
            scope.launch {
                repo.sendCallEnd(inc.callId, "declined")
                repo.markDeclined(inc.callId)
            }
            recordHistory(
                callId = inc.callId, peerId = inc.peerId, peerName = inc.peerName,
                kind = inc.kind, direction = "incoming", status = "declined",
                startedAtMillis = null, durationSec = null
            )
            clearCurrent()
            return "Microphone/camera unavailable. Check the permission and try again."
        }
        val peerProfile = repo.loadProfile(inc.peerId)
        val peer = peerProfile ?: Profile(id = inc.peerId, username = "", fullName = inc.peerName)
        val pc = makePeerConnection(inc.callId, inc.peerId) ?: run {
            stopLocalTracks()
            // Nothing is sent to the caller here, so they time out and see
            // it as missed — same on my side.
            recordHistory(
                callId = inc.callId, peerId = inc.peerId, peerName = inc.peerName,
                kind = inc.kind, direction = "incoming", status = "missed",
                startedAtMillis = null, durationSec = null
            )
            clearCurrent()
            return "Could not answer call. Try again."
        }
        peerConnection = pc
        attachCallListeners(inc.callId, outgoing = false)
        currentKind = kind
        setAudioMode(kind)
        _session.value = CallSession(
            callId = inc.callId, peer = peer, kind = kind,
            status = CallStatus.ACTIVE, direction = "incoming",
            speakerOn = kind == "video"
        )
        val remoteOk = withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine<Boolean> { cont ->
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onSetFailure(error: String) {
                        if (cont.isActive) cont.resume(false)
                    }

                    override fun onCreateSuccess(desc: SessionDescription) {}
                    override fun onCreateFailure(error: String) {}
                }, SessionDescription(SessionDescription.Type.fromCanonicalForm(inc.offer.type), inc.offer.sdp))
            }
        } ?: false
        if (!remoteOk) {
            scope.launch {
                repo.sendCallEnd(inc.callId, "declined")
                repo.markDeclined(inc.callId)
            }
            endCallInternal(null)
            return "Could not answer call. Try again."
        }
        val answer = withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine<SessionDescription?> { cont ->
                pc.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(desc: SessionDescription) {
                        if (cont.isActive) cont.resume(desc)
                    }

                    override fun onCreateFailure(error: String) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onSetSuccess() {}
                    override fun onSetFailure(error: String) {}
                }, MediaConstraints())
            }
        }
        if (answer == null) {
            endCallInternal(null)
            return "Could not answer call. Try again."
        }
        val localOk = withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine<Boolean> { cont ->
                pc.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onSetFailure(error: String) {
                        if (cont.isActive) cont.resume(false)
                    }

                    override fun onCreateSuccess(desc: SessionDescription) {}
                    override fun onCreateFailure(error: String) {}
                }, answer)
            }
        } ?: false
        if (!localOk) {
            endCallInternal(null)
            return "Could not answer call. Try again."
        }
        // M4: the network can drop right at Accept — sending the answer
        // must never crash the app. A failed send ends the call cleanly
        // instead (the caller sees it as declined).
        val answerSent = try {
            repo.sendAnswer(inc.callId, SdpJson(answer.type.canonicalForm(), answer.description))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (!answerSent) {
            scope.launch {
                repo.sendCallEnd(inc.callId, "declined")
                repo.markDeclined(inc.callId)
            }
            endCallInternal(null)
            return "Could not send the answer. Check your connection and try again."
        }
        repo.markAccepted(inc.callId)
        // M9 (v3.2.8): the call is live now — keep it alive if the app
        // is backgrounded.
        startCallService(peer, kind)
        flushPendingCandidates()
        return null
    }

    /** Decline the ringing incoming call. */
    suspend fun declineCall() {
        val inc = _incoming.value ?: return
        noAnswerJob?.cancel()
        stopRingtone()
        _incoming.value = null
        recordHistory(
            callId = inc.callId, peerId = inc.peerId, peerName = inc.peerName,
            kind = inc.kind, direction = "incoming", status = "declined",
            startedAtMillis = null, durationSec = null
        )
        repo.sendCallEnd(inc.callId, "declined")
        repo.markDeclined(inc.callId)
        clearCurrent()
    }

    // ---------- signaling handlers (Realtime Broadcast) ----------

    private fun onAnswer(payload: CallAnswerPayload) {
        val s = _session.value ?: return
        if (s.callId != payload.callId || s.status != CallStatus.CALLING) return
        // R1 (v3.2.8): the answer MUST come from the call's peer.
        // `from` is required on every signal now (non-nullable in the
        // model) — a payload without it cannot decode, and a payload
        // with the wrong sender is ignored. This closes the call-MITM
        // hole where omitting `from` bypassed the check.
        if (payload.from.id != s.peer.id) return
        noAnswerJob?.cancel()
        val pc = peerConnection ?: return
        pc.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                scope.launch { flushPendingCandidates() }
            }

            override fun onSetFailure(error: String) {
                scope.launch { endCallInternal("Call failed. Try again.") }
            }

            override fun onCreateSuccess(desc: SessionDescription) {}
            override fun onCreateFailure(error: String) {}
        }, SessionDescription(SessionDescription.Type.fromCanonicalForm(payload.sdp.type), payload.sdp.sdp))
        _session.update { it?.copy(status = CallStatus.ACTIVE) }
    }

    private fun onCandidate(payload: IceCandidatePayload) {
        // Gated on the current call, NOT on _session: during ringing
        // the callee has no session yet, and candidates arriving then
        // must be queued (pendingCandidates) for acceptCall to flush —
        // dropping them here was the same lost-candidates bug as the
        // missing listener (see onOffer).
        val callId = currentCallId ?: return
        if (payload.callId != callId) return
        // R1 (v3.2.8): the candidate MUST come from the call's peer —
        // `from` is required now (see onAnswer).
        val peerId = currentPeerId ?: return
        if (payload.from.id != peerId) return
        val pc = peerConnection
        val cand = IceCandidate(
            payload.candidate.sdpMid,
            payload.candidate.sdpMLineIndex,
            payload.candidate.candidate
        )
        if (pc != null && pc.remoteDescription != null) {
            try {
                pc.addIceCandidate(cand)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
        } else {
            // M10 (2026-12-05): pendingCandidates is touched from
            // several Dispatchers.Default coroutines — guard it.
            synchronized(pendingCandidates) { pendingCandidates.add(payload.candidate) }
        }
    }

    private fun flushPendingCandidates() {
        val pc = peerConnection ?: return
        val queued = synchronized(pendingCandidates) {
            val copy = pendingCandidates.toList()
            pendingCandidates.clear()
            copy
        }
        queued.forEach { cand ->
            try {
                pc.addIceCandidate(IceCandidate(cand.sdpMid, cand.sdpMLineIndex, cand.candidate))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
        }
    }

    /** The call doc reached a terminal status (caller side). */
    private fun onCallStatus(status: String) {
        when (status) {
            "declined" -> onDecline()
            "ended" -> onRemoteEnd()
        }
    }

    private fun onDecline() {
        val s = _session.value ?: return
        noAnswerJob?.cancel()
        scope.launch { repo.markDeclined(s.callId) }
        endCallInternal("Call declined.")
    }

    private fun onRemoteEnd() {
        val s = _session.value ?: return
        endCallInternal(null)
    }

    private fun onCancel(payload: CallSignalPayload) {
        // R1 (v3.2.8): the cancel/end MUST come from the call's peer
        // (incoming peer, or the session peer when already in a call).
        // `from` is required now (see onAnswer) — a signal without a
        // sender, or from anyone else, is ignored.
        val expectedPeer = _incoming.value?.peerId ?: _session.value?.peer?.id
        if (expectedPeer != null && payload.from.id != expectedPeer) return
        // The caller hung up while we were still ringing: stop ringing.
        val inc = _incoming.value
        if (inc != null && inc.callId == payload.callId) {
            noAnswerJob?.cancel()
            stopRingtone()
            _incoming.value = null
            // A call the caller cancelled while ringing is a missed call for us.
            recordHistory(
                callId = inc.callId, peerId = inc.peerId, peerName = inc.peerName,
                kind = inc.kind, direction = "incoming", status = "missed",
                startedAtMillis = null, durationSec = null
            )
            clearCurrent()
            return
        }
        val s = _session.value ?: return
        if (s.callId != payload.callId) return
        endCallInternal(null)
    }

    // ---------- hang up / in-call controls ----------

    /** Hang up: tell the other side, mark the row ended, tear down locally. */
    suspend fun endCall() {
        val s = _session.value ?: return
        noAnswerJob?.cancel()
        val wasAnswered = s.status == CallStatus.ACTIVE && callStartedAtMillis != null
        repo.sendCallEnd(s.callId, "ended")
        repo.markEnded(s.callId, s.durationSec.takeIf { wasAnswered })
        endCallInternal(null)
    }

    /** Mute / unmute my microphone. */
    fun toggleMute() {
        val track = localAudioTrack ?: return
        track.setEnabled(!track.enabled())
        _session.update { it?.copy(muted = !track.enabled()) }
    }

    /** Speakerphone on/off (video calls start on speaker, audio on earpiece). */
    fun toggleSpeaker() {
        val am = audioManager ?: return
        val on = !am.isSpeakerphoneOn
        am.isSpeakerphoneOn = on
        _session.update { it?.copy(speakerOn = on) }
    }

    /** Turn my camera off/on (video calls). */
    fun toggleCamera() {
        val track = localVideoTrackObj ?: return
        track.setEnabled(!track.enabled())
        _session.update { it?.copy(cameraEnabled = track.enabled()) }
    }

    /** Switch between front and back camera (video calls). */
    fun switchCamera() {
        try {
            capturer?.switchCamera(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
    }

    // ---------- peer connection ----------

    private fun ensureFactory(context: Context) {
        if (factory != null) return
        val egl = EglBase.create()
        eglBase = egl
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions()
        )
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
    }

    /** Mic (+ camera for video): local tracks the peer will receive. */
    private fun createLocalTracks(kind: String, context: Context): Boolean {
        val f = factory ?: return false
        // Kept in a field so stopLocalTracks can dispose it — a local
        // val here leaked the native audio source on every call.
        val newAudioSource = f.createAudioSource(MediaConstraints())
        audioSource = newAudioSource
        localAudioTrack = f.createAudioTrack("ARDAMSa0", newAudioSource)
        if (kind == "video") {
            val egl = eglBase ?: run {
                stopLocalTracks()
                return false
            }
            val source = f.createVideoSource(false)
            if (!startVideoCapture(context, source, egl.eglBaseContext)) {
                try {
                    source.dispose()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                }
                // Do not leak the audio track/source on a failed start.
                stopLocalTracks()
                return false
            }
            videoSource = source
            localVideoTrackObj = f.createVideoTrack("ARDAMSv0", source)
            _localVideoTrack.value = localVideoTrackObj
        }
        return true
    }

    /**
     * v3.2.5: open the front camera and start capturing, with
     * fallbacks. Previously this was Camera2 only at a fixed 1280x720@30
     * with a null CameraEventsHandler — on devices where Camera2 fails
     * (some Redmi/Xiaomi Camera2 quirks) the call connected with audio
     * but no video frames were ever produced and nothing told the user.
     * Now a real events handler surfaces a camera error (the call ends
     * cleanly with a toast instead of sitting black), and capture falls
     * back to Camera1, then to 640x480, before giving up.
     */
    private fun startVideoCapture(
        context: Context,
        source: VideoSource,
        eglContext: EglBase.Context
    ): Boolean {
        val handler = object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(errorDescription: String?) {
                scope.launch {
                    endCallInternal("Camera error. The call has ended.")
                }
            }

            override fun onCameraDisconnected() {}
            override fun onCameraFreezed(freezeDurationMs: String) {}
            override fun onCameraOpening(cameraName: String?) {}
            override fun onFirstFrameAvailable() {}
            override fun onCameraClosed() {}
        }
        // (width, height, fps) to try, best first.
        val resolutions = listOf(Triple(1280, 720, 30), Triple(640, 480, 30))
        val enumerators: List<CameraEnumerator> = listOf(
            Camera2Enumerator(context),
            Camera1Enumerator()
        )
        for (enumerator in enumerators) {
            val names = try {
                enumerator.deviceNames
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyArray()
            }
            val front = names.firstOrNull {
                try {
                    enumerator.isFrontFacing(it)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
            } ?: names.firstOrNull() ?: continue
            for ((width, height, fps) in resolutions) {
                val cap = try {
                    enumerator.createCapturer(front, handler)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                } as? CameraVideoCapturer ?: continue
                try {
                    cap.initialize(
                        SurfaceTextureHelper.create("CaptureThread", eglContext),
                        context.applicationContext,
                        source.capturerObserver
                    )
                    cap.startCapture(width, height, fps)
                    capturer = cap
                    return true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    try {
                        cap.dispose()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return false
    }

    private fun makePeerConnection(callId: String, peerId: String): PeerConnection? {
        val f = factory ?: return null
        val iceServers = CallRepository.ICE_SERVERS.map { server ->
            val builder = PeerConnection.IceServer.builder(server.urls)
            if (server.username != null) builder.setUsername(server.username)
            if (server.credential != null) builder.setPassword(server.credential)
            builder.createIceServer()
        }
        val config = PeerConnection.RTCConfiguration(iceServers)
        val pc = f.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                scope.launch {
                    repo.sendCandidate(
                        callId,
                        IceCandidateJson(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex)
                    )
                }
            }

            override fun onAddTrack(receiver: RtpReceiver, streams: Array<MediaStream>) {
                val track = receiver.track()
                if (track is VideoTrack) {
                    _remoteVideoTrack.value = track
                    _session.update { it?.copy(hasRemoteVideo = true) }
                }
            }

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                if (state == PeerConnection.PeerConnectionState.CONNECTED) {
                    onConnected()
                } else if (state == PeerConnection.PeerConnectionState.FAILED) {
                    scope.launch {
                        endCallInternal("Connection failed. The other side may be unreachable.")
                    }
                }
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(channel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return null
        localAudioTrack?.let { pc.addTrack(it, listOf("ARDAMS")) }
        localVideoTrackObj?.let { pc.addTrack(it, listOf("ARDAMS")) }
        return pc
    }

    /** Media is flowing: start the call timer. */
    private fun onConnected() {
        if (callStartedAtMillis != null) return
        callStartedAtMillis = System.currentTimeMillis()
        _session.update { it?.copy(startedAtMillis = callStartedAtMillis) }
        startTimer()
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (true) {
                delay(1000)
                val started = callStartedAtMillis ?: break
                val sec = ((System.currentTimeMillis() - started) / 1000).toInt()
                _session.update { it?.copy(durationSec = sec) }
            }
        }
    }

    private fun startNoAnswerTimer(callId: String) {
        noAnswerJob?.cancel()
        noAnswerJob = scope.launch {
            delay(CallRepository.CALL_TIMEOUT_MS)
            if (currentCallId == callId && _session.value?.status == CallStatus.CALLING) {
                repo.markMissed(callId)
                endCallInternal("No answer — call marked as missed.")
            }
        }
    }

    // ---------- teardown ----------

    /**
     * Save my own history row for a finished call (best-effort, never
     * throws — the insert itself swallows errors). Each side records its
     * own row, so deleting it later removes the history for me only.
     */
    private fun recordHistory(
        callId: String,
        peerId: String,
        peerName: String?,
        kind: String,
        direction: String,
        status: String,
        startedAtMillis: Long?,
        durationSec: Int?
    ) {
        val me = myId ?: return
        val startedAt = startedAtMillis?.let { Instant.ofEpochMilli(it).toString() }
        scope.launch {
            repo.insertCallHistory(
                userId = me,
                callId = callId,
                peerId = peerId,
                peerName = peerName,
                kind = kind,
                direction = direction,
                status = status,
                startedAt = startedAt,
                endedAt = Instant.now().toString(),
                durationSeconds = durationSec.takeIf { status == "ended" }
            )
        }
    }

    /** Local teardown only (remote side ended/declined, or an error).
     *  @Synchronized: teardown can be triggered from the UI thread
     *  (hang up), the signaling scope (remote ended) and WebRTC
     *  callbacks (camera error) at the same time — without the lock
     *  two teardowns could both see the session and double-record
     *  history / double-dispose tracks. */
    @Synchronized
    private fun endCallInternal(message: String?) {
        // M9: the foreground service ends with the call.
        stopCallService()
        // A session with a calls row is a finished call: save my history
        // entry before the state is torn down. Setup failures (no row yet)
        // and repeat teardowns (session already null) record nothing.
        val s = _session.value
        val callId = currentCallId
        val peerId = currentPeerId
        val kind = currentKind
        val direction = currentDirection
        if (s != null && callRowExists && callId != null && peerId != null &&
            kind != null && direction != null
        ) {
            val answered = s.status == CallStatus.ACTIVE && callStartedAtMillis != null
            recordHistory(
                callId = callId,
                peerId = peerId,
                peerName = s.peer.fullName.ifBlank { s.peer.username }.takeIf { it.isNotBlank() },
                kind = kind,
                direction = direction,
                status = if (answered) "ended" else "unanswered",
                startedAtMillis = callStartedAtMillis,
                durationSec = s.durationSec.takeIf { answered }
            )
        }
        noAnswerJob?.cancel()
        timerJob?.cancel()
        detachCallListeners()
        stopRingtone()
        if (callId != null) repo.clearCall(callId)
        try {
            peerConnection?.close()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        peerConnection = null
        stopLocalTracks()
        resetAudioMode()
        _session.value = null
        _remoteVideoTrack.value = null
        _localVideoTrack.value = null
        synchronized(pendingCandidates) { pendingCandidates.clear() }
        currentCallId = null
        currentPeerId = null
        currentKind = null
        currentConversationId = null
        currentDirection = null
        currentOffer = null
        callRowExists = false
        callStartedAtMillis = null
        if (message != null) _error.value = message
    }

    private fun stopLocalTracks() {
        try {
            capturer?.stopCapture()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        try {
            capturer?.dispose()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        capturer = null
        // Tracks before their sources: a track must not outlive the
        // source it was created from.
        try {
            localVideoTrackObj?.dispose()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        localVideoTrackObj = null
        try {
            videoSource?.dispose()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        videoSource = null
        try {
            localAudioTrack?.dispose()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        localAudioTrack = null
        try {
            audioSource?.dispose()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        audioSource = null
    }

    private fun clearCurrent() {
        detachCallListeners()
        currentCallId?.let { repo.clearCall(it) }
        currentCallId = null
        currentPeerId = null
        currentKind = null
        currentConversationId = null
        currentDirection = null
        currentOffer = null
        callRowExists = false
        synchronized(pendingCandidates) { pendingCandidates.clear() }
    }

    // ---------- ringtone + audio mode + foreground service ----------

    /**
     * M9 (v3.2.8): start the call foreground service so the call survives
     * when the app is backgrounded. Best-effort — a failure to start it
     * must never break the call itself.
     */
    private fun startCallService(peer: Profile, kind: String) {
        val context = appContext ?: return
        try {
            val intent = Intent(context, CallForegroundService::class.java).apply {
                action = CallForegroundService.ACTION_START
                putExtra(CallForegroundService.EXTRA_PEER_NAME, peer.fullName.ifBlank { peer.username })
                putExtra(CallForegroundService.EXTRA_KIND, kind)
            }
            ContextCompat.startForegroundService(context, intent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
    }

    /** M9: stop the call foreground service (call ended). Best-effort. */
    private fun stopCallService() {
        val context = appContext ?: return
        try {
            val intent = Intent(context, CallForegroundService::class.java).apply {
                action = CallForegroundService.ACTION_STOP
            }
            context.startService(intent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
    }

    /**
     * Permissions a call cannot start without — audio: microphone;
     * video: microphone + camera. Shared by every call entry point
     * (ChatScreen, CallScreen, MainScreen) so they cannot drift.
     */
    fun requiredCallPermissions(kind: String): Array<String> {
        return if (kind == "video") {
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        } else {
            arrayOf(Manifest.permission.RECORD_AUDIO)
        }
    }

    /**
     * Bluetooth headset permission (Android 12+ only) — requested
     * ALONGSIDE the required permissions so a Bluetooth headset
     * works, but NEVER gates the call: denying it only loses the
     * headset, the call still starts on the earpiece/speaker.
     * Empty below Android 12 (the permission does not exist there —
     * requesting it would deny instantly and block nothing, but
     * asking for a permission the OS has never heard of is noise).
     */
    fun optionalCallPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            emptyArray()
        }
    }

    /** Optional permissions not yet granted — request alongside the
     *  required ones; a denial never blocks the call. */
    fun missingOptionalCallPermissions(context: Context): Array<String> {
        return optionalCallPermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
    }

    private fun startRingtone() {
        if (!ringtoneEnabled) return
        try {
            stopRingtone()
            val context = appContext ?: return
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val rt = RingtoneManager.getRingtone(context, uri)
            rt.play()
            ringtone = rt
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // ringtone is best-effort
        }
    }

    private fun stopRingtone() {
        try {
            ringtone?.stop()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        ringtone = null
    }

    private fun setAudioMode(kind: String) {
        try {
            val context = appContext ?: return
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = am
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = kind == "video"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
    }

    private fun resetAudioMode() {
        try {
            audioManager?.let {
                it.mode = AudioManager.MODE_NORMAL
                it.isSpeakerphoneOn = false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        audioManager = null
    }
}
