package com.amirjon.callcore

import android.content.Context
import org.webrtc.PeerConnection

/**
 * Call network settings, stored on the phone and editable in the "Call network" screen.
 *
 * STUN finds the public address (enough on most Wi-Fi and many home routers). Mobile data behind
 * carrier-grade NAT (CGNAT) and symmetric NATs usually need a TURN relay: enter your own server
 * (coturn) or a hosted one (Metered, Twilio, Xirsys, Cloudflare Calls). Both phones should use the
 * same TURN server.
 */
class CallSettings(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("callcore_settings", Context.MODE_PRIVATE)

    /** One URL per line or comma separated, e.g. stun:stun.l.google.com:19302 */
    var stunUrls: String
        get() = sp.getString("stun", null) ?: DEFAULT_STUN.joinToString("\n")
        set(v) = sp.edit().putString("stun", v.trim()).apply()

    /** e.g. turn:turn.example.com:3478?transport=udp, turn:turn.example.com:3478?transport=tcp, turns:turn.example.com:5349 */
    var turnUrls: String
        get() = sp.getString("turn", "") ?: ""
        set(v) = sp.edit().putString("turn", v.trim()).apply()

    var turnUsername: String
        get() = sp.getString("turnUser", "") ?: ""
        set(v) = sp.edit().putString("turnUser", v.trim()).apply()

    var turnPassword: String
        get() = sp.getString("turnPass", "") ?: ""
        set(v) = sp.edit().putString("turnPass", v).apply()

    /** Send everything through TURN (hides IPs, works on the strictest networks, uses relay bandwidth). */
    var forceRelay: Boolean
        get() = sp.getBoolean("forceRelay", false)
        set(v) = sp.edit().putBoolean("forceRelay", v).apply()

    /** Optional override when google-services.json has no Realtime Database URL. */
    var databaseUrl: String
        get() = sp.getString("dbUrl", "") ?: ""
        set(v) = sp.edit().putString("dbUrl", v.trim()).apply()

    /** Keep a small notification and listen for incoming calls while the app is closed. */
    var listenInBackground: Boolean
        get() = sp.getBoolean("listenBg", true)
        set(v) = sp.edit().putBoolean("listenBg", v).apply()

    /** Seconds the caller waits for an answer before giving up. */
    var ringTimeoutSec: Int
        get() = sp.getInt("ringTimeout", 45).coerceIn(15, 120)
        set(v) = sp.edit().putInt("ringTimeout", v.coerceIn(15, 120)).apply()

    val hasTurn: Boolean get() = IceConfig.splitUrls(turnUrls).isNotEmpty()

    fun iceServers(): List<PeerConnection.IceServer> {
        val out = ArrayList<PeerConnection.IceServer>()
        val stun = IceConfig.splitUrls(stunUrls)
        if (stun.isNotEmpty()) out += PeerConnection.IceServer.builder(stun).createIceServer()
        val turn = IceConfig.splitUrls(turnUrls)
        if (turn.isNotEmpty()) {
            out += PeerConnection.IceServer.builder(turn)
                .setUsername(turnUsername)
                .setPassword(turnPassword)
                .createIceServer()
        }
        return out
    }

    companion object {
        val DEFAULT_STUN = listOf(
            "stun:stun.l.google.com:19302",
            "stun:stun1.l.google.com:19302",
            "stun:stun2.l.google.com:19302",
            "stun:stun.cloudflare.com:3478"
        )
    }
}

/** Pure helpers (unit-tested). */
object IceConfig {
    private val valid = Regex("^(stun|stuns|turn|turns):[^\\s]+$", RegexOption.IGNORE_CASE)

    /** Splits on commas, spaces and new lines and keeps only well-formed stun:/turn: URLs. */
    fun splitUrls(raw: String): List<String> =
        raw.split(Regex("[,\\s]+")).map { it.trim() }.filter { it.isNotEmpty() && valid.matches(it) }.distinct()

    /** Problems a user can fix, or an empty list. */
    fun validate(stun: String, turn: String, user: String, pass: String, forceRelay: Boolean): List<String> {
        val problems = ArrayList<String>()
        val badStun = stun.split(Regex("[,\\s]+")).filter { it.isNotBlank() && !valid.matches(it.trim()) }
        val badTurn = turn.split(Regex("[,\\s]+")).filter { it.isNotBlank() && !valid.matches(it.trim()) }
        if (badStun.isNotEmpty()) problems += "Not a STUN URL: ${badStun.first()}"
        if (badTurn.isNotEmpty()) problems += "Not a TURN URL: ${badTurn.first()}"
        val turnList = splitUrls(turn)
        if (turnList.isNotEmpty() && (user.isBlank() || pass.isBlank())) problems += "TURN needs a username and a password."
        if (turnList.any { it.startsWith("stun", true) }) problems += "A stun: URL was put in the TURN box."
        if (forceRelay && turnList.isEmpty()) problems += "\"Relay only\" needs a TURN server, otherwise calls cannot connect."
        return problems
    }
}
