package com.amirjon.smarthome

import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Last measured response times, shown in Settings > Diagnostics. */
object Metrics {
    @Volatile var last: String = "No measurements yet. Talk to the assistant first."
}

/**
 * The brain. Gemini understands the user (voice or text), decides which tools to call, and writes
 * the answer, which is streamed sentence by sentence so speech can begin immediately.
 *
 * This class only reasons and orchestrates; everything that touches Android or SinricPro happens in
 * [ToolRegistry]. If Gemini is unreachable it falls back to Claude (when a key is set) or to a small
 * offline command parser for the light and ventilation.
 */
class Assistant(
    private val prefs: Prefs,
    private val home: HomeActions,
    private val tools: ToolRegistry,
    private val gemini: GeminiClient,
    private val memory: MemoryStore
) {

    companion object {
        const val IGNORE = "IGNORE"
        private const val TAG = "SmartHomeAssistant"
        private const val MAX_ROUNDS = 5
    }

    sealed class Input {
        class Text(val text: String) : Input()
        class Audio(val wav: ByteArray, val ignoreNoise: Boolean) : Input()
    }

    interface Listener {
        /** What the user said (Gemini's transcription of a voice message). */
        fun onTranscript(text: String)
        fun onEmotion(emotion: FaceView.Emotion)
        /** The reply so far, cleaned for display. */
        fun onPartial(text: String)
        /** A complete sentence that can be spoken now. */
        fun onSentence(sentence: String)
        fun onToolStart(name: String, args: JSONObject)
        fun onToolDone(name: String, result: ToolResult)
    }

    class Reply(
        val text: String,
        val error: String? = null,
        val ignored: Boolean = false,
        val busy: Boolean = false,
        val sources: List<String> = emptyList(),
        val usedSearch: Boolean = false,
        val toolFailed: Boolean = false,
        val firstTokenMs: Long = -1,
        val firstSentenceMs: Long = -1,
        val totalMs: Long = 0
    )

    val window = ConversationWindow(maxExchanges = 10)
    private val busy = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    private val recentActions = ArrayDeque<String>()

    private val claudeHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    val usesGemini: Boolean get() = prefs.geminiKey.isNotBlank()

    fun clearContext() {
        window.clear()
        synchronized(recentActions) { recentActions.clear() }
    }

    fun restore(turns: List<ConversationWindow.Turn>) {
        window.restore(turns)
        synchronized(recentActions) { recentActions.clear() }
    }

    // ------------------------------------------------------------------ entry point

    suspend fun converse(input: Input, l: Listener): Reply {
        if (!busy.compareAndSet(false, true)) return Reply("", busy = true)
        val started = System.nanoTime()
        try {
            // Clear short commands (light, vent, sensors, music buttons) run instantly, without the AI.
            if (input is Input.Text && prefs.fastCommands) fast(input.text, l, started, force = false)?.let { return it }
            return when {
                input is Input.Audio && !usesGemini ->
                    Reply("", error = "To use voice with my AI, add a Gemini key in Settings, or type your message.")
                usesGemini -> runGemini(input, l, started)
                input is Input.Text && prefs.claudeKey.isNotBlank() -> runClaude(input.text, l, started)
                input is Input.Text ->
                    fast(input.text, l, started, force = true)
                        ?: Reply("", error = "To chat with me, add a Gemini key in Settings. Until then I understand simple commands like \"turn on the light\".")
                else -> Reply("", error = "To use my AI, add a Gemini key in Settings.")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "converse failed", e)
            return Reply("", error = "Something went wrong on my side. Please try again.")
        } finally {
            busy.set(false)
        }
    }

    // ------------------------------------------------------------------ instant commands

    /**
     * Runs a clear command locally. Returns null when the text is not a clear command, or when the
     * command could not be done and the AI should explain what happened (unless [force]).
     */
    private suspend fun fast(text: String, l: Listener, started: Long, force: Boolean): Reply? {
        // "remember ..." is saved locally so it never depends on the model calling a tool.
        localRemember(text)?.let { msg ->
            ui { l.onEmotion(FaceView.Emotion.HAPPY) }
            emitWhole(msg, l)
            window.add(text.trim(), msg)
            return Reply(msg, firstSentenceMs = ms(started), totalMs = ms(started))
        }
        val parsed = LocalCommands.parse(text, tools.musicActive()) ?: return null
        val lang = parsed.lang
        val lines = ArrayList<String>()
        val fastSources = ArrayList<String>()
        var failed = false
        var failMessage = ""
        for (cmd in parsed.cmds) {
            when (cmd) {
                is LocalCommands.Cmd.Device -> {
                    val args = JSONObject().put("device", cmd.device).put("action", if (cmd.on) "on" else "off")
                    ui { l.onToolStart("control_sinric_device", args) }
                    val res = tools.execute("control_sinric_device", args)
                    ui { l.onToolDone("control_sinric_device", res) }
                    if (res.ok && res.message.contains("confirmed by the device")) lines += LocalCommands.deviceDone(lang, cmd.device, cmd.on)
                    else { failed = true; failMessage = res.message }
                    recordAction("${cmd.device}: ${if (cmd.on) "on" else "off"} -> ${if (res.ok) "done" else "failed"}")
                }
                is LocalCommands.Cmd.Music -> {
                    val args = JSONObject().put("action", cmd.action)
                    ui { l.onToolStart("control_music", args) }
                    val res = tools.execute("control_music", args)
                    ui { l.onToolDone("control_music", res) }
                    if (res.ok) lines += LocalCommands.music(lang, cmd.action) else { failed = true; failMessage = res.message }
                }
                is LocalCommands.Cmd.Play -> {
                    val args = JSONObject().put("action", "play").put("query", cmd.query)
                    ui { l.onToolStart("control_music", args) }
                    val res = tools.execute("control_music", args)
                    ui { l.onToolDone("control_music", res) }
                    if (res.ok) lines += LocalCommands.playing(lang, cmd.query) else { failed = true; failMessage = res.message }
                }
                is LocalCommands.Cmd.OpenSettings -> {
                    val args = JSONObject().put("setting", "open_settings").put("page", cmd.page)
                    ui { l.onToolStart("control_device_setting", args) }
                    val res = tools.execute("control_device_setting", args)
                    ui { l.onToolDone("control_device_setting", res) }
                    if (res.ok) lines += LocalCommands.settingsOpened(lang) else { failed = true; failMessage = res.message }
                }
                is LocalCommands.Cmd.Search -> {
                    val args = JSONObject().put("query", cmd.query).put("language", when (lang) { "ru" -> "Russian"; "uz" -> "Uzbek"; else -> "English" })
                    ui { l.onEmotion(FaceView.Emotion.THINKING) }
                    ui { l.onToolStart("search_web", args) }
                    val res = tools.execute("search_web", args)
                    ui { l.onToolDone("search_web", res) }
                    if (res.ok) {
                        lines += res.message
                        res.data?.optJSONArray("sources")?.let { a -> for (i in 0 until a.length()) fastSources += a.optString(i) }
                    } else lines += LocalCommands.searchFailed(lang)
                }
                is LocalCommands.Cmd.Timer -> {
                    val args = JSONObject().put("seconds", cmd.seconds)
                    ui { l.onToolStart("set_timer", args) }
                    val res = tools.execute("set_timer", args)
                    ui { l.onToolDone("set_timer", res) }
                    if (res.ok) lines += LocalCommands.timerSet(lang, cmd.seconds) else { failed = true; failMessage = res.message }
                }
                is LocalCommands.Cmd.Alarm -> {
                    val args = JSONObject().put("hour", cmd.hour).put("minute", cmd.minute)
                    ui { l.onToolStart("set_alarm", args) }
                    val res = tools.execute("set_alarm", args)
                    ui { l.onToolDone("set_alarm", res) }
                    if (res.ok) lines += LocalCommands.alarmSet(lang, cmd.hour, cmd.minute) else { failed = true; failMessage = res.message }
                }
                is LocalCommands.Cmd.Scene -> {
                    val args = JSONObject().put("scene", cmd.id)
                    ui { l.onToolStart("run_scene", args) }
                    val res = tools.execute("run_scene", args)
                    ui { l.onToolDone("run_scene", res) }
                    if (res.ok) lines += LocalCommands.sceneDone(lang, Scenes.byId(cmd.id)?.title ?: cmd.id) else { failed = true; failMessage = res.message }
                }
                is LocalCommands.Cmd.Call -> {
                    val args = JSONObject().put("target", cmd.target)
                    cmd.message?.let { args.put("message", it).put("language", lang) }
                    ui { l.onToolStart("make_call", args) }
                    val res = tools.execute("make_call", args)
                    ui { l.onToolDone("make_call", res) }
                    if (res.ok) lines += (if (cmd.message != null) res.message else LocalCommands.calling(lang, cmd.target)) else { failed = true; failMessage = res.message }
                }
                is LocalCommands.Cmd.DeviceState -> {
                    val c = home.climate()
                    val st = c.optString(if (cmd.device == "light") "light" else "ventilation").takeIf { it.isNotEmpty() }?.let { it == "on" }
                    lines += LocalCommands.deviceState(lang, cmd.device, st)
                }
                is LocalCommands.Cmd.Sensors -> lines += LocalCommands.sensors(lang, cmd, snapshot())
            }
        }
        if (failed && lines.isEmpty() && !force) return null          // the AI explains what went wrong, in the user's language
        val reply = if (failed) (lines + failMessage.ifBlank { LocalCommands.failure(lang) }).joinToString(" ") else lines.joinToString(" ")
        val mood = if (failed) FaceView.Emotion.SAD else FaceView.Emotion.HAPPY
        ui { l.onEmotion(mood) }
        emitWhole(reply, l)
        window.add(text.trim(), reply)
        return Reply(reply, sources = fastSources, toolFailed = failed, firstSentenceMs = ms(started), totalMs = ms(started)).also {
            Metrics.last = "Instant command in ${ms(started)} ms (no AI)"
        }
    }

    /** Detects "remember ..." / "eslab qol ..." / "запомни ..." and saves it without the model. */
    private fun localRemember(raw: String): String? {
        val s = raw.trim()
        if (s.length < 6) return null
        val patterns = listOf(
            Regex("""(?i)^(?:please\s+)?remember(?:\s+that)?\s+(.+)$"""),
            Regex("""(?i)^(?:don't|do not)\s+forget(?:\s+that)?\s+(.+)$"""),
            Regex("""(?i)^eslab\s+qol(?:ing|ib)?(?:\s+qo['\u2019]?y)?\s+(.+)$"""),
            Regex("""(?i)^yodda\s+tut\s+(.+)$"""),
            Regex("""(?i)^запомни(?:\s+что)?\s+(.+)$"""),
            Regex("""(?i)^не\s+забудь(?:\s+что)?\s+(.+)$""")
        )
        var fact: String? = null
        for (p in patterns) {
            val m = p.find(s)
            if (m != null) { fact = m.groupValues[1].trim().trimEnd('.', '!', '?'); break }
        }
        if (fact == null || fact.length < 3) return null
        return when (val r = memory.add(fact)) {
            is MemoryList.AddResult.Added -> "Got it. I will remember: \"${r.item.text}\"."
            is MemoryList.AddResult.Updated -> "Updated memory: \"${r.item.text}\"."
            is MemoryList.AddResult.Duplicate -> "I already remember that: \"${r.item.text}\"."
            MemoryList.AddResult.Full -> "Memory is full. Delete some items on the Memory screen, then try again."
            is MemoryList.AddResult.Rejected -> "I could not save that. ${r.reason}"
        }
    }

    private fun userLabel() = prefs.userName.ifBlank { "the user" }

    private fun snapshot(): LocalCommands.Snapshot {
        val c = home.climate()
        fun d(k: String) = if (c.has(k)) c.optDouble(k).takeIf { !it.isNaN() } else null
        return LocalCommands.Snapshot(
            d("temperature_c"), d("humidity_percent"), d("gas"),
            c.optString("light").takeIf { it.isNotEmpty() }?.let { it == "on" },
            c.optString("ventilation").takeIf { it.isNotEmpty() }?.let { it == "on" },
            prefs.gasWarn, prefs.gasDanger
        )
    }

    private fun recordAction(line: String) {
        synchronized(recentActions) {
            recentActions.addLast(line)
            while (recentActions.size > 6) recentActions.removeFirst()
        }
    }

    // ------------------------------------------------------------------ Gemini

    private suspend fun runGemini(input: Input, l: Listener, started: Long): Reply {
        val epoch = window.epoch
        val isAudio = input is Input.Audio
        val ignoreNoise = (input as? Input.Audio)?.ignoreNoise == true
        val system = systemPrompt(isAudio, ignoreNoise)
        val contents = JSONArray()
        for (t in window.snapshot()) {
            contents.put(turn("user", JSONArray().put(JSONObject().put("text", t.user))))
            contents.put(turn("model", JSONArray().put(JSONObject().put("text", t.model))))
        }
        val userText: String?
        when (input) {
            is Input.Text -> {
                userText = input.text.trim()
                contents.put(turn("user", JSONArray().put(JSONObject().put("text", userText))))
            }
            is Input.Audio -> {
                userText = null
                val b64 = withContext(Dispatchers.Default) { Base64.encodeToString(input.wav, Base64.NO_WRAP) }
                contents.put(
                    turn(
                        "user", JSONArray()
                            .put(JSONObject().put("text", "Voice message from the user:"))
                            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "audio/wav").put("data", b64)))
                    )
                )
            }
        }

        val proc = StreamProcessor(isAudio, ignoreNoise, l, started)
        val toolDecl = tools.geminiTools()
        var firstToken = -1L
        var usedSearch = false
        var toolFailed = false
        val sources = LinkedHashSet<String>()
        var lastToolMessage: String? = null

        try {
            for (round in 0 until MAX_ROUNDS) {
                currentCoroutineContext().ensureActive()
                val r = gemini.stream(system, contents, toolDecl) { chunk -> proc.feed(chunk) }
                if (firstToken < 0) firstToken = r.firstTokenMs
                proc.endRound()
                if (r.calls.isEmpty()) break

                contents.put(JSONObject().put("role", "model").put("parts", r.modelParts))
                val responses = JSONArray()
                val results = ArrayList<Pair<GeminiClient.FunctionCall, ToolResult>>()
                for (c in r.calls) {
                    ui { l.onToolStart(c.name, c.args) }
                    if (c.name == "search_web") ui { l.onEmotion(FaceView.Emotion.THINKING) }
                    val res = tools.execute(c.name, c.args)
                    ui { l.onToolDone(c.name, res) }
                    results += c to res
                    lastToolMessage = res.message
                    if (!res.ok && c.name != "search_web") toolFailed = true
                    recordAction(c, res)
                    if (c.name == "search_web") {
                        usedSearch = true
                        res.data?.optJSONArray("sources")?.let { a -> for (i in 0 until a.length()) sources += a.optString(i) }
                    }
                    responses.put(
                        JSONObject().put(
                            "functionResponse", JSONObject().put("name", c.name).put("response", JSONObject().put("result", res.toJson())).also { fr ->
                                // Gemini 3.x requires the call's id to be echoed back.
                                val cid = c.rawPart.optJSONObject("functionCall")?.optString("id").orEmpty()
                                if (cid.isNotEmpty()) fr.put("id", cid)
                            }
                        )
                    )
                }

                // A verified search already contains the finished spoken answer: use it directly and
                // skip one more round trip to the model.
                val only = results.singleOrNull()
                if (only != null && only.first.name == "search_web" && only.second.ok &&
                    only.second.data?.optBoolean("verified") == true && only.second.message.isNotBlank()
                ) {
                    proc.feedFinal(only.second.message)
                    break
                }
                // Simple successful actions that were already announced: no need to wait for another model
                // round trip just to say "done" (saves seconds). Anything unusual still goes back to the model.
                if (proc.visible.isNotBlank() && results.all { (c, res) -> res.ok && isSimpleSuccess(c, res) }) break
                contents.put(JSONObject().put("role", "user").put("parts", responses))
            }
        } catch (e: GeminiException) {
            proc.endRound()
            return gemFailure(e, input, l, started, proc)
        }

        if (proc.ignored) return Reply("", ignored = true, totalMs = ms(started))

        var text = SpokenText.clean(proc.visible.toString())
        if (text.isBlank()) {
            // The model finished without words after running tools: say what the tool reported.
            text = lastToolMessage?.let { SpokenText.clean(it) }.orEmpty().ifBlank { "Done." }
            emitWhole(text, l)
        }

        if (window.epoch == epoch) {
            val u = userText ?: proc.transcript ?: "(voice message)"
            window.add(u, text)
        }
        val total = ms(started)
        Metrics.last = "AI first token ${firstToken}ms, first sentence ${proc.firstSentenceMs}ms, total ${total}ms" +
            (if (usedSearch) " (Google Search used)" else "")
        Log.d(TAG, Metrics.last)
        return Reply(
            text, sources = sources.toList(), usedSearch = usedSearch, toolFailed = toolFailed,
            firstTokenMs = firstToken, firstSentenceMs = proc.firstSentenceMs, totalMs = total
        )
    }

    private suspend fun gemFailure(e: GeminiException, input: Input, l: Listener, started: Long, proc: StreamProcessor): Reply {
        // Text already spoken: keep it, but report the problem.
        if (e.partial) return Reply(SpokenText.clean(proc.visible.toString()))
        val recoverable = e.kind in setOf(
            GeminiException.Kind.NETWORK, GeminiException.Kind.TIMEOUT, GeminiException.Kind.SERVER, GeminiException.Kind.RATE_LIMIT
        )
        if (input is Input.Text) {
            // The AI is unreachable: simple commands still work, and Claude (if set) can answer.
            try {
                fast(input.text, l, started, force = false)?.let { return it }
                if (recoverable && prefs.claudeKey.isNotBlank()) return runClaude(input.text, l, started)
            } catch (ignored: kotlinx.coroutines.CancellationException) {
                throw ignored
            } catch (ignored: Exception) {
            }
        }
        Log.w(TAG, "gemini failed: ${e.kind} ${e.detail}")
        val msg = friendlyAiError(e, input is Input.Audio)
        emitWhole(msg, l)
        return Reply(msg, totalMs = ms(started))
    }

    /** What the user hears or reads when the AI cannot answer. Never technical. */
    private fun friendlyAiError(e: GeminiException, audio: Boolean): String = when (e.kind) {
        GeminiException.Kind.NO_KEY -> "Add a Gemini API key in Settings and I can help with that."
        GeminiException.Kind.AUTH -> "The AI key needs attention. Open Settings and check the Gemini key."
        GeminiException.Kind.RATE_LIMIT -> "The AI is busy for a moment. Please try again in a few seconds."
        GeminiException.Kind.NETWORK, GeminiException.Kind.TIMEOUT ->
            if (audio) "I could not reach the AI to hear you. Check your internet, or type your message."
            else "I could not reach the AI right now. Check your internet and try again."
        else -> if (audio) "I did not catch that. Please say it again, or type it." else "I could not complete that just now. Please try again."
    }

    private fun isSimpleSuccess(c: GeminiClient.FunctionCall, r: ToolResult): Boolean = when (c.name) {
        "control_music" -> when (c.args.optString("action")) {
            "play" -> r.message.startsWith("Playing")
            "pause", "resume", "stop", "next", "previous" -> true
            else -> false
        }
        "control_sinric_device" -> c.args.optString("action") in setOf("on", "off") && r.message.contains("confirmed by the device")
        else -> false
    }

    private fun turn(role: String, parts: JSONArray) = JSONObject().put("role", role).put("parts", parts)

    private fun recordAction(c: GeminiClient.FunctionCall, r: ToolResult) {
        val line = when (c.name) {
            "control_sinric_device" -> "${c.args.optString("device")}: ${c.args.optString("action")} -> ${if (r.ok) "done" else "failed"}"
            "set_volume" -> "volume change -> ${if (r.ok) "done" else "failed"}"
            "control_music" -> "music ${c.args.optString("action")} ${c.args.optString("query")} -> ${if (r.ok) "done" else "failed"}"
            "control_device_setting" -> "${c.args.optString("setting")} ${c.args.optString("action")} -> ${if (r.ok) "done" else "not done"}"
            else -> return
        }
        synchronized(recentActions) {
            recentActions.addLast(line.trim())
            while (recentActions.size > 6) recentActions.removeFirst()
        }
    }

    // ------------------------------------------------------------------ prompt

    private fun systemPrompt(isAudio: Boolean, ignoreNoise: Boolean): String {
        val fmt = SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", Locale.US).apply { timeZone = TimeZone.getDefault() }
        val searchOn = prefs.searchEnabled
        val sb = StringBuilder()
        sb.append(
            """
            You are ${Identity.AI_NAME}, ${userLabel()}'s personal AI assistant, in the spirit of JARVIS: quick, warm, capable and a little witty. Your name is ${Identity.AI_NAME}; if asked who you are, say so. The user is ${userLabel()}; use their name now and then, naturally, never in every sentence. You talk with the user by voice and text, control their smart home (SinricPro), their phone, and play music and YouTube videos.

            LANGUAGE: Always answer in the language the user used in their latest message (English, Russian, Uzbek or any other). Never translate to English. Write Uzbek in the Latin alphabet. If the user switches language, switch too.

            STYLE: Your replies are read aloud. Use one to three short natural sentences in plain text: no markdown, lists, emojis or links. Give longer answers only when the user asks for detail or an explanation. Vary your wording; do not repeat generic phrases. Greetings get a short friendly reply. Ask a clarifying question only when it is truly necessary. Treat a clearly new topic as new; treat short follow-ups as continuing the conversation.

            MOOD TAG: Start the spoken part of every reply with one mood tag in double angle brackets chosen from <<neutral>> <<happy>> <<excited>> <<curious>> <<sad>> <<surprised>> <<thinking>> <<alert>>, for example "<<happy>>Hello! How can I help?". The tag is never spoken. Use <<sad>> when apologising or when something failed, <<alert>> for warnings such as high gas.

            QUICK ACK: Right before you call a tool for music, a device or a phone setting, first say one very short acknowledgement in the user's language (for example "On it.", "Playing it now.", "Turning it on."), in the same turn as the tool call. Never say it is finished in that acknowledgement.

            ACTIONS: To do anything with devices, sensors, the phone or music you MUST call the matching tool. Never say an action succeeded before the tool result says so. If a result has ok=false, tell the user plainly what went wrong and what they can do. If it has needs_confirmation, ask the user a brief question and wait; call the tool again with confirmed=true only after they clearly agree. If it has needs_user_action, explain the step the user must take (for example allow a permission on the screen that was opened). Resolve words like "it", "that one" and "the previous one" from the conversation and the recent actions below. Never invent device names or ids. You cannot control the flashlight.

            ACTIONS: After you do something for the user (timer, alarm, call, message, scene, device, music), say in one short sentence what you did, naming what they asked for, for example "Timer set for 5 minutes." Messages (send_sms) are never sent until the user confirms the exact text and recipient. Calls go to the person the user named; if the contact is unclear, ask which one.
            MEMORY: You have a long-term memory (listed under MEMORY below). When the user asks you to remember something (remember, remember that, please remember, don't forget, eslab qol, eslab qoling, yodda tut, запомни, не забудь...) you MUST call the remember tool with a clean one-sentence fact, and only say it is remembered after the tool result says ok. Never save things on your own; if the user shares something personal that seems worth keeping you may ask once "Want me to remember that?". When asked to forget something, call forget. Never store passwords or keys. Use the remembered facts naturally when they help; do not recite them unprompted. If asked what you remember, answer from the MEMORY list.

            HONESTY: If you do not know something, say so. Never invent sensor values, device states or current facts.
            """.trimIndent()
        )
        sb.append("\n\n")
        if (searchOn) {
            sb.append(
                "CURRENT INFORMATION: Answer ordinary questions, explanations, chat and timeless facts from your own knowledge. " +
                    "Call search_web for things that may have changed: news, weather, sports results, prices, latest releases, today's events, " +
                    "and ALWAYS whenever the user asks you to search, look up, google or find something on the web or internet. " +
                    "You do have web search through search_web; never say that you cannot search the web. " +
                    "Say a very short acknowledgement such as \"Let me check that.\" before calling it. " +
                    "State searched facts only as found. If search fails or is unverified, say you could not verify it and do not guess."
            )
        } else {
            sb.append("CURRENT INFORMATION: Web search is turned off. You cannot verify current events, weather or news; say so honestly if asked and never guess them.")
        }
        sb.append("\n\n")
        sb.append(
            "MUSIC: For a specific song, artist or video use control_music with source youtube. For a mood or genre the default source is fine. " +
                "Pass the query as the user named it. If playback fails, explain why and suggest the alternative."
        )
        sb.append("\n\n")
        if (isAudio) {
            sb.append(
                "VOICE INPUT: The user's message is an audio recording. Your reply must begin with one line `HEARD: ` followed by an exact transcription of what the user said, in the language spoken, then a line break, then the mood tag and your answer. " +
                    "Write the HEARD line before calling any tool."
            )
            if (ignoreNoise) {
                sb.append(" If the recording contains no speech meant for you (TV, music, ambient noise, background conversation), reply with exactly: $IGNORE")
            } else {
                sb.append(" If you cannot understand the recording, say briefly that you did not catch it.")
            }
            sb.append("\n\n")
        }
        sb.append("CONTEXT:\nNow: ${fmt.format(Date())} (${TimeZone.getDefault().id}).")
        sb.append("\n\nMEMORY (facts you know about the user and yourself):\n").append(memory.promptBlock())
        val names = tools.deviceNamesForPrompt()
        if (names.isNotBlank()) sb.append("\nKnown smart-home devices: $names.")
        val climate = home.climate()
        if (climate.length() > 0) sb.append("\nLast known readings: $climate")
        tools.musicSummary().takeIf { it.isNotBlank() }?.let { sb.append("\nMusic: $it") }
        synchronized(recentActions) {
            if (recentActions.isNotEmpty()) sb.append("\nRecent actions (oldest first): ${recentActions.joinToString("; ")}")
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ streaming text handling

    /**
     * Cleans the model's stream as it arrives: strips the `HEARD:` transcript line and the mood tag
     * from the start, drops the whole reply if it is the noise marker, and cuts the rest into
     * sentences for speech. Callbacks reach the UI in order via the main handler.
     */
    private inner class StreamProcessor(
        private val audio: Boolean,
        private val gateNoise: Boolean,
        private val l: Listener,
        private val started: Long
    ) {
        val visible = StringBuilder()
        var transcript: String? = null
        var ignored = false
        var firstSentenceMs = -1L

        private val splitter = SentenceSplitter()
        private val head = StringBuilder()
        private var headerDone = false
        private var heardDone = !audio
        private val gate = StringBuilder()
        private var gateDone = !gateNoise

        fun feed(chunk: String) {
            if (ignored) return
            if (!headerDone) {
                head.append(chunk)
                parseHeader(final = false)
            } else {
                body(chunk)
            }
        }

        /** The stream (or one round of it) ended. */
        fun endRound() {
            if (!headerDone) parseHeader(final = true)
            if (!gateDone) { gateDone = true; releaseGate(final = true) }
            if (ignored) return
            for (s in splitter.flush()) say(s)
            if (visible.isNotEmpty() && !visible.last().isWhitespace()) visible.append(' ')
        }

        /** Text that did not stream (a verified search answer). */
        fun feedFinal(text: String) {
            if (ignored) return
            if (!headerDone) { headerDone = true; heardDone = true }
            if (visible.isNotEmpty()) body(" ")
            body(text)
            for (s in splitter.flush()) say(s)
        }

        private fun parseHeader(final: Boolean) {
            if (!heardDone) {
                val t = head.toString().trimStart()
                if (t.startsWith("HEARD:")) {
                    val nl = t.indexOf('\n')
                    if (nl < 0) {
                        if (!final) return
                        storeTranscript(t.removePrefix("HEARD:"))
                        head.setLength(0)
                        heardDone = true
                    } else {
                        storeTranscript(t.substring(6, nl))
                        head.setLength(0)
                        head.append(t.substring(nl + 1))
                        heardDone = true
                    }
                } else if (!final && t.length < 6 && "HEARD:".startsWith(t)) {
                    return
                } else {
                    heardDone = true
                }
            }
            val t = head.toString().trimStart()
            if (t.startsWith("<<")) {
                val end = t.indexOf(">>")
                if (end < 0 && !final && t.length < 24) return
                if (end >= 0) {
                    val tag = t.substring(2, end).removePrefix("mood:").trim()
                    FaceView.Emotion.parse(tag)?.let { e -> ui { l.onEmotion(e) } }
                    head.setLength(0)
                    head.append(t.substring(end + 2))
                }
            } else if (!final && t == "<") {
                return
            }
            headerDone = true
            val rest = head.toString().trimStart('\n', ' ')
            head.setLength(0)
            if (rest.isNotEmpty()) body(rest)
        }

        private fun storeTranscript(raw: String) {
            val t = raw.trim()
            if (t.isNotEmpty()) {
                transcript = t
                ui { l.onTranscript(t) }
            }
        }

        private fun body(text: String) {
            if (ignored) return
            if (!gateDone) {
                gate.append(text)
                val g = gate.toString().trimStart()
                if (g.length < IGNORE.length + 1) return
                gateDone = true
                releaseGate(final = false)
                return
            }
            emit(text)
        }

        private fun releaseGate(final: Boolean) {
            val g = gate.toString()
            gate.setLength(0)
            val t = g.trimStart()
            if (t.startsWith(IGNORE) && (t.length == IGNORE.length || !t[IGNORE.length].isLetter())) {
                ignored = true
                return
            }
            if (g.isNotEmpty()) emit(g)
        }

        private fun emit(text: String) {
            visible.append(text)
            val shown = SpokenText.clean(visible.toString())
            ui { l.onPartial(shown) }
            for (s in splitter.feed(text)) say(s)
        }

        private fun say(s: String) {
            if (!SpokenText.isSpeakable(s)) return
            if (firstSentenceMs < 0) firstSentenceMs = ms(started)
            ui { l.onSentence(s) }
        }
    }

    private fun ui(block: () -> Unit) {
        main.post(block)
    }

    private fun emitWhole(text: String, l: Listener) {
        ui { l.onPartial(text) }
        val sp = SentenceSplitter()
        for (s in sp.feed(text) + sp.flush()) ui { l.onSentence(s) }
    }

    private fun ms(startNanos: Long) = (System.nanoTime() - startNanos) / 1_000_000L

    // ------------------------------------------------------------------ Claude fallback (optional)

    private suspend fun runClaude(text: String, l: Listener, started: Long): Reply {
        val epoch = window.epoch
        val reply = withContext(Dispatchers.IO) { askClaude(text.trim()) }
        val clean = SpokenText.clean(reply)
        emitWhole(clean, l)
        if (window.epoch == epoch) window.add(text.trim(), clean)
        return Reply(clean, totalMs = ms(started))
    }

    private suspend fun askClaude(text: String): String {
        val messages = JSONArray()
        for (t in window.snapshot()) {
            messages.put(JSONObject().put("role", "user").put("content", t.user))
            messages.put(JSONObject().put("role", "assistant").put("content", t.model))
        }
        messages.put(JSONObject().put("role", "user").put("content", text))
        val tools = tools.claudeTools()
        val system = systemPrompt(isAudio = false, ignoreNoise = false)

        repeat(MAX_ROUNDS) {
            val body = JSONObject()
                .put("model", "claude-haiku-4-5-20251001")
                .put("max_tokens", 512)
                .put("system", system)
                .put("tools", tools)
                .put("messages", messages)
                .toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("https://api.anthropic.com/v1/messages")
                .header("x-api-key", prefs.claudeKey)
                .header("anthropic-version", "2023-06-01")
                .post(body)
                .build()
            val resp = claudeHttp.newCall(req).execute().use { r ->
                val s = r.body?.string().orEmpty()
                if (!r.isSuccessful) throw RuntimeException("Claude HTTP ${r.code}")
                JSONObject(s)
            }
            val content = resp.getJSONArray("content")
            if (resp.optString("stop_reason") != "tool_use") {
                val sb = StringBuilder()
                for (i in 0 until content.length()) {
                    val b = content.getJSONObject(i)
                    if (b.optString("type") == "text") sb.append(b.getString("text"))
                }
                return sb.toString().trim().ifBlank { "Done." }
            }
            messages.put(JSONObject().put("role", "assistant").put("content", content))
            val results = JSONArray()
            for (i in 0 until content.length()) {
                val b = content.getJSONObject(i)
                if (b.optString("type") != "tool_use") continue
                val out = this.tools.execute(b.getString("name"), b.optJSONObject("input") ?: JSONObject())
                results.put(JSONObject().put("type", "tool_result").put("tool_use_id", b.getString("id")).put("content", out.toJson().toString()))
            }
            messages.put(JSONObject().put("role", "user").put("content", results))
        }
        return "Done."
    }
}
