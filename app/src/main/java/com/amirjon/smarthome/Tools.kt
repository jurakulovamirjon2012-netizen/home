package com.amirjon.smarthome

import android.Manifest
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** What the assistant needs from the screen: the panel's own device state and a way to keep its switches in sync. */
interface HomeActions {
    /** Legacy light/vent switch used by the offline fallback and the Claude fallback. */
    suspend fun setDevice(device: String, on: Boolean): String

    fun status(): String

    /** Last known sensor readings shown on the Home screen. */
    fun climate(): JSONObject

    /** A command changed (or confirmed) the power state of a device. Lets the Home screen update instantly. */
    fun onDeviceState(deviceId: String, on: Boolean?)
}

/**
 * The assistant's hands. Gemini only *asks* for these functions; every one is validated, checked for
 * permissions, executed for real, and returns the actual outcome so the answer never claims a
 * success that did not happen.
 */
class ToolRegistry(
    private val prefs: Prefs,
    private val sinric: SinricClient,
    private val phone: PhoneController,
    private val music: MusicController,
    private val gemini: GeminiClient,
    private val host: PhoneHost,
    private val home: HomeActions,
    private val memory: MemoryStore
) {
    private var askedNotificationPermission = false
    private val comms = PhoneComms(host)

    // ------------------------------------------------------------------ declarations

    private class P(val name: String, val type: String, val desc: String, val enum: List<String>? = null)
    private class Spec(val name: String, val desc: String, val params: List<P> = emptyList(), val required: List<String> = emptyList())

    private fun specs(searchAvailable: Boolean): List<Spec> {
        val list = ArrayList<Spec>()
        list += Spec(
            "control_sinric_device",
            "Control a SinricPro smart-home device (light, ventilation fan, switch). Use it for any request to switch something on or off or set its level. " +
                "Pass the device name the user said, matching the known device list.",
            listOf(
                P("device", "string", "Device name as the user said it, e.g. \"light\", \"ventilation\", \"bedroom light\"."),
                P("action", "string", "What to do.", listOf("on", "off", "set_brightness", "set_level", "get_state")),
                P("value", "integer", "0-100 for set_brightness or set_level."),
                P("confirmed", "boolean", "true ONLY after the user explicitly agreed when this tool asked for confirmation.")
            ),
            listOf("device", "action")
        )
        list += Spec(
            "get_status",
            "Read the live smart-home sensors and switches: room temperature, humidity (DHT11), gas level, and whether the light and ventilation are on."
        )
        list += Spec(
            "set_volume",
            "Change or mute the phone volume. Use level_percent for an absolute level, change_percent for louder (+) or quieter (-).",
            listOf(
                P("stream", "string", "Which volume. Default media.", listOf("media", "ring", "alarm", "notification", "call")),
                P("level_percent", "integer", "Absolute level 0-100."),
                P("change_percent", "integer", "Relative change, e.g. 15 or -15."),
                P("mute", "boolean", "true to mute, false to unmute.")
            )
        )
        list += Spec(
            "control_device_setting",
            "Read or change a phone setting: wifi, bluetooth, brightness, dnd (Do Not Disturb), or open a Settings page. " +
                "Android may not allow direct changes; the result says what really happened.",
            listOf(
                P("setting", "string", "Which setting.", listOf("wifi", "bluetooth", "brightness", "dnd", "open_settings")),
                P("action", "string", "wifi/bluetooth: status|on|off|open_settings. brightness: status|set|up|down. dnd: status|off|priority|alarms|on|open_settings. open_settings: ignored."),
                P("value", "integer", "Brightness percent for set, or step percent for up/down."),
                P("page", "string", "For open_settings: wifi, bluetooth, sound, display, battery, dnd, location, storage, apps or main."),
                P("confirmed", "boolean", "true ONLY after the user explicitly agreed when this tool asked for confirmation.")
            ),
            listOf("setting")
        )
        list += Spec(
            "control_music",
            "Play and control music or videos. Plays inside the app from YouTube (source youtube), or internet radio (source radio), or opens the YouTube Music app (source youtube_music). " +
                "For a specific song, artist or video use youtube. For a mood or genre either works.",
            listOf(
                P("action", "string", "What to do.", listOf("play", "pause", "resume", "stop", "next", "previous", "volume_up", "volume_down", "now_playing")),
                P("query", "string", "For play: the song, artist, genre or mood, or a YouTube link."),
                P("source", "string", "Where to play. Omit to use the user's default.", listOf("youtube", "radio", "youtube_music"))
            ),
            listOf("action")
        )
        list += Spec(
            "remember",
            "Save a fact to long-term memory. Call this whenever the user asks you to remember something (remember, remember that, eslab qol, eslab qoling, запомни...). " +
                "Never call it on your own initiative.",
            listOf(P("fact", "string", "One short self-contained sentence in the user's language, e.g. \"Amirjon's sister's birthday is on May 3.\" Never include passwords or keys.")),
            listOf("fact")
        )
        list += Spec(
            "forget",
            "Delete something from long-term memory when the user asks you to forget it, or delete everything with forget_all.",
            listOf(
                P("query", "string", "Words that identify the memory to delete."),
                P("forget_all", "boolean", "true to wipe the whole memory. Needs the user's explicit confirmation first."),
                P("confirmed", "boolean", "true ONLY after the user explicitly agreed to wipe everything.")
            )
        )
        list += Spec(
            "set_timer",
            "Start a countdown timer in the phone's Clock app. Use for 'set a timer for 5 minutes', 'remind me in 20 minutes'.",
            listOf(
                P("seconds", "integer", "Length in seconds (1 to 86400). Convert minutes and hours yourself."),
                P("label", "string", "Optional short label, e.g. 'tea'.")
            ),
            listOf("seconds")
        )
        list += Spec(
            "set_alarm",
            "Set an alarm in the phone's Clock app for a clock time (24-hour hour and minute).",
            listOf(
                P("hour", "integer", "0-23."),
                P("minute", "integer", "0-59."),
                P("label", "string", "Optional short label.")
            ),
            listOf("hour", "minute")
        )
        list += Spec(
            "make_call",
            "Start an internet (WebRTC) voice + command call to a receiver saved in the app phonebook. Use when the user says call, phone or ring a saved name (\"call Friend\", \"call Living Room\") or a 6-8 digit receiver number. If the user also wants something said (\"call Friend and say dinner is ready\"), put it in message: the receiver phone speaks it aloud once connected.",
            listOf(
                P("target", "string", "The phonebook name as the user said it, or a 6-8 digit receiver number."),
                P("message", "string", "Optional. What to tell them, as a short statement about the user in the third person without a greeting, e.g. \"the plants are watered\" or \"he will be home at 6\"."),
                P("language", "string", "Language of the message: en, ru or uz.", listOf("en", "ru", "uz"))
            ),
            listOf("target")
        )
        list += Spec(
            "send_sms",
            "Send a text message (SMS). ALWAYS call it first without confirmed; it replies asking for confirmation. Read the recipient and message back to the user, and call again with confirmed=true ONLY after they clearly say yes.",
            listOf(
                P("target", "string", "A contact name as the user said it, or a phone number."),
                P("text", "string", "The message to send, in the user's words."),
                P("confirmed", "boolean", "true ONLY after the user explicitly agreed to send this exact message.")
            ),
            listOf("target", "text")
        )
        list += Spec(
            "run_scene",
            "Run a routine: night (lights and fan off, music stopped), away (leaving: everything off), home (light on), fresh (fan and light on).",
            listOf(P("scene", "string", "Which scene.", listOf("night", "away", "home", "fresh"))),
            listOf("scene")
        )
        list += Spec("get_phone_status", "Read the phone: battery percentage, charging, network, storage, volumes, brightness, Wi-Fi, Bluetooth and Do Not Disturb state.")
        if (searchAvailable) {
            list += Spec(
                "search_web",
                "Search Google for CURRENT or verifiable information: news, today's weather, sports results, prices, recent releases, anything that may have changed. " +
                    "Do not use for greetings, chat, jokes, explanations or timeless facts.",
                listOf(
                    P("query", "string", "A complete, self-contained search query."),
                    P("language", "string", "The language the user speaks, e.g. English, Russian, Uzbek.")
                ),
                listOf("query")
            )
        }
        return list
    }

    private fun typeOf(t: String, upper: Boolean) = if (upper) t.uppercase(Locale.ROOT) else t

    private fun schema(s: Spec, upper: Boolean): JSONObject {
        val props = JSONObject()
        for (p in s.params) {
            val o = JSONObject().put("type", typeOf(p.type, upper)).put("description", p.desc)
            if (p.enum != null) o.put("enum", JSONArray(p.enum))
            props.put(p.name, o)
        }
        val o = JSONObject().put("type", typeOf("object", upper)).put("properties", props)
        if (s.required.isNotEmpty()) o.put("required", JSONArray(s.required))
        return o
    }

    /** Gemini function declarations. Search is exposed as an ordinary function (see [search]) so it works alongside the others. */
    fun geminiTools(): JSONArray {
        val decl = JSONArray()
        for (s in specs(searchAvailable = prefs.searchEnabled && prefs.geminiKey.isNotBlank())) {
            val o = JSONObject().put("name", s.name).put("description", s.desc)
            if (s.params.isNotEmpty()) o.put("parameters", schema(s, upper = true))
            decl.put(o)
        }
        return JSONArray().put(JSONObject().put("functionDeclarations", decl))
    }

    /** Reduced tool set for the optional Claude fallback. */
    fun claudeTools(): JSONArray {
        val arr = JSONArray()
        for (s in specs(false).filter { it.name == "control_sinric_device" || it.name == "get_status" || it.name == "control_music" || it.name == "remember" || it.name == "forget" }) {
            arr.put(JSONObject().put("name", s.name).put("description", s.desc).put("input_schema", schema(s, upper = false)))
        }
        return arr
    }

    // ------------------------------------------------------------------ execution

    suspend fun execute(name: String, args: JSONObject): ToolResult {
        return try {
            withTimeout(if (name == "search_web") 45_000 else 25_000) {
                when (name) {
                    "control_sinric_device" -> controlSinric(args)
                    "control_device" -> controlSinric(JSONObject().put("device", args.optString("device")).put("action", args.optString("state").lowercase()))
                    "get_status" -> status()
                    "set_volume" -> onMain {
                        phone.setVolume(
                            args.optString("stream").ifBlank { "media" },
                            intArg(args, "level_percent"), intArg(args, "change_percent"), boolArg(args, "mute")
                        )
                    }
                    "control_device_setting" -> onMain { deviceSetting(args) }
                    "control_music" -> musicTool(args)
                    "get_phone_status" -> onMain { ToolResult.ok("Phone status read.", phone.status()) }
                    "search_web" -> search(args)
                    "set_timer" -> onMain { comms.setTimer(intArg(args, "seconds") ?: 0, args.optString("label").ifBlank { null }) }
                    "set_alarm" -> onMain { comms.setAlarm(intArg(args, "hour") ?: -1, intArg(args, "minute") ?: 0, args.optString("label").ifBlank { null }) }
                    "make_call" -> onMain { comms.call(args.optString("target"), args.optString("message").ifBlank { null }, args.optString("language").ifBlank { null }) }
                    "send_sms" -> onMain { comms.sendSms(args.optString("target"), args.optString("text"), boolArg(args, "confirmed") == true) }
                    "run_scene" -> runScene(args.optString("scene"))
                    "remember" -> remember(args)
                    "forget" -> forget(args)
                    else -> ToolResult.fail("Unknown tool $name.")
                }
            }
        } catch (e: TimeoutCancellationException) {
            ToolResult.fail("That took too long and was cancelled.")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.fail("The action failed: ${e.message?.take(80) ?: e.javaClass.simpleName}.")
        }
    }

    private fun remember(args: JSONObject): ToolResult {
        var fact = args.optString("fact").trim().trim('"').trim('\'').removePrefix("that ").removePrefix("That ").trim()
        if (fact.isEmpty()) fact = args.optString("text").ifBlank { args.optString("memory") }.trim()
        if (fact.isEmpty()) return ToolResult.fail("There was nothing to remember. Ask the user what to remember.")
        return when (val r = memory.add(fact)) {
            is MemoryList.AddResult.Added -> ToolResult.ok("Saved to memory: \"${r.item.text}\".")
            is MemoryList.AddResult.Updated -> ToolResult.ok("Updated an existing memory: \"${r.item.text}\".")
            is MemoryList.AddResult.Duplicate -> ToolResult.ok("I already had this in memory: \"${r.item.text}\".")
            MemoryList.AddResult.Full -> ToolResult.fail("Memory is full. The user can delete old items on the Memory screen (Settings), or ask you to forget something.")
            is MemoryList.AddResult.Rejected -> ToolResult.fail("Not saved. ${r.reason}")
        }
    }

    private fun forget(args: JSONObject): ToolResult {
        if (boolArg(args, "forget_all") == true) {
            if (boolArg(args, "confirmed") != true) return ToolResult.confirm("This wipes everything I remember (except my name and yours). Ask the user to confirm, then call again with confirmed=true.")
            val n = memory.all().size
            memory.clear()
            return ToolResult.ok("Deleted all $n saved memories.")
        }
        val q = args.optString("query").trim()
        if (q.isEmpty()) return ToolResult.fail("Which memory should I forget? The query is missing.")
        val hits = memory.find(q)
        return when {
            hits.isEmpty() -> ToolResult.fail("I have no saved memory matching \"$q\". Built-in facts (names) cannot be deleted.")
            hits.size > 1 -> ToolResult.fail("Several memories match: ${hits.joinToString("; ") { "\"" + it.text + "\"" }}. Ask which one to forget.")
            else -> { memory.remove(hits[0].id); ToolResult.ok("Forgot: \"${hits[0].text}\".") }
        }
    }

    private suspend fun <T> onMain(block: suspend () -> T): T = withContext(Dispatchers.Main.immediate) { block() }

    private fun intArg(a: JSONObject, k: String): Int? {
        if (!a.has(k) || a.isNull(k)) return null
        return when (val v = a.opt(k)) {
            is Number -> v.toInt()
            is String -> v.trim().toDoubleOrNull()?.toInt()
            else -> null
        }
    }

    private fun boolArg(a: JSONObject, k: String): Boolean? {
        if (!a.has(k) || a.isNull(k)) return null
        return when (val v = a.opt(k)) {
            is Boolean -> v
            is String -> when (v.lowercase()) { "true", "yes", "on" -> true; "false", "no", "off" -> false; else -> null }
            else -> null
        }
    }

    // ------------------------------------------------------------------ smart home

    /** The account's devices plus the four configured on the Home screen, so control works even if listing fails. */
    private suspend fun controllableDevices(): List<DeviceInfo> {
        val fromAccount = sinric.listDevices()
        val out = ArrayList(fromAccount)
        fun addIfMissing(id: String, name: String, type: String) {
            if (id.isNotBlank() && out.none { it.id == id }) out += DeviceInfo(id, name, type)
        }
        addIfMissing(prefs.lightId, "Light", "light")
        addIfMissing(prefs.ventId, "Ventilation", "fan")
        return out
    }

    private fun aliases(): Map<String, String> {
        val m = HashMap<String, String>()
        if (prefs.lightId.isNotBlank()) { m["light"] = prefs.lightId; m["lamp"] = prefs.lightId; m["lights"] = prefs.lightId }
        if (prefs.ventId.isNotBlank()) { m["vent"] = prefs.ventId; m["fan"] = prefs.ventId; m["ventilation"] = prefs.ventId; m["ventilator"] = prefs.ventId }
        return m
    }

    /** One line about what is playing, for the system prompt. */
    fun musicActive(): Boolean = music.state().source != null

    fun musicSummary(): String {
        val st = music.state()
        return if (st.source == null) "" else "${st.source.name.lowercase()} - \"${st.title}\" (${if (st.playing) "playing" else "paused"})"
    }

    /** Device names for the system prompt, so Gemini says names that really exist. */
    fun deviceNamesForPrompt(): String {
        val names = sinric.knownDevices().map { it.name }.toMutableList()
        if (names.isEmpty()) {
            if (prefs.lightId.isNotBlank()) names += "light"
            if (prefs.ventId.isNotBlank()) names += "ventilation"
        }
        return names.joinToString(", ")
    }

    private suspend fun controlSinric(args: JSONObject): ToolResult {
        if (prefs.sinricKey.isBlank()) return ToolResult.fail("The SinricPro API key is not set. It can be added in Settings.")
        val query = args.optString("device").trim()
        val action = args.optString("action").trim().lowercase(Locale.ROOT)
        val value = intArg(args, "value")
        val confirmed = boolArg(args, "confirmed") == true
        if (query.isEmpty()) return ToolResult.fail("Which device? The device name is missing.")
        if (action !in setOf("on", "off", "set_brightness", "set_level", "get_state")) {
            return ToolResult.fail("Unknown action '$action'. Use on, off, set_brightness, set_level or get_state.")
        }

        val devices = controllableDevices()
        val device = when (val m = DeviceMatcher.match(query, devices, aliases())) {
            is MatchResult.Found -> m.device
            is MatchResult.Ambiguous ->
                return ToolResult.fail("More than one device matches \"$query\": ${m.candidates.joinToString { it.name }}. Ask the user which one.")
            MatchResult.NotFound ->
                return ToolResult.fail("I have no smart-home device called \"$query\". Known devices: ${devices.joinToString { it.name }.ifBlank { "none" }}.")
        }

        if (action != "get_state" && DeviceMatcher.isSensitive(device) && !confirmed) {
            return ToolResult.confirm("\"${device.name}\" is a safety-related device. Ask the user to confirm they want it switched $action, then call again with confirmed=true.")
        }

        return when (action) {
            "get_state" -> {
                val r = sinric.readDevice(device.id) ?: return ToolResult.fail("I could not read ${device.name}. It may be offline or the key is wrong.")
                ToolResult.ok(
                    "${device.name}: " + when (r.power) { true -> "on"; false -> "off"; null -> "state unknown" },
                    readingJson(device.name, r)
                )
            }
            "on", "off" -> {
                val want = action == "on"
                val sent = sinric.setPower(device.id, want)
                if (sent.isFailure) return ToolResult.fail("${device.name} did not respond: ${sent.exceptionOrNull()?.message ?: "unknown error"}.")
                // Read the state back so "on" is only reported when the device really says so.
                delay(700)
                val back = sinric.readDevice(device.id)
                when (back?.power) {
                    want -> { home.onDeviceState(device.id, want); ToolResult.ok("${device.name} is now $action (confirmed by the device).") }
                    null -> { home.onDeviceState(device.id, want); ToolResult.ok("The $action command was sent to ${device.name}. I could not read the state back to confirm it.") }
                    else -> ToolResult.fail("I sent the $action command to ${device.name}, but it still reports ${if (back.power == true) "on" else "off"}. It may be offline or slow to respond.")
                }
            }
            "set_brightness", "set_level" -> {
                val v = value ?: return ToolResult.fail("Tell me the level, 0 to 100.")
                val r = if (action == "set_brightness") sinric.setBrightness(device.id, v) else sinric.setPowerLevel(device.id, v)
                if (r.isFailure) ToolResult.fail("${device.name} did not accept that: ${r.exceptionOrNull()?.message ?: "unknown error"}. It may not support ${action.removePrefix("set_")}.")
                else ToolResult.ok("The ${action.removePrefix("set_")} of ${device.name} was set to ${v.coerceIn(0, 100)} percent (command accepted; I did not read it back).")
            }
            else -> ToolResult.fail("Unsupported action.")
        }
    }

    private fun readingJson(name: String, r: SensorParser.Reading): JSONObject {
        val o = JSONObject().put("device", name)
        r.power?.let { o.put("power", if (it) "on" else "off") }
        r.temperature?.let { o.put("temperature_c", it) }
        r.humidity?.let { o.put("humidity_percent", it) }
        r.gas?.let { o.put("gas_level", it) }
        return o
    }

    private suspend fun status(): ToolResult {
        val o = JSONObject()
        val problems = ArrayList<String>()
        if (prefs.sinricKey.isBlank()) {
            o.put("last_known", home.climate())
            return ToolResult.fail("The SinricPro API key is not set, so I cannot read live data. Last known values are included.", o)
        }
        val (light, vent, climate, gas) = coroutineScope {
            val l = async { if (prefs.lightId.isNotBlank()) sinric.readDevice(prefs.lightId) else null }
            val v = async { if (prefs.ventId.isNotBlank()) sinric.readDevice(prefs.ventId) else null }
            val c = async { if (prefs.tempId.isNotBlank()) sinric.readDevice(prefs.tempId) else null }
            val g = async { if (prefs.gasId.isNotBlank()) sinric.readGasDevice(prefs.gasId) else null }
            listOf(l, v, c, g).awaitAll().let { Quad(it[0], it[1], it[2], it[3]) }
        }
        if (light != null) { o.put("light", if (light.power == true) "on" else if (light.power == false) "off" else "unknown"); light.power?.let { home.onDeviceState(prefs.lightId, it) } }
        else if (prefs.lightId.isNotBlank()) problems += "light"
        if (vent != null) { o.put("ventilation", if (vent.power == true) "on" else if (vent.power == false) "off" else "unknown"); vent.power?.let { home.onDeviceState(prefs.ventId, it) } }
        else if (prefs.ventId.isNotBlank()) problems += "ventilation"
        if (climate != null) {
            climate.temperature?.let { o.put("temperature_c", it).put("temperature_feel", SensorLevels.temperatureLabel(it).lowercase()) }
            climate.humidity?.let { o.put("humidity_percent", it).put("humidity_feel", SensorLevels.humidityLabel(it).lowercase()) }
        } else if (prefs.tempId.isNotBlank()) problems += "temperature sensor"
        if (gas != null) {
            // The stored device document may hold no value; fall back to the last live value the Home tab received.
            (gas.gas ?: home.climate().optDouble("gas").takeIf { !it.isNaN() })?.let {
                o.put("gas_level", it)
                o.put("gas_status", SensorLevels.gasLabel(SensorLevels.gas(it, prefs.gasWarn, prefs.gasDanger)).lowercase())
            }
        } else if (prefs.gasId.isNotBlank()) problems += "gas sensor"
        if (prefs.gasId.isBlank()) o.put("note", "No gas sensor device ID is set on the Home screen.")
        if (problems.isNotEmpty()) o.put("unreachable", JSONArray(problems))
        val msg = if (problems.isEmpty()) "Live readings fetched." else "Some devices could not be read: ${problems.joinToString()}."
        return ToolResult(problems.size < 4, msg, o)
    }

    private data class Quad(val a: SensorParser.Reading?, val b: SensorParser.Reading?, val c: SensorParser.Reading?, val d: SensorParser.Reading?)

    // ------------------------------------------------------------------ scenes

    /** Runs every step of a scene and reports honestly which ones worked. */
    private suspend fun runScene(id: String): ToolResult {
        val scene = Scenes.byId(id.lowercase(Locale.ROOT)) ?: return ToolResult.fail("I do not know a scene called \"$id\".")
        val done = ArrayList<String>(); val failed = ArrayList<String>()
        for (step in scene.steps) {
            when (step) {
                is Scenes.Step.Device -> {
                    val name = if (step.device == "light") "light" else "ventilation"
                    val r = controlSinric(JSONObject().put("device", step.device).put("action", if (step.on) "on" else "off"))
                    if (r.ok) done += "$name ${if (step.on) "on" else "off"}" else failed += name
                }
                Scenes.Step.StopMusic -> if (music.state().source != null) {
                    val r = musicTool(JSONObject().put("action", "stop"))
                    if (r.ok) done += "music stopped" else failed += "music"
                }
            }
        }
        return when {
            failed.isEmpty() -> ToolResult.ok("${scene.title}: " + (done.joinToString(", ").ifBlank { "nothing needed changing" }) + ".")
            done.isEmpty() -> ToolResult.fail("${scene.title}: nothing worked (${failed.joinToString(", ")}). Check the SinricPro connection.")
            else -> ToolResult(false, "${scene.title}: done ${done.joinToString(", ")}; could not do ${failed.joinToString(", ")}.")
        }
    }

    // ------------------------------------------------------------------ phone settings

    private suspend fun deviceSetting(args: JSONObject): ToolResult {
        val setting = args.optString("setting").lowercase(Locale.ROOT)
        val action = args.optString("action").lowercase(Locale.ROOT).ifBlank { "status" }
        val confirmed = boolArg(args, "confirmed") == true
        return when (setting) {
            "wifi", "wi-fi" -> phone.wifi(action, confirmed)
            "bluetooth" -> phone.bluetooth(action, confirmed)
            "brightness" -> phone.brightness(action, intArg(args, "value"))
            "dnd", "do_not_disturb" -> phone.dnd(action, confirmed)
            "open_settings" -> phone.openSettings(args.optString("page").ifBlank { "main" })
            "flashlight", "torch" -> ToolResult.fail("Flashlight control is not available in this app.")
            else -> ToolResult.fail("Unknown setting '$setting'.")
        }
    }

    // ------------------------------------------------------------------ music

    private suspend fun musicTool(args: JSONObject): ToolResult {
        val query = args.optString("query").ifBlank { null }
        val source = args.optString("source").ifBlank { null }
        return when (args.optString("action").lowercase(Locale.ROOT)) {
            "play" -> {
                // Radio keeps running in a foreground service; on Android 13+ that needs the notification permission (asked once).
                if (Build.VERSION.SDK_INT >= 33 && !askedNotificationPermission &&
                    (source == "radio" || (source == null && prefs.musicSource == "radio"))
                ) {
                    askedNotificationPermission = true
                    if (host.context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        host.requestPermission(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                music.play(host, query, source)
            }
            "pause" -> music.pause()
            "resume" -> music.resume()
            "stop" -> music.stop()
            "next" -> music.next()
            "previous" -> music.previous()
            "volume_up" -> onMain { phone.setVolume("media", null, 12, null) }
            "volume_down" -> onMain { phone.setVolume("media", null, -12, null) }
            "now_playing" -> {
                val j = music.nowPlayingJson()
                ToolResult.ok(if (j.optBoolean("active")) "Now playing: ${j.optString("title")}." else "Nothing is playing.", j)
            }
            else -> ToolResult.fail("Unknown music action.")
        }
    }

    // ------------------------------------------------------------------ Google Search grounding

    /**
     * Runs a Google-Search-grounded Gemini request. The result carries `verified` (real sources were
     * returned) and the source names, so the assistant can tell searched facts from remembered ones.
     */
    private suspend fun search(args: JSONObject): ToolResult {
        if (!prefs.searchEnabled) return ToolResult.fail("Web search is turned off in Settings, so I cannot verify current information.")
        val q = args.optString("query").trim()
        if (q.isEmpty()) return ToolResult.fail("What should I search for?")
        val lang = args.optString("language").ifBlank { null }
        val viaGemini = try { searchWithGemini(q, lang) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        if (viaGemini != null && viaGemini.ok) return viaGemini
        // Gemini's Google Search failed or could not verify: try the public backups before giving up.
        val backup = try { webFallback.answer(q) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        if (backup != null) {
            return ToolResult.ok(backup.text, JSONObject().put("verified", true).put("sources", JSONArray().put(backup.source)).put("search_queries", JSONArray().put(q)))
        }
        return viaGemini ?: ToolResult.fail("I could not search the web right now. Do not invent current facts.")
    }

    private val webFallback = WebFallback()

    private suspend fun searchWithGemini(q: String, lang: String?): ToolResult? {
        return try {
            val fmt = SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", Locale.US).apply { timeZone = TimeZone.getDefault() }
            val g = gemini.grounded(q, lang, "Today is ${fmt.format(Date())} (${TimeZone.getDefault().id}).")
            val data = JSONObject()
                .put("verified", g.verified)
                .put("sources", JSONArray(g.sources))
                .put("search_queries", JSONArray(g.queries))
            if (g.text.isBlank()) ToolResult.fail("Search returned nothing usable. Do not invent current facts.", data)
            else if (!g.verified) ToolResult(false, "Search returned no verifiable sources. Say you could not verify this. Unverified text: ${g.text}", data)
            else ToolResult(true, g.text, data)
        } catch (e: GeminiException) {
            if (e.kind == GeminiException.Kind.NO_KEY) ToolResult.fail("Web search needs the Gemini key in Settings.") else null
        }
    }
}
