package com.amirjon.callcore

import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import kotlin.coroutines.resume

/**
 * "Test connection" in the call network screen: gathers ICE candidates with the current settings
 * (no microphone, no call) and reports which kinds were found:
 *   host  = local network address (same Wi-Fi calls)
 *   srflx = public address via STUN (most home Wi-Fi / some mobile networks)
 *   relay = TURN relay (needed behind CGNAT / symmetric NAT, e.g. many SIM data networks)
 */
object IceTester {

    data class Result(val host: Int, val srflx: Int, val relay: Int) {
        fun summary(turnConfigured: Boolean): String = buildString {
            append(if (host > 0) "✓ Local network\n" else "✗ Local network (no network?)\n")
            append(if (srflx > 0) "✓ STUN: public address found\n" else "✗ STUN: no public address (STUN blocked or offline)\n")
            append(
                when {
                    relay > 0 -> "✓ TURN relay works: calls will connect on mobile data / CGNAT"
                    turnConfigured -> "✗ TURN did not answer: check URL, username, password and port"
                    else -> "– No TURN server set: calls over mobile data may fail behind CGNAT"
                }
            )
        }
    }

    suspend fun run(ctx: Context, settings: CallSettings, seconds: Int = 8): Result {
        WebRtcCallManager.ensureInitialized(ctx)
        val factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        var host = 0; var srflx = 0; var relay = 0
        val config = PeerConnection.RTCConfiguration(settings.iceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceTransportsType = PeerConnection.IceTransportsType.ALL
        }
        val pc = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                synchronized(this@IceTester) {
                    when {
                        c.sdp.contains(" typ relay") -> relay++
                        c.sdp.contains(" typ srflx") -> srflx++
                        c.sdp.contains(" typ host") -> host++
                        else -> Unit
                    }
                }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(d: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        })
        try {
            pc ?: return Result(0, 0, 0)
            pc.createDataChannel("probe", DataChannel.Init())
            val offer = suspendCancellableCoroutine<SessionDescription?> { cont ->
                pc.createOffer(object : SdpObserver {
                    override fun onCreateSuccess(sd: SessionDescription) { if (cont.isActive) cont.resume(sd) }
                    override fun onSetSuccess() {}
                    override fun onCreateFailure(e: String?) { if (cont.isActive) cont.resume(null) }
                    override fun onSetFailure(e: String?) {}
                }, MediaConstraints())
            } ?: return Result(0, 0, 0)
            pc.setLocalDescription(object : SdpObserver {
                override fun onCreateSuccess(sd: SessionDescription?) {}
                override fun onSetSuccess() {}
                override fun onCreateFailure(e: String?) {}
                override fun onSetFailure(e: String?) {}
            }, offer)
            delay(seconds * 1000L)
            return synchronized(this) { Result(host, srflx, relay) }
        } finally {
            try { pc?.close(); pc?.dispose() } catch (_: Exception) {}
            try { factory.dispose() } catch (_: Exception) {}
        }
    }
}
