package com.amirjon.smarthome

import android.content.Context
import com.amirjon.callcore.AppRole
import com.amirjon.callcore.CallCommand
import com.amirjon.callcore.CallHost
import com.amirjon.callcore.CallTts

/**
 * How the Main App takes part in calls:
 *  - only numbers saved in its phonebook may ring it (paired Receivers calling back);
 *  - commands a Receiver sends over the data channel run through the same instant-command parser
 *    Ultron uses for voice ("light on", "fan off", "temperature", "good night"), against SinricPro.
 */
class MainCallHost(private val app: SmartHomeApp) : CallHost {

    override val role = AppRole.MAIN
    override val homeActivity: Class<*> = ContactsActivity::class.java

    private val contacts by lazy { MainAppContactsRepository(app) }
    private val tts by lazy { CallTts(app) }

    override fun isAllowedCaller(fromId: String): Boolean = contacts.byNumber(fromId) != null

    override fun displayName(id: String): String? =
        contacts.byNumber(id)?.name ?: app.prefs.userName.takeIf { it.isNotBlank() && id == myNumber(app) }

    override suspend fun executeCommand(fromId: String, command: CallCommand): Pair<Boolean, String> =
        MainCommandExecutor(app, tts).run(command)

    companion object {
        fun myNumber(ctx: Context): String? =
            com.amirjon.callcore.UniqueIdManager(ctx, AppRole.MAIN).currentId
    }
}

/** Runs one command that arrived over a call. Short, safe, home-control commands only. */
class MainCommandExecutor(private val app: SmartHomeApp, private val tts: CallTts) {

    suspend fun run(c: CallCommand): Pair<Boolean, String> {
        when (c.type) {
            CallCommand.SAY -> { tts.speak(c.text); return true to "Said on the Main phone" }
            CallCommand.ALERT -> { tts.speak(c.text, loud = true); return true to "Alert played on the Main phone" }
        }
        val text = c.text.trim()
        if (text.startsWith("say ", true)) { tts.speak(text.substring(4)); return true to "Said on the Main phone" }
        val prefs = app.prefs
        val parsed = LocalCommands.parse(text, musicActive = false)
            ?: return false to "Unknown command. Try: light on, fan off, temperature, good night, say <text>"
        val sinric = SinricClient(prefs)
        val out = ArrayList<String>()
        var ok = true
        for (cmd in parsed.cmds) {
            when (cmd) {
                is LocalCommands.Cmd.Device -> {
                    val id = if (cmd.device == "light") prefs.lightId else prefs.ventId
                    if (prefs.sinricKey.isBlank() || id.isBlank()) { ok = false; out += "${cmd.device} is not set up"; continue }
                    val r = sinric.setPower(id, cmd.on)
                    if (r.isSuccess) out += "${cmd.device} ${if (cmd.on) "on" else "off"}" else { ok = false; out += "${cmd.device} did not respond" }
                }
                is LocalCommands.Cmd.Sensors, is LocalCommands.Cmd.DeviceState -> {
                    val t = prefs.tempId.takeIf { it.isNotBlank() }?.let { sinric.readDevice(it) }
                    val g = prefs.gasId.takeIf { it.isNotBlank() }?.let { sinric.readGasDevice(it) }
                    val parts = ArrayList<String>()
                    t?.temperature?.let { parts += "temperature %.1f°".format(it) }
                    t?.humidity?.let { parts += "humidity %.0f%%".format(it) }
                    g?.gas?.let { parts += "gas ${it.toInt()}" }
                    if (parts.isEmpty()) { ok = false; out += "no sensor data" } else out += parts.joinToString(", ")
                }
                is LocalCommands.Cmd.Scene -> {
                    val scene = Scenes.byId(cmd.id)
                    if (scene == null) { ok = false; out += "unknown scene" } else {
                        for (step in scene.steps) {
                            if (step !is Scenes.Step.Device) continue
                            val id = if (step.device == "light") prefs.lightId else prefs.ventId
                            if (id.isNotBlank() && prefs.sinricKey.isNotBlank()) sinric.setPower(id, step.on)
                        }
                        out += "${scene.title} done"
                    }
                }
                else -> { ok = false; out += "not available over a call" }
            }
        }
        return ok to out.joinToString("; ").replaceFirstChar { it.uppercase() }
    }
}
