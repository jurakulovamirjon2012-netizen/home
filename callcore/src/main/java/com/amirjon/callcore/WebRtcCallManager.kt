package com.amirjon.callcore

import android.content.Context
import android.media.AudioAttributes
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One WebRTC peer connection: microphone audio both ways plus a reliable, ordered RTCDataChannel
 * named "commands" for text commands. One instance per call; [close] releases the microphone.
 *
 * Callbacks arrive on WebRTC's signaling thread; [CallController] moves them to the main thread.
 */
class WebRtcCallManager(
    ctx: Context,
    private val settings: CallSettings,
    private val listener: Listener
) {
    interface Listener {
        fun onLocalCandidate(c: IceCandidate)
        fun onConnectionState(state: PeerConnection.PeerConnectionState)
        fun onDataChannelOpen()
        fun onDataMessage(text: String)
        fun onRoute(route: String)
    }

    private val app = ctx.applicationContext
    private var adm: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var dataChannel: DataChannel? = null
    private val pendingRemote = ArrayList<IceCandidate>()
    private var remoteSet = false
    @Volatile private var closed = false

    // ------------------------------------------------------------------ setup

    /** Builds the factory, the peer connection and the local audio track. The caller also opens the data channel. */
    fun createPeer(isCaller: Boolean) {
        ensureInitialized(app)
        adm = JavaAudioDeviceModule.builder(app)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(msg: String?) { Log.e(TAG, "record init: $msg") }
                override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode?, msg: String?) { Log.e(TAG, "record start: $msg") }
                override fun onWebRtcAudioRecordError(msg: String?) { Log.e(TAG, "record: $msg") }
            })
            .createAudioDeviceModule()

        val f = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()
        factory = f

        val config = PeerConnection.RTCConfiguration(settings.iceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            // Keep gathering so a Wi-Fi <-> mobile data switch can find a new path.
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            iceTransportsType = if (settings.forceRelay && settings.hasTurn) PeerConnection.IceTransportsType.RELAY
            else PeerConnection.IceTransportsType.ALL
            keyType = PeerConnection.KeyType.ECDSA
        }

        pc = f.createPeerConnection(config, observer) ?: throw IllegalStateException("Could not create the peer connection")

        val audioConstraints = MediaConstraints().apply {
            mandatory += MediaConstraints.KeyValuePair("googEchoCancellation", "true")
            mandatory += MediaConstraints.KeyValuePair("googNoiseSuppression", "true")
            mandatory += MediaConstraints.KeyValuePair("googAutoGainControl", "true")
            mandatory += MediaConstraints.KeyValuePair("googHighpassFilter", "true")
        }
        audioSource = f.createAudioSource(audioConstraints)
        audioTrack = f.createAudioTrack("audio0", audioSource).also { it.setEnabled(true) }
        pc?.addTrack(audioTrack, listOf("stream0"))

        if (isCaller) {
            val init = DataChannel.Init().apply { ordered = true; negotiated = false }
            dataChannel = pc?.createDataChannel(DATA_CHANNEL, init)?.also { attach(it) }
        }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            newState ?: return
            if (newState == PeerConnection.PeerConnectionState.CONNECTED) detectRoute()
            listener.onConnectionState(newState)
        }
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidate(c: IceCandidate?) { if (c != null && !closed) listener.onLocalCandidate(c) }
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onDataChannel(dc: DataChannel?) {
            // Callee side: the caller opened the channel.
            if (dc != null && dc.label() == DATA_CHANNEL) { dataChannel = dc; attach(dc) }
        }
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {
            // Remote audio plays automatically through the audio device module.
        }
    }

    private fun attach(dc: DataChannel) {
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() { if (dc.state() == DataChannel.State.OPEN) listener.onDataChannelOpen() }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                listener.onDataMessage(String(bytes, StandardCharsets.UTF_8))
            }
        })
    }

    // ------------------------------------------------------------------ SDP

    private val audioOnly = MediaConstraints().apply {
        mandatory += MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true")
        mandatory += MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false")
    }

    /** Caller: creates and applies the local offer. */
    suspend fun createOffer(): String {
        val p = pc ?: throw IllegalStateException("no peer")
        val offer = sdpCreate { obs -> p.createOffer(obs, audioOnly) }
        sdpSet { obs -> p.setLocalDescription(obs, offer) }
        return offer.description
    }

    /** Callee: applies the remote offer and returns the local answer. */
    suspend fun acceptOffer(offerSdp: String): String {
        val p = pc ?: throw IllegalStateException("no peer")
        sdpSet { obs -> p.setRemoteDescription(obs, SessionDescription(SessionDescription.Type.OFFER, offerSdp)) }
        markRemoteSet()
        val answer = sdpCreate { obs -> p.createAnswer(obs, audioOnly) }
        sdpSet { obs -> p.setLocalDescription(obs, answer) }
        return answer.description
    }

    /** Caller: applies the callee's answer. */
    suspend fun applyAnswer(answerSdp: String) {
        val p = pc ?: return
        if (remoteSet) return
        sdpSet { obs -> p.setRemoteDescription(obs, SessionDescription(SessionDescription.Type.ANSWER, answerSdp)) }
        markRemoteSet()
    }

    /** Candidates can arrive before the remote description; they wait here until it is set. */
    @Synchronized
    fun addRemoteCandidate(c: IceCandidate) {
        if (closed) return
        if (!remoteSet) { pendingRemote += c; return }
        pc?.addIceCandidate(c)
    }

    @Synchronized
    private fun markRemoteSet() {
        remoteSet = true
        pendingRemote.forEach { pc?.addIceCandidate(it) }
        pendingRemote.clear()
    }

    private suspend fun sdpCreate(block: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { cont ->
        block(object : SdpObserver {
            override fun onCreateSuccess(sd: SessionDescription) { if (cont.isActive) cont.resume(sd) }
            override fun onSetSuccess() {}
            override fun onCreateFailure(e: String?) { if (cont.isActive) cont.resumeWithException(IllegalStateException("createSdp: $e")) }
            override fun onSetFailure(e: String?) {}
        })
    }

    private suspend fun sdpSet(block: (SdpObserver) -> Unit): Unit = suspendCancellableCoroutine { cont ->
        block(object : SdpObserver {
            override fun onCreateSuccess(sd: SessionDescription?) {}
            override fun onSetSuccess() { if (cont.isActive) cont.resume(Unit) }
            override fun onCreateFailure(e: String?) {}
            override fun onSetFailure(e: String?) { if (cont.isActive) cont.resumeWithException(IllegalStateException("setSdp: $e")) }
        })
    }

    // ------------------------------------------------------------------ in-call controls

    fun setMuted(muted: Boolean) { audioTrack?.setEnabled(!muted) }

    val dataChannelOpen: Boolean get() = dataChannel?.state() == DataChannel.State.OPEN

    /** Sends a text message over the data channel. False when the channel is not open yet. */
    fun send(text: String): Boolean {
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val buf = ByteBuffer.wrap(text.toByteArray(StandardCharsets.UTF_8))
        return dc.send(DataChannel.Buffer(buf, false))
    }

    /** Reports whether audio goes directly, through STUN-discovered addresses, or through the TURN relay. */
    private fun detectRoute() {
        pc?.getStats { report ->
            try {
                val stats = report.statsMap.values
                val pair = stats.firstOrNull { it.type == "candidate-pair" && it.members["state"] == "succeeded" && it.members["nominated"] == true }
                    ?: stats.firstOrNull { it.type == "candidate-pair" && it.members["state"] == "succeeded" }
                val localId = pair?.members?.get("localCandidateId") as? String
                val local = stats.firstOrNull { it.id == localId }
                val type = local?.members?.get("candidateType") as? String
                val net = local?.members?.get("networkType") as? String
                val label = when (type) {
                    "relay" -> "TURN relay"
                    "srflx", "prflx" -> "Peer-to-peer (STUN)"
                    "host" -> "Direct (same network)"
                    else -> "Connected"
                } + (net?.let { " · " + it.replace("wlan", "Wi-Fi").replace("cellular", "Mobile data") } ?: "")
                listener.onRoute(label)
            } catch (e: Exception) {
                listener.onRoute("Connected")
            }
        }
    }

    // ------------------------------------------------------------------ teardown

    fun close() {
        if (closed) return
        closed = true
        try { dataChannel?.unregisterObserver(); dataChannel?.close() } catch (_: Exception) {}
        try { pc?.close() } catch (_: Exception) {}
        try { dataChannel?.dispose() } catch (_: Exception) {}
        try { pc?.dispose() } catch (_: Exception) {}
        try { audioSource?.dispose() } catch (_: Exception) {}
        try { factory?.dispose() } catch (_: Exception) {}
        try { adm?.release() } catch (_: Exception) {}
        dataChannel = null; pc = null; audioSource = null; audioTrack = null; factory = null; adm = null
    }

    companion object {
        private const val TAG = "WebRtcCallManager"
        const val DATA_CHANNEL = "commands"
        @Volatile private var initialized = false

        /** PeerConnectionFactory.initialize must run once per process, before anything else. */
        fun ensureInitialized(ctx: Context) {
            if (initialized) return
            synchronized(this) {
                if (initialized) return
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
                initialized = true
            }
        }
    }
}
