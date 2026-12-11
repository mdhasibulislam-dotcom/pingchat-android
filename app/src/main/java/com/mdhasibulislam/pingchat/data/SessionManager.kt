package com.mdhasibulislam.pingchat.data

import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.realtime.RealtimeChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The signed-in user, as the screens see it (uid + email). */
data class SessionUser(val uid: String, val email: String?)

/**
 * App-wide session state: the signed-in user, my profile, who is online,
 * and the global messages feed. Started once from MainActivity.
 *
 * Supabase version: GoTrue sessionStatus drives the session, presence is
 * the Realtime `presence-global` channel (plus the pingchat_profiles.online column,
 * flipped on app foreground / background), and the feed tick comes from
 * postgres-changes on pingchat_messages.
 */
object SessionManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val authRepo = AuthRepository()
    private val chatRepo = ChatRepository()
    private val privacyRepo = PrivacyRepository()

    private val _user = MutableStateFlow<SessionUser?>(null)
    val user: StateFlow<SessionUser?> = _user.asStateFlow()

    /**
     * Tri-state login flag for navigation: null while the saved session is
     * still loading, true when signed in, false when signed out.
     */
    private val _isLoggedIn = MutableStateFlow<Boolean?>(null)
    val isLoggedIn: StateFlow<Boolean?> = _isLoggedIn.asStateFlow()

    /**
     * v3.2.0 Two-factor: true while the signed-in session is only AAL1
     * and a TOTP code is still needed (see [AuthRepository.needsMfaChallenge]).
     * Set BEFORE [_isLoggedIn] flips to true, so MainActivity routes to
     * the "mfa_challenge" screen instead of "main" — an unverified user
     * never reaches the chats. Cleared by [onMfaVerified] (or on sign-out).
     */
    private val _mfaChallengePending = MutableStateFlow(false)
    val mfaChallengePending: StateFlow<Boolean> = _mfaChallengePending.asStateFlow()

    private val _profile = MutableStateFlow<Profile?>(null)
    val profile: StateFlow<Profile?> = _profile.asStateFlow()

    private val _onlineIds = MutableStateFlow<Set<String>>(emptySet())
    val onlineIds: StateFlow<Set<String>> = _onlineIds.asStateFlow()

    /**
     * v3.1.0 Privacy — per-peer presence visibility cache: peer id ->
     * whether *I* may see their online state / last seen, under THEIR
     * "Last Seen & Online" setting (PrivacyRepository.canSeeLastSeen).
     * Uncached peers default to VISIBLE (the v3.0.2 behaviour) until
     * [refreshPresenceVisibility] loads their setting — presence must
     * never disappear just because the check has not run yet.
     * Screens that show an online dot / last-seen line should call
     * refreshPresenceVisibility(peerId) when they open, and read
     * [isPresenceVisibleCached] (or the suspend [isPresenceVisible]).
     * "Nobody" hides the Online line too — callers show "Offline" then.
     */
    private val _presenceVisibility = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val presenceVisibility: StateFlow<Map<String, Boolean>> = _presenceVisibility.asStateFlow()

    /** Cached answer for [peerId], or true when not loaded yet. */
    fun isPresenceVisibleCached(peerId: String): Boolean =
        _presenceVisibility.value[peerId] ?: true

    /** Load (and cache) whether I may see [peerId]'s presence. */
    suspend fun isPresenceVisible(peerId: String): Boolean {
        val visible = try {
            privacyRepo.canSeeLastSeen(peerId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            true
        }
        _presenceVisibility.update { it + (peerId to visible) }
        return visible
    }

    /** Refresh one peer's cached presence visibility (best-effort). */
    fun refreshPresenceVisibility(peerId: String) {
        scope.launch {
            try {
                isPresenceVisible(peerId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
        }
    }

    /**
     * v3.2.4 (bug 4): refresh presence visibility for a whole list of
     * peers at once (the Chats list calls this when it loads). Only
     * peers NOT yet cached are fetched — one check is a visibility RPC
     * + a friendship check + two block reads per peer, so re-fetching
     * the whole list on every refresh would be wasteful; the cache
     * lives for the session and is cleared on sign-out. A peer whose
     * setting changes mid-session picks it up on the next sign-in.
     */
    fun refreshPresenceVisibilityFor(peerIds: Collection<String>) {
        val uncached = peerIds.filter { it !in _presenceVisibility.value }.distinct()
        if (uncached.isEmpty()) return
        scope.launch {
            for (peerId in uncached) {
                try {
                    isPresenceVisible(peerId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                }
            }
        }
    }

    /** Emitted whenever any of my conversations changes (new message, etc.). */
    private val _feedTick = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val feedTick: SharedFlow<Unit> = _feedTick.asSharedFlow()

    /**
     * Emitted after MY OWN mark-read lands (v3.0.2): a participants
     * last_read_at UPDATE fires no messages-feed tick, so without this
     * the chats list kept the stale unread count until the next message
     * event or tab re-entry. The chats list re-reads on this.
     */
    private val _readTick = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val readTick: SharedFlow<Unit> = _readTick.asSharedFlow()

    /** Poke the chats list after a successful mark-read. */
    fun notifyRead() {
        _readTick.tryEmit(Unit)
    }

    private var presenceChannel: RealtimeChannel? = null
    private var feedChannel: RealtimeChannel? = null
    private var presenceJob: Job? = null
    private var feedJob: Job? = null
    private var presenceObserver: DefaultLifecycleObserver? = null
    private var myPresenceState: PresenceState? = null
    private var started = false

    // Application context, for reading Prefs (notifications toggle) without
    // holding an Activity. Set by MainActivity via start(context).
    private var appContext: Context? = null

    fun start(context: Context? = null) {
        if (context != null) appContext = context.applicationContext
        if (started) return
        started = true
        scope.launch {
            try {
                Supabase.client.auth.sessionStatus.collect { status ->
                    when (status) {
                        is SessionStatus.Authenticated -> {
                            // v3.2.0 Two-factor: check the MFA challenge
                            // BEFORE flipping isLoggedIn, so MainActivity
                            // routes an AAL1 session to the code prompt
                            // instead of the chats. needsMfaChallenge is
                            // a synchronous read of the session's AAL.
                            val needsMfa = try {
                                authRepo.needsMfaChallenge()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                false
                            }
                            _mfaChallengePending.value = needsMfa
                            _isLoggedIn.value = true
                            // Private Realtime channels are authorized
                            // with this JWT (realtime.messages policies);
                            // hand it over on every sign-in / refresh.
                            Supabase.refreshRealtimeAuth()
                            if (!needsMfa) {
                                status.session.user?.let { onSignedIn(it) }
                            }
                            // MFA pending: onSignedIn is deliberately NOT
                            // run yet — no profile load, presence, feed or
                            // calls until the code is verified (see
                            // onMfaVerified). The session itself stays
                            // valid, so verifying just continues it.
                        }
                        is SessionStatus.NotAuthenticated,
                        is SessionStatus.RefreshFailure -> {
                            _isLoggedIn.value = false
                            onSignedOut()
                        }
                        // Initializing / refreshing — keep the previous value.
                        else -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The client could not start (e.g. no network engine) — stay on
                // the login screen instead of crashing the app at launch.
                _isLoggedIn.value = false
            }
        }
    }

    private suspend fun onSignedIn(user: UserInfo) {
        if (_user.value?.uid == user.id && _profile.value != null) return
        _user.value = SessionUser(user.id, user.email)
        val profile = try {
            authRepo.ensureProfile(user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        _profile.value = profile
        // v3.1.0 Privacy — record this device, and honour a remote
        // logout: if another device of mine revoked this one, sign out
        // here instead of un-revoking it (registerCurrentDevice
        // returns false exactly then). The sign-out flips
        // isLoggedIn to false, which routes back to the login screen.
        val deviceOk = try {
            privacyRepo.registerCurrentDevice(appContext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            true
        }
        if (!deviceOk) {
            // Do NOT clear _user/_profile here: onSignedOut() (driven
            // by the sign-out below) needs them set to run its cleanup
            // and flip isLoggedIn to false.
            try {
                authRepo.signOut()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
            return
        }
        setOnline(user.id, true)
        saveFcmToken(user.id)
        startPresenceObserver(user.id)
        startPresence(user, profile?.fullName ?: "")
        startFeed()
    }

    /**
     * v3.2.0 Two-factor: the user just verified their TOTP code at
     * sign-in (MfaChallengeScreen). Clear the gate and run the normal
     * sign-in setup (profile, presence, feed) that was held back while
     * the challenge was pending. If the session already promoted to
     * AAL2, the collector above may also fire — onSignedIn is
     * idempotent (it early-returns when the user is already loaded).
     */
    fun onMfaVerified() {
        _mfaChallengePending.value = false
        scope.launch {
            val user = try {
                authRepo.currentUser()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: return@launch
            onSignedIn(user)
        }
    }

    private suspend fun onSignedOut() {
        _mfaChallengePending.value = false
        val uid = _user.value?.uid
        if (uid != null) {
            setOnline(uid, false)
        }
        stopPresenceObserver()
        stopPresence()
        stopFeed()
        if (_user.value == null && _profile.value == null) return
        _isLoggedIn.value = false
        _user.value = null
        _profile.value = null
        _onlineIds.value = emptySet()
        // v3.2.4 (bug 4): drop the presence-visibility cache too — it
        // belongs to this account; a different sign-in must not inherit
        // another account's cached "may I see them" answers.
        _presenceVisibility.value = emptyMap()
    }

    /** pingchat_profiles.online = true/false (+ last_seen when going offline). */
    private suspend fun setOnline(uid: String, online: Boolean) {
        try {
            Supabase.client.from("pingchat_profiles").update({
                set("online", online)
                if (!online) set("last_seen", nowIso())
            }) {
                filter { eq("id", uid) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // presence is best-effort
        }
    }

    /** Save this device's FCM token on my profile (best-effort, never blocks auth). */
    private suspend fun saveFcmToken(uid: String) {
        // v3.0.2: notifications OFF in Settings — do not re-save the token
        // on sign-in / restart, or turning it off would be undone.
        val ctx = appContext
        if (ctx != null && !Prefs(ctx).notificationsEnabled) return
        try {
            // v3.2.10: Firebase may not have issued a token yet right after
            // install, and the old code silently gave up forever on a null
            // here — that is how 3.2.9 lost its token. Retry a few times.
            var token: String? = null
            for (attempt in 0 until 3) {
                token = Supabase.fcmToken()
                if (token != null) break
                if (attempt < 2) delay(5_000)
            }
            val finalToken = token ?: return
            Supabase.client.from("pingchat_profiles").update({
                set("fcm_token", finalToken)
            }) {
                filter { eq("id", uid) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // push token is best-effort
        }
    }

    /**
     * FCM delivered or rotated a token while signed in — save it now (v3.2.10).
     * Called from PingChatMessagingService.onNewToken, which used to be a
     * no-op: a rotated token never reached the profile, the stored one died,
     * send-push deleted it, and pushes stopped until the next sign-in.
     */
    fun onFcmTokenRefreshed(token: String) {
        val uid = _user.value?.uid ?: return
        scope.launch {
            try {
                val ctx = appContext
                if (ctx != null && !Prefs(ctx).notificationsEnabled) return@launch
                Supabase.client.from("pingchat_profiles").update({
                    set("fcm_token", token)
                }) {
                    filter { eq("id", uid) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // push token is best-effort
            }
        }
    }

    /** Flip the online column when the app goes to the foreground / background. */
    private fun startPresenceObserver(uid: String) {
        stopPresenceObserver()
        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                scope.launch {
                    // v3.1.0 Privacy — remote logout: if another device
                    // of mine revoked this one, sign out now (the check
                    // also runs on sign-in, this covers a revoke that
                    // arrived while the app was backgrounded).
                    val revoked = try {
                        privacyRepo.isCurrentDeviceRevoked(appContext)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                    if (revoked) {
                        try {
                            authRepo.signOut()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                        }
                        return@launch
                    }
                    setOnline(uid, true)
                    // The socket may have dropped while the app was
                    // backgrounded: re-announce my presence so peers see me
                    // online again. (The DB column above is not what the UI
                    // reads — Realtime presence is — so the re-track is the
                    // part that matters here.)
                    val channel = presenceChannel
                    val state = myPresenceState
                    if (channel != null && state != null) {
                        chatRepo.trackPresence(channel, state)
                    }
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                scope.launch { setOnline(uid, false) }
            }
        }
        presenceObserver = observer
        ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
    }

    private fun stopPresenceObserver() {
        val observer = presenceObserver ?: return
        presenceObserver = null
        try {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(observer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
    }

    /** Live set of online user ids (Realtime presence on `presence-global`). */
    private fun startPresence(user: UserInfo, name: String) {
        stopPresence()
        scope.launch {
            val channel = try {
                chatRepo.presenceChannel(user.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            presenceChannel = channel
            myPresenceState = PresenceState(user.id, name)
            // Attach the listener FIRST, then subscribe + track. The server
            // sends the full presence_state (everyone already online) as
            // soon as we subscribe, and presenceChangeFlow only emits
            // changes that arrive after the listener is attached. v3.0.0 /
            // v3.0.1 subscribed inside presenceChannel() — before this
            // collector existed — so the initial sync was dropped and nobody
            // ever appeared online. v1 (commit 390a43f) attached the
            // collector before subscribing; this restores that ordering.
            // On Dispatchers.Main.immediate this launch runs undispatched up
            // to its first suspension, i.e. the presence callback is
            // registered before subscribe() below is called.
            presenceJob = scope.launch {
                try {
                    chatRepo.presenceFlow(channel).collect { (joined, left) ->
                        _onlineIds.update { it + joined - left }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // presence is best-effort
                }
            }
            try {
                chatRepo.subscribePresence()
                chatRepo.trackPresence(channel, PresenceState(user.id, name))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // offline — presence stays empty
            }
        }
    }

    private fun stopPresence() {
        presenceJob?.cancel()
        presenceJob = null
        presenceChannel = null
        myPresenceState = null
        scope.launch {
            try {
                chatRepo.dropChannel(RealtimeTopics.PRESENCE)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
        }
    }

    /** Any change to pingchat_messages pokes the chats list + open chat. */
    private fun startFeed() {
        stopFeed()
        scope.launch {
            val channel = try {
                chatRepo.messagesFeedChannel()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            feedChannel = channel
            feedJob = scope.launch {
                launch {
                    try {
                        chatRepo.messagesInsertFlow(channel).collect { _feedTick.tryEmit(Unit) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                    }
                }
                launch {
                    try {
                        chatRepo.messagesUpdateFlow(channel).collect { _feedTick.tryEmit(Unit) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                    }
                }
                launch {
                    try {
                        chatRepo.messagesDeleteFlow(channel).collect { _feedTick.tryEmit(Unit) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                    }
                }
            }
        }
    }

    private fun stopFeed() {
        feedJob?.cancel()
        feedJob = null
        feedChannel = null
        scope.launch {
            try {
                chatRepo.dropChannel("messages-feed")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
        }
    }

    /** Update my cached profile (e.g. after editing it). */
    fun setProfile(profile: Profile?) {
        _profile.value = profile
    }
}
