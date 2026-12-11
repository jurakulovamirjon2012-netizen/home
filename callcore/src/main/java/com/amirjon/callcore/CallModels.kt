package com.amirjon.callcore

import org.json.JSONObject
import java.util.UUID

/** Which app this library runs inside. Only used for labels and defaults. */
enum class AppRole { MAIN, RECEIVER }

/** Lifecycle of one 1-to-1 call, as shown on the call screen. */
enum class CallPhase {
    IDLE,
    OUTGOING_DIALING,   // writing the offer / waiting for the other phone to start ringing
    OUTGOING_RINGING,   // the other phone is ringing
    INCOMING_RINGING,   // this phone is ringing
    CONNECTING,         // answered, ICE / DTLS in progress
    CONNECTED,
    RECONNECTING,       // ICE disconnected, trying to recover (Wi-Fi <-> mobile data switch)
    ENDED
}

/** Why a call ended. Shown as a short sentence on the call screen. */
enum class EndReason(val label: String) {
    HANGUP_LOCAL("Call ended"),
    HANGUP_REMOTE("Call ended by the other side"),
    DECLINED("Call declined"),
    BUSY("Busy on another call"),
    NO_ANSWER("No answer"),
    MISSED("Missed call"),
    FAILED_NETWORK("Could not connect. Check the internet or TURN settings"),
    NOT_ALLOWED("This number is not allowed to call"),
    OFFLINE("Firebase is not configured or not reachable"),
    UNKNOWN_NUMBER("Number not found")
}

/** Everything the UI needs to draw the call screen. */
data class CallUiState(
    val phase: CallPhase = CallPhase.IDLE,
    val callId: String? = null,
    val peerId: String = "",
    val peerName: String = "",
    val outgoing: Boolean = false,
    val connectedAt: Long = 0L,
    val muted: Boolean = false,
    val speaker: Boolean = true,
    val route: String = "",            // "Direct (Wi-Fi/LAN)", "Via STUN", "Via TURN relay"
    val endReason: EndReason? = null,
    val log: List<CommandLogEntry> = emptyList()
)

data class CommandLogEntry(val incoming: Boolean, val text: String, val at: Long = System.currentTimeMillis())

/**
 * Messages carried by the RTCDataChannel "commands". JSON keeps both apps decoupled:
 *  {"t":"cmd","id":"…","text":"turn on the light"}  run a command, the peer answers with an ack
 *  {"t":"say","id":"…","text":"…"}                  speak text aloud with the phone's TTS
 *  {"t":"alert","id":"…","kind":"gas","text":"…"}   urgent alert (speaks at full volume)
 *  {"t":"ack","id":"…","ok":true,"msg":"Light on"}  result of a cmd/say/alert
 */
data class CallCommand(val type: String, val id: String, val text: String, val kind: String? = null, val ok: Boolean? = null) {
    fun toJson(): String {
        val o = JSONObject().put("t", type).put("id", id).put("text", text)
        kind?.let { o.put("kind", it) }
        ok?.let { o.put("ok", it) }
        return o.toString()
    }

    companion object {
        const val CMD = "cmd"
        const val SAY = "say"
        const val ALERT = "alert"
        const val ACK = "ack"

        private fun newId() = UUID.randomUUID().toString().take(8)

        fun cmd(text: String) = CallCommand(CMD, newId(), text)
        fun say(text: String) = CallCommand(SAY, newId(), text)
        fun alert(kind: String, text: String) = CallCommand(ALERT, newId(), text, kind)
        fun ack(id: String, ok: Boolean, msg: String) = CallCommand(ACK, id, msg, ok = ok)

        /** Null for anything that is not a well-formed message (never throws). */
        fun parse(raw: String): CallCommand? = try {
            val o = JSONObject(raw)
            val t = o.optString("t")
            if (t !in setOf(CMD, SAY, ALERT, ACK)) null
            else CallCommand(
                t, o.optString("id").ifBlank { newId() }, o.optString("text").take(2000),
                o.optString("kind").ifBlank { null }, if (o.has("ok")) o.optBoolean("ok") else null
            )
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * What each app plugs into the shared call engine.
 * The Main App allows its saved contacts; the Receiver allows only its one paired Main App ID.
 */
interface CallHost {
    val role: AppRole

    /** May [fromId] ring this phone? Anything else is rejected without ringing. */
    fun isAllowedCaller(fromId: String): Boolean

    /** A friendly name for [id] (contact name, "Main App"), or null to show the number. */
    fun displayName(id: String): String?

    /** Answer automatically (unattended home phone). Checked per call. */
    fun autoAnswer(fromId: String): Boolean = false

    /** Runs a command received over the data channel. Returns (ok, message) for the ack. Called on the main thread. */
    suspend fun executeCommand(fromId: String, command: CallCommand): Pair<Boolean, String>

    /** The activity opened when the user taps the persistent notification. */
    val homeActivity: Class<*>
}
