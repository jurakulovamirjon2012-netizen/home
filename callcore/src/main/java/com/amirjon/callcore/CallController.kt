package com.amirjon.callcore

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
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
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection

/**
 * The call state machine shared by both apps. Exactly one call at a time.
 *
 * Outgoing: dial -> offer -> Firebase ringing -> answer -> ICE -> connected -> commands -> hangup
 * Incoming: inbox pointer -> ring (full-screen UI + ringtone) -> accept/decline -> ICE -> connected
 *
 * All public functions run on the main thread. UI observes [state].
 */
object CallController {
    private const val TAG = "CallController"

    lateinit var host: CallHost
        private set
    private lateinit var app: Context

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(CallUiState())
    val state: StateFlow<CallUiState> = _state.asStateFlow()

    private var signaling: SignalingClient? = null
    private var inboxReg: SignalingClient.Registration? = null
    private var callReg: SignalingClient.Registration? = null
    private var iceReg: SignalingClient.Registration? = null
    private var rtc: WebRtcCallManager? = null
    private var audio: CallAudio? = null
    private var ringer: Ringer? = null
    private val ringback = Ringback()
    private var timeoutJob: Job? = null
    private var callJob: Job? = null
    private var incomingOffer: String? = null
    private var answerApplied = false
    private val queued = ArrayList<CallCommand>()
    private var myIdCache: String? = null

    val isInitialized: Boolean get() = ::host.isInitialized

    /** Call once from Application.onCreate. */
    fun init(context: Context, callHost: CallHost) {
        app = context.applicationContext
        host = callHost
    }

    val busy: Boolean get() = _state.value.phase !in setOf(CallPhase.IDLE, CallPhase.ENDED)

    // ------------------------------------------------------------------ signaling connection

    /** Starts listening for incoming calls on this phone's number (idempotent). */
    fun connect(myId: String) {
        if (signaling != null && myIdCache == myId) return
        disconnect()
        val s = try { SignalingClient(app, myId) } catch (e: Exception) { Log.w(TAG, "no signaling: ${e.message}"); return }
        signaling = s
        myIdCache = myId
        s.goOnline()
        inboxReg = s.listenInbox { inc -> main.post { onIncoming(inc) } }
    }

    fun disconnect() {
        inboxReg?.remove(); inboxReg = null
        signaling?.goOffline()
        signaling?.release()
        signaling = null
    }

    fun signalingClient(): SignalingClient? = signaling

    // ------------------------------------------------------------------ outgoing

    /**
     * Calls [toId]. [initial] commands are sent as soon as the data channel opens
     * (e.g. "say the plants are watered", or a gas alert).
     * Returns false when another call is active.
     */
    fun startOutgoing(toId: String, name: String, initial: List<CallCommand> = emptyList()): Boolean {
        if (busy) return false
        val myId = myIdCache ?: UniqueIdManager(app, host.role).currentId
        reset()
        queued += initial
        _state.value = CallUiState(
            phase = CallPhase.OUTGOING_DIALING, peerId = toId, peerName = name.ifBlank { IdFormat.pretty(toId) },
            outgoing = true, speaker = host.role == AppRole.RECEIVER
        )
        if (myId == null) { end(EndReason.OFFLINE); return true }
        if (toId == myId) { end(EndReason.UNKNOWN_NUMBER); return true }
        if (signaling == null) connect(myId)
        val sig = signaling ?: run { end(EndReason.OFFLINE); return true }

        CallService.start(app)
        callJob = scope.launch {
            try {
                when (sig.numberExists(toId)) {
                    false -> { end(EndReason.UNKNOWN_NUMBER); return@launch }
                    null -> { end(EndReason.OFFLINE); return@launch }
                    true -> {}
                }
                val callId = sig.newCallId()
                _state.update { it.copy(callId = callId) }
                val r = newRtc(callId, asCaller = true)
                r.createPeer(isCaller = true)
                val offer = r.createOffer()
                iceReg = sig.observeRemoteIce(callId, remoteIsCaller = false) { c -> r.addRemoteCandidate(c) }
                when (sig.placeCall(callId, toId, host.displayName(myId) ?: myId, offer)) {
                    SignalingClient.PlaceResult.BUSY -> { end(EndReason.BUSY, notifyRemote = false); return@launch }
                    SignalingClient.PlaceResult.ERROR -> { end(EndReason.OFFLINE, notifyRemote = false); return@launch }
                    SignalingClient.PlaceResult.OK -> {}
                }
                _state.update { it.copy(phase = CallPhase.OUTGOING_RINGING) }
                ringback.start()
                callReg = sig.observeCall(callId) { snap -> main.post { onCallSnapshot(snap) } }
                timeoutJob = scope.launch {
                    delay(CallSettings(app).ringTimeoutSec * 1000L)
                    if (_state.value.phase == CallPhase.OUTGOING_RINGING) {
                        sig.setState(callId, SignalingClient.STATE_MISSED)
                        end(EndReason.NO_ANSWER, notifyRemote = false)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "outgoing failed", e)
                end(EndReason.FAILED_NETWORK)
            }
        }
        return true
    }

    // ------------------------------------------------------------------ incoming

    private fun onIncoming(inc: SignalingClient.IncomingCall) {
        val sig = signaling ?: return
        if (busy) { sig.setState(inc.callId, SignalingClient.STATE_BUSY); return }
        if (!host.isAllowedCaller(inc.from)) {
            Log.i(TAG, "rejected call from ${inc.from} (not allowed)")
            sig.setState(inc.callId, SignalingClient.STATE_DECLINED)
            sig.clearInbox(inc.callId)
            return
        }
        reset()
        incomingOffer = inc.offerSdp
        val name = host.displayName(inc.from) ?: inc.fromName.takeIf { it.isNotBlank() && it != inc.from } ?: IdFormat.pretty(inc.from)
        _state.value = CallUiState(
            phase = CallPhase.INCOMING_RINGING, callId = inc.callId, peerId = inc.from, peerName = name,
            outgoing = false, speaker = host.role == AppRole.RECEIVER
        )
        callReg = sig.observeCall(inc.callId) { snap -> main.post { onCallSnapshot(snap) } }
        val auto = host.autoAnswer(inc.from)
        if (!auto) {
            ringer = Ringer(app).also { it.start() }
        }
        IncomingCallNotifier.show(app, inc.callId, name, inc.from, autoAnswer = auto)
        timeoutJob = scope.launch {
            delay((CallSettings(app).ringTimeoutSec + 5) * 1000L)
            if (_state.value.phase == CallPhase.INCOMING_RINGING) end(EndReason.MISSED, notifyRemote = false)
        }
    }

    /** Answers the ringing call. Call from a visible activity (Android requires that for the microphone). */
    fun accept() {
        val st = _state.value
        if (st.phase != CallPhase.INCOMING_RINGING) return
        val sig = signaling ?: return
        val callId = st.callId ?: return
        val offer = incomingOffer ?: return
        ringer?.stop(); ringer = null
        timeoutJob?.cancel()
        IncomingCallNotifier.cancel(app)
        _state.update { it.copy(phase = CallPhase.CONNECTING) }
        CallService.start(app)
        callJob = scope.launch {
            try {
                val r = newRtc(callId, asCaller = false)
                r.createPeer(isCaller = false)
                iceReg = sig.observeRemoteIce(callId, remoteIsCaller = true) { c -> r.addRemoteCandidate(c) }
                val answer = r.acceptOffer(offer)
                if (!sig.answer(callId, answer)) { end(EndReason.OFFLINE); return@launch }
                armConnectTimeout()
            } catch (e: Exception) {
                Log.e(TAG, "accept failed", e)
                end(EndReason.FAILED_NETWORK)
            }
        }
    }

    fun decline() {
        val st = _state.value
        if (st.phase != CallPhase.INCOMING_RINGING) return
        st.callId?.let { signaling?.setState(it, SignalingClient.STATE_DECLINED) }
        end(EndReason.DECLINED, notifyRemote = false)
    }

    // ------------------------------------------------------------------ both directions

    private fun onCallSnapshot(snap: SignalingClient.CallSnapshot) {
        val st = _state.value
        if (st.phase == CallPhase.IDLE || st.phase == CallPhase.ENDED) return
        when (snap.state) {
            SignalingClient.STATE_ACCEPTED -> {
                if (st.outgoing && !answerApplied && snap.answerSdp != null) {
                    answerApplied = true
                    ringback.stop()
                    timeoutJob?.cancel()
                    _state.update { it.copy(phase = CallPhase.CONNECTING) }
                    scope.launch {
                        try { rtc?.applyAnswer(snap.answerSdp); armConnectTimeout() }
                        catch (e: Exception) { Log.e(TAG, "answer failed", e); end(EndReason.FAILED_NETWORK) }
                    }
                }
            }
            SignalingClient.STATE_DECLINED -> end(EndReason.DECLINED, notifyRemote = false)
            SignalingClient.STATE_BUSY -> end(EndReason.BUSY, notifyRemote = false)
            SignalingClient.STATE_MISSED -> end(if (st.outgoing) EndReason.NO_ANSWER else EndReason.MISSED, notifyRemote = false)
            SignalingClient.STATE_ENDED -> end(
                if (st.phase == CallPhase.INCOMING_RINGING) EndReason.MISSED else EndReason.HANGUP_REMOTE,
                notifyRemote = false
            )
        }
    }

    private fun armConnectTimeout() {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (_state.value.phase == CallPhase.CONNECTING) end(EndReason.FAILED_NETWORK)
        }
    }

    private fun newRtc(callId: String, asCaller: Boolean): WebRtcCallManager {
        val r = WebRtcCallManager(app, CallSettings(app), object : WebRtcCallManager.Listener {
            override fun onLocalCandidate(c: IceCandidate) { signaling?.sendIce(callId, asCaller, c) }
            override fun onConnectionState(state: PeerConnection.PeerConnectionState) { main.post { onPeerState(state) } }
            override fun onDataChannelOpen() { main.post { flushQueue() } }
            override fun onDataMessage(text: String) { main.post { onData(text) } }
            override fun onRoute(route: String) { main.post { _state.update { it.copy(route = route) } } }
        })
        rtc = r
        return r
    }

    private var reconnectJob: Job? = null

    private fun onPeerState(s: PeerConnection.PeerConnectionState) {
        val st = _state.value
        if (st.phase == CallPhase.ENDED || st.phase == CallPhase.IDLE) return
        when (s) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                reconnectJob?.cancel()
                timeoutJob?.cancel()
                ringback.stop()
                if (audio == null) audio = CallAudio(app).also { it.start(st.speaker) }
                _state.update { it.copy(phase = CallPhase.CONNECTED, connectedAt = if (it.connectedAt == 0L) System.currentTimeMillis() else it.connectedAt) }
                CallService.update(app)
            }
            PeerConnection.PeerConnectionState.DISCONNECTED -> {
                if (st.phase == CallPhase.CONNECTED) {
                    _state.update { it.copy(phase = CallPhase.RECONNECTING) }
                    reconnectJob?.cancel()
                    reconnectJob = scope.launch {
                        delay(RECONNECT_GRACE_MS)
                        if (_state.value.phase == CallPhase.RECONNECTING) end(EndReason.FAILED_NETWORK)
                    }
                }
            }
            PeerConnection.PeerConnectionState.FAILED -> end(EndReason.FAILED_NETWORK)
            else -> {}
        }
    }

    // ------------------------------------------------------------------ data channel

    /** Sends a typed or spoken command to the other phone. */
    fun sendCommand(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val cmd = if (t.startsWith("say ", ignoreCase = true)) CallCommand.say(t.substring(4).trim()) else CallCommand.cmd(t)
        return send(cmd)
    }

    fun send(cmd: CallCommand): Boolean {
        val r = rtc
        if (r == null || !r.dataChannelOpen) { queued += cmd; log(false, "⏳ " + describe(cmd)); return true }
        val ok = r.send(cmd.toJson())
        log(false, if (ok) describe(cmd) else "✗ could not send: ${cmd.text}")
        return ok
    }

    private fun flushQueue() {
        val r = rtc ?: return
        val items = ArrayList(queued); queued.clear()
        items.forEach { c -> if (r.send(c.toJson())) log(false, describe(c)) }
    }

    private fun describe(c: CallCommand) = when (c.type) {
        CallCommand.SAY -> "Say: " + c.text
        CallCommand.ALERT -> "Alert: " + c.text
        else -> c.text
    }

    private fun onData(raw: String) {
        val c = CallCommand.parse(raw) ?: return
        if (c.type == CallCommand.ACK) {
            log(true, (if (c.ok == true) "✓ " else "✗ ") + c.text)
            return
        }
        log(true, describe(c))
        val from = _state.value.peerId
        scope.launch {
            val (ok, msg) = try { host.executeCommand(from, c) } catch (e: Exception) { false to "Command failed on this phone" }
            rtc?.send(CallCommand.ack(c.id, ok, msg).toJson())
        }
    }

    private fun log(incoming: Boolean, text: String) {
        _state.update { it.copy(log = (it.log + CommandLogEntry(incoming, text)).takeLast(60)) }
    }

    // ------------------------------------------------------------------ controls

    fun toggleMute() {
        val m = !_state.value.muted
        rtc?.setMuted(m)
        _state.update { it.copy(muted = m) }
    }

    fun toggleSpeaker() {
        val s = !_state.value.speaker
        audio?.setSpeaker(s)
        _state.update { it.copy(speaker = s) }
    }

    fun hangup() {
        val st = _state.value
        if (st.phase == CallPhase.INCOMING_RINGING) { decline(); return }
        end(EndReason.HANGUP_LOCAL)
    }

    // ------------------------------------------------------------------ teardown

    private fun end(reason: EndReason, notifyRemote: Boolean = true) {
        val st = _state.value
        if (st.phase == CallPhase.ENDED || st.phase == CallPhase.IDLE) return
        val sig = signaling
        st.callId?.let { id ->
            if (notifyRemote) sig?.setState(id, SignalingClient.STATE_ENDED)
            if (st.outgoing) { sig?.clearInboxOf(st.peerId, id); sig?.deleteCallLater(id) }
            else sig?.clearInbox(id)
        }
        cleanup()
        _state.update { it.copy(phase = CallPhase.ENDED, endReason = reason) }
        main.postDelayed({ if (_state.value.phase == CallPhase.ENDED) _state.update { CallUiState() } }, 2_500)
    }

    private fun cleanup() {
        timeoutJob?.cancel(); timeoutJob = null
        reconnectJob?.cancel(); reconnectJob = null
        callJob?.cancel(); callJob = null
        callReg?.remove(); callReg = null
        iceReg?.remove(); iceReg = null
        ringer?.stop(); ringer = null
        ringback.stop()
        try { rtc?.close() } catch (_: Exception) {}
        rtc = null
        audio?.stop(); audio = null
        IncomingCallNotifier.cancel(app)
        CallService.stop(app)
    }

    private fun reset() {
        cleanup()
        incomingOffer = null
        answerApplied = false
        queued.clear()
    }

    private const val CONNECT_TIMEOUT_MS = 30_000L
    private const val RECONNECT_GRACE_MS = 15_000L
}
