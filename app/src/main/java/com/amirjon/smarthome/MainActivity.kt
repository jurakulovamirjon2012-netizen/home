package com.amirjon.smarthome

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.SpeechRecognizer
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.amirjon.smarthome.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The main screen. Two tabs: ASSISTANT (animated face, chat, in-app YouTube player, microphone) and
 * HOME (switches and gauges). This class wires the parts together; the thinking happens in
 * [Assistant], the doing in [ToolRegistry], the Home tab in [HomePanel].
 */
class MainActivity : AppCompatActivity(), PhoneHost, HomeActions, MusicController.Listener {

    private lateinit var b: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var sinric: SinricClient
    private lateinit var gemini: GeminiClient
    private lateinit var assistant: Assistant
    private lateinit var music: MusicController
    private lateinit var store: ConversationStore
    private lateinit var home: HomePanel
    private lateinit var speech: SpeechOut
    private lateinit var sfx: UiSfx
    private lateinit var recorder: VadRecorder
    private lateinit var voice: VoiceInput
    private val adapter = ChatAdapter()
    private val handler = Handler(Looper.getMainLooper())

    private var muted = false
    private val toolRows = HashMap<String, Int>()
    private var processing = false
    private var speaking = false
    private var userStopped = false
    private var turnFailed = false
    private var turnJob: Job? = null
    private var aiIndex = -1
    private var shownConversation = ""
    private var musicToolRunning = false
    private var fullscreen = false
    /** True from the moment a gas alert starts speaking until speech ends; barge-in must not cut it off. */
    private var gasAlertActive = false
    private var lastGasBubble = SensorLevels.Gas.UNKNOWN
    private var lastGasBubbleAt = 0L

    // ------------------------------------------------------------------ PhoneHost

    private var pendingPerm: CompletableDeferred<Boolean>? = null
    private val permMutex = Mutex()
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        pendingPerm?.complete(granted)
    }

    override val context: android.content.Context get() = this

    override suspend fun requestPermission(permission: String): Boolean {
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) return true
        return permMutex.withLock {
            withContext(Dispatchers.Main.immediate) {
                val d = CompletableDeferred<Boolean>()
                pendingPerm = d
                permLauncher.launch(permission)
                d.await()
            }
        }
    }

    override fun launch(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }

    // ------------------------------------------------------------------ HomeActions (delegates to the Home tab)

    override suspend fun setDevice(device: String, on: Boolean): String = home.setDevice(device, on)
    override fun status(): String = home.status()
    override fun climate(): JSONObject = home.climate()
    override fun onDeviceState(deviceId: String, on: Boolean?) = home.onDeviceState(deviceId, on)

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        val app = application as SmartHomeApp
        prefs = app.prefs
        music = app.music
        store = app.conversations
        sfx = UiSfx().apply { enabled = prefs.sfxEnabled; masterVolume = prefs.sfxVolume }
        sinric = SinricClient(prefs)
        gemini = GeminiClient(prefs)
        val tools = ToolRegistry(prefs, sinric, PhoneController(this), music, gemini, this, this, app.memory)
        assistant = Assistant(prefs, this, tools, gemini, app.memory)

        home = HomePanel(
            b, prefs, sinric, lifecycleScope,
            onGasAlert = { level, value -> onGasAlert(level, value) },
            onGasLevel = { level, value -> GasCaller.maybeCall(this, prefs, level, value) },
            onScene = { id -> runScenePhrase(id) }
        )
        home.bind()

        speech = SpeechOut(this, prefs, object : SpeechOut.Listener {
            override fun onSpeechStart() {
                speaking = true
                setMode(FaceView.Mode.SPEAKING)
                b.tvState.text = "Speaking"
                startBargeIn()
            }

            override fun onSpeechDone() = turnFinished()

            override fun onUnavailable(reason: String) {
                addError("Voice output unavailable: $reason")
            }
        })

        recorder = VadRecorder(recorderCallback)
        voice = VoiceInput(this, voiceCallback)

        b.rvChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        b.rvChat.adapter = adapter
        b.rvChat.itemAnimator = null
        loadConversation()
        b.root.post { askNameIfNeeded() }

        music.listener = this
        music.attachYoutube(b.ytPlayer)

        setupClicks()
        showTab(false)
        tickClock()
        applyFullscreen(prefs.fullscreen)
        setMode(FaceView.Mode.IDLE)
    }

    override fun onStart() {
        super.onStart()
        GasMonitor.uiVisible = true
        GasMonitorService.sync(this, prefs)
        // Android 13+ needs this permission for the gas alarm notification while the app is in the background.
        if (Build.VERSION.SDK_INT >= 33 && GasMonitorService.wanted(prefs)) {
            lifecycleScope.launch { requestPermission(Manifest.permission.POST_NOTIFICATIONS) }
        }
        b.ytPlayer.onHostResume()
        home.start()
        if (assistant.usesGemini) gemini.warmUp()
    }

    override fun onResume() {
        super.onResume()
        sfx.enabled = prefs.sfxEnabled
        sfx.masterVolume = prefs.sfxVolume
        speech.applySettings()
        if (store.current().id != shownConversation) loadConversation()
        home.onSettingsMayHaveChanged()
        home.refresh(userAction = false)
        applyFullscreen(fullscreen)
        wakeFails = 0
        armWake(900)
    }

    override fun onStop() {
        interrupt(silent = true)
        b.ytPlayer.onHostPause()
        music.hostStopped()
        home.stop()
        ReadingsStore.flush()
        GasMonitor.uiVisible = false
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        music.listener = null
        music.detachYoutube(b.ytPlayer)
        b.ytPlayer.release()
        speech.shutdown()
        recorder.stop()
        voice.stop()
        sfx.release()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && fullscreen) hideSystemBars()
    }

    // ------------------------------------------------------------------ UI wiring

    private fun setupClicks() {
        b.tabAssistant.setOnClickListener { sfx.playTap(); showTab(false) }
        b.tabHome.setOnClickListener { sfx.playTap(); showTab(true) }
        b.btnSettings.setOnClickListener { sfx.playTap(); startActivity(Intent(this, SettingsActivity::class.java)) }
        b.btnHistory.setOnClickListener { sfx.playTap(); startActivity(Intent(this, HistoryActivity::class.java)) }
        b.btnCalls.setOnClickListener { sfx.playTap(); startActivity(Intent(this, ContactsActivity::class.java)) }
        b.btnNewChat.setOnClickListener { sfx.playTap(); newConversation() }
        b.btnFullscreen.setOnClickListener { sfx.playTap(); applyFullscreen(!fullscreen) }
        b.btnMic.setOnClickListener { onMicClicked() }
        b.face.onTap = { onMicClicked() }
        b.btnSend.setOnClickListener { sendTyped() }
        b.etMessage.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false
        }
        b.btnMute.setOnClickListener { setMuted(!muted) }
        b.btnMusicPlay.setOnClickListener {
            lifecycleScope.launch { if (music.state().playing) music.pause() else music.resume() }
        }
        b.btnMusicNext.setOnClickListener { lifecycleScope.launch { music.next() } }
        b.btnMusicPrev.setOnClickListener { lifecycleScope.launch { music.previous() } }
        b.btnYtClose.setOnClickListener {
            sfx.playTap()
            // Cancels a request that is still searching or loading, then stops playback.
            if (processing) interrupt(silent = true)
            musicToolRunning = false
            lifecycleScope.launch { music.stop() }
            showLoading(null)
            showMusic(false)
        }
    }

    private fun showTab(homeTab: Boolean) {
        b.pageAssistant.visibility = if (homeTab) View.GONE else View.VISIBLE
        b.pageHome.visibility = if (homeTab) View.VISIBLE else View.GONE
        b.tabAssistant.setBackgroundResource(if (homeTab) R.drawable.bg_tab_off else R.drawable.bg_tab_on)
        b.tabHome.setBackgroundResource(if (homeTab) R.drawable.bg_tab_on else R.drawable.bg_tab_off)
        b.tabAssistant.setTextColor(getColor(if (homeTab) R.color.text_secondary else R.color.text_primary))
        b.tabHome.setTextColor(getColor(if (homeTab) R.color.text_primary else R.color.text_secondary))
        home.visible = homeTab
        if (homeTab) home.refresh(userAction = false)
    }

    private fun tickClock() {
        b.tvClock.text = SimpleDateFormat("EEE d MMM  HH:mm", Locale.getDefault()).format(Date())
        handler.postDelayed({ tickClock() }, 20_000L)
    }

    private fun applyFullscreen(fs: Boolean) {
        fullscreen = fs
        prefs.fullscreen = fs
        b.btnFullscreen.setImageResource(if (fs) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        if (fs) hideSystemBars() else {
            WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun hideSystemBars() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun setMode(m: FaceView.Mode) {
        b.face.mode = if (muted && m == FaceView.Mode.IDLE) FaceView.Mode.MUTED else m
    }

    // ------------------------------------------------------------------ conversation list

    /** First launch: asks what to call the user. The answer is kept in Settings and used in greetings and calls. */
    private fun askNameIfNeeded() {
        if (prefs.nameAsked || prefs.userName.isNotBlank()) return
        val input = android.widget.EditText(this).apply {
            hint = "Your name"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS or android.text.InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            setSingleLine()
            setPadding(48, 32, 48, 32)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Hi, I am ${Identity.AI_NAME}")
            .setMessage("What should I call you?")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("Continue") { _, _ ->
                val name = Identity.cleanName(input.text.toString())
                prefs.nameAsked = true
                if (name.isNotBlank()) {
                    prefs.userName = name
                    addAssistantNote("Nice to meet you, $name. Tap my face and speak, or type a message.")
                }
            }
            .setNegativeButton("Skip") { _, _ -> prefs.nameAsked = true }
            .show()
    }

    private fun addAssistantNote(text: String) {
        adapter.add(ChatMessage("assistant", text))
        scrollDown()
    }

    private fun loadConversation() {
        val conv = store.current()
        shownConversation = conv.id
        adapter.setAll(conv.messages)
        if (conv.messages.isEmpty()) {
            adapter.add(ChatMessage("assistant", "Hello${prefs.userName.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()}, I am ${Identity.AI_NAME}. Tap my face and speak, or type a message. I can run your home, your phone, play music and YouTube, and remember things when you ask."))
        }
        scrollDown()
        val turns = ArrayList<ConversationWindow.Turn>()
        var pendingUser: String? = null
        for (m in conv.messages) {
            when (m.role) {
                "user" -> pendingUser = m.text
                "assistant" -> { pendingUser?.let { turns += ConversationWindow.Turn(it, m.text) }; pendingUser = null }
            }
        }
        assistant.restore(turns)
    }

    private fun newConversation() {
        interrupt(silent = true)
        assistant.clearContext()
        store.startNew()
        loadConversation()
    }

    private fun scrollDown() {
        if (adapter.itemCount > 0) b.rvChat.scrollToPosition(adapter.itemCount - 1)
    }

    /** Shows a calm, actionable note. Technical wording (exceptions, HTTP codes) never reaches the screen. */
    private fun addError(text: String) {
        val clean = text.trim().ifBlank { FRIENDLY_GENERIC }
            .replace(Regex("(?i)exception|stack ?trace|http\\s*\\d{3}|nullpointer|java\\.|kotlin\\."), "issue")
        adapter.add(ChatMessage("error", clean))
        scrollDown()
    }

    private companion object {
        const val FRIENDLY_GENERIC = "That did not work this time. Please try again."
        const val FRIENDLY_VOICE = "I could not hear you just now. Tap the face and try again, or type your message."
    }

    // ------------------------------------------------------------------ listening

    private val recorderCallback = object : VadRecorder.Callback {
        override fun onLevel(level: Float) { b.face.level = level }

        override fun onSpeechStart() {
            if (speaking && !gasAlertActive) { bargeInInterrupt() }
            b.tvState.text = "Hearing you"
        }

        override fun onUtterance(wav: ByteArray) {
            sfx.playListenStop()
            runTurn(Assistant.Input.Audio(wav, ignoreNoise = prefs.handsFree))
        }

        override fun onTimeout() {
            if (!processing) endListeningIdle()
        }

        override fun onError(message: String) {
            addError(message)
            endListeningIdle()
            b.face.fail()
        }
    }

    private val voiceCallback = object : VoiceInput.Callback {
        override fun onLevel(level: Float) { b.face.level = level }
        override fun onPartial(text: String) { if (!wakeMode) b.tvState.text = "“$text”" }
        override fun onFinal(text: String) {
            if (wakeMode) {
                wakeMode = false
                val hit = WakeWord.detect(text)
                if (hit != null) fireWake(hit) else armWake(250)
                return
            }
            sfx.playListenStop()
            if (text.isNotBlank()) { runTurn(Assistant.Input.Text(text), showUser = true) } else endListeningIdle()
        }
        override fun onFail(code: Int) {
            val quiet = code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (wakeMode) {
                wakeMode = false
                if (quiet) { wakeFails = 0; armWake(250) } else { wakeFails++; armWake(1500) }
                return
            }
            if (!quiet && assistant.usesGemini) {
                // The phone recognizer is unavailable right now: listen with Gemini instead, silently.
                recorder.start(if (prefs.handsFree && !musicOpen()) 0L else 9000L, prefs.endSilenceMs, false)
                return
            }
            if (!quiet) addError(FRIENDLY_VOICE)
            endListeningIdle()
        }
    }

    private fun isListening() = recorder.active || voice.active

    // ------------------------------------------------------------------ wake word ("Ultron ...")

    private var wakeMode = false
    private var wakeFails = 0
    private var askedMicForWake = false

    /** Runs a scene through the normal instant-command path ("good night", "I'm leaving", ...). */
    private fun runScenePhrase(id: String) {
        if (processing) { Toast.makeText(this, "Still working on the last request", Toast.LENGTH_SHORT).show(); return }
        val phrase = when (id) { "night" -> "good night"; "away" -> "I'm leaving"; "home" -> "I'm home"; else -> "fresh air" }
        runTurn(Assistant.Input.Text(phrase), showUser = true)
    }

    /** Starts listening for the name shortly, if the wake word is on and nothing else is going on. */
    private fun armWake(delayMs: Long = 700) {
        if (!prefs.wakeWord) return
        handler.postDelayed({ startWake() }, delayMs)
    }

    private fun startWake() {
        if (!prefs.wakeWord || wakeMode || processing || speaking || isListening() || isFinishing || musicOpen()) return
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        if (!voice.available() || wakeFails >= 5) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (!askedMicForWake) { askedMicForWake = true; lifecycleScope.launch { if (requestPermission(Manifest.permission.RECORD_AUDIO)) armWake(300) } }
            return
        }
        wakeMode = true
        b.tvState.text = "Say \"Ultron\"..."
        voice.start(speechTag())
    }

    private fun fireWake(hit: WakeWord.Hit) {
        wakeMode = false
        wakeFails = 0
        voice.stop()
        sfx.playListenStart()
        if (hit.command.isNotBlank()) runTurn(Assistant.Input.Text(hit.command), showUser = true) else startListening()
    }

    private fun onMicClicked() {
        sfx.playTap()
        when {
            speaking || processing -> interrupt(silent = false)
            wakeMode -> { stopListening(); startListening() }
            isListening() -> { stopListening(); endListeningIdle() }
            else -> startListening()
        }
    }

    private fun startListening() {
        userStopped = false
        lifecycleScope.launch {
            if (!requestPermission(Manifest.permission.RECORD_AUDIO)) {
                Toast.makeText(this@MainActivity, "Microphone permission is needed for voice. You can still type.", Toast.LENGTH_LONG).show()
                return@launch
            }
            if (processing || speaking || isListening()) return@launch
            duck(true)
            setMode(FaceView.Mode.LISTENING)
            b.face.emotion = FaceView.Emotion.NEUTRAL
            b.tvState.text = "Listening"
            sfx.playListenStart()
            if (usePhoneRecognizer()) {
                voice.start(speechTag())                       // text arrives in ~1 s and goes through the instant-command path
            } else if (assistant.usesGemini) {
                recorder.start(if (prefs.handsFree && !musicOpen()) 0L else 9000L, prefs.endSilenceMs, false)
            } else {
                addError(FRIENDLY_VOICE)
                endListeningIdle()
            }
        }
    }

    /** Phone recognizer = instant and never hits an AI model; Gemini audio is used for Uzbek or as a fallback. */
    private fun usePhoneRecognizer(): Boolean {
        if (!voice.available()) return false
        return when (prefs.voiceEngine) {
            "gemini" -> !assistant.usesGemini
            "phone" -> true
            else -> !assistant.usesGemini || !prefs.voiceLang.startsWith("uz")
        }
    }

    private fun stopListening() {
        wakeMode = false
        recorder.stop()
        voice.stop()
    }

    private fun endListeningIdle() {
        stopListening()
        duck(false)
        setMode(FaceView.Mode.IDLE)
        b.tvState.text = if (muted) "Voice replies muted" else "Tap the face to talk"
        armWake()
    }

    private fun speechTag(): String = when (val f = prefs.voiceLang) {
        "", "auto" -> Locale.getDefault().toLanguageTag()
        "uz-TR" -> "uz-UZ"
        else -> f
    }

    private fun startBargeIn() {
        if (prefs.voiceBargeIn && !gasAlertActive && assistant.usesGemini && !recorder.active) {
            recorder.start(0L, prefs.endSilenceMs, true)
        }
    }

    /** The user started talking over the assistant: stop its speech and the rest of its answer. */
    private fun bargeInInterrupt() {
        speech.stop()
        turnJob?.cancel()
        speaking = false
        processing = false
        userStopped = false
        setMode(FaceView.Mode.LISTENING)
    }

    private fun duck(on: Boolean) {
        music.assistantBusy(on)               // the player is resumed if the microphone makes Android pause it
        if (prefs.musicVolumeDuck) music.duck(on)   // and the music is only lowered, never stopped
    }

    /** While a music session is open the wake word and hands-free listening are off: tap the mic to talk. */
    private fun musicOpen() = music.state().source != null

    // ------------------------------------------------------------------ turns

    private fun sendTyped() {
        val t = b.etMessage.text.toString().trim()
        if (t.isEmpty()) return
        if (processing) { Toast.makeText(this, "Still working on the last request", Toast.LENGTH_SHORT).show(); return }
        b.etMessage.setText("")
        runTurn(Assistant.Input.Text(t), showUser = true)
    }

    private fun runTurn(input: Assistant.Input, showUser: Boolean = false) {
        if (processing) return
        processing = true
        turnFailed = false
        userStopped = false
        aiIndex = -1
        stopListening()
        duck(true)
        setMode(FaceView.Mode.THINKING)
        b.face.emotion = FaceView.Emotion.THINKING
        b.tvState.text = "Thinking"
        speech.begin()
        if (showUser && input is Assistant.Input.Text) addUser(input.text)

        turnJob = lifecycleScope.launch {
            val reply = try {
                assistant.converse(input, listener)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Assistant.Reply("", error = FRIENDLY_GENERIC)
            }
            // Let the callbacks that were posted by the assistant run first.
            handler.post { completeTurn(reply) }
        }
    }

    private fun addUser(text: String) {
        adapter.add(ChatMessage("user", text))
        store.append(ChatMessage("user", text))
        scrollDown()
    }

    private val listener = object : Assistant.Listener {
        override fun onTranscript(text: String) = addUser(text)

        override fun onEmotion(emotion: FaceView.Emotion) { b.face.emotion = emotion }

        override fun onPartial(text: String) {
            if (text.isBlank()) return
            val m = ChatMessage("assistant", text)
            if (aiIndex < 0) aiIndex = adapter.add(m) else adapter.replace(aiIndex, m)
            scrollDown()
        }

        override fun onSentence(sentence: String) {
            if (!muted) speech.speak(sentence)
        }

        override fun onToolStart(name: String, args: JSONObject) {
            // Live activity line under the conversation: shows the tool is really running.
            toolRows[name] = adapter.add(ChatMessage("tool_run", ToolLabels.running(name, args)))
            scrollDown()
            setMode(FaceView.Mode.EXECUTING)
            b.tvState.text = when (name) {
                "control_sinric_device" -> "Controlling device"
                "get_status" -> "Reading sensors"
                "set_volume" -> "Adjusting volume"
                "control_device_setting" -> "Changing phone setting"
                "control_music" -> "Starting music"
                "get_phone_status" -> "Checking phone"
                "search_web" -> "Searching the web"
                else -> "Working"
            }
            if (name == "control_music") {
                musicToolRunning = true
                val act = args.optString("action", "play")
                val src = args.optString("source").ifBlank { prefs.musicSource }
                if ((act.isBlank() || act == "play") && src == "youtube") { showMusic(true, player = true); showLoading(ToolLabels.running(name, args)) }
            }
        }

        override fun onToolDone(name: String, result: ToolResult) {
            if (name == "control_music") { musicToolRunning = false; showLoading(null); updateMusic(music.state()) }
            val row = toolRows.remove(name)
            val done = ChatMessage(if (result.ok) "tool_ok" else "tool_fail", ToolLabels.finished(name, result))
            if (row != null) adapter.replace(row, done) else adapter.add(done)
            scrollDown()
            if (!result.ok && !result.needsConfirmation) { turnFailed = true; b.face.emotion = FaceView.Emotion.SAD; sfx.playError() }
            else if (result.ok) sfx.playSuccess()
            setMode(FaceView.Mode.THINKING)
            b.tvState.text = "Thinking"
        }
    }

    private fun completeTurn(reply: Assistant.Reply) {
        if (!processing) return   // the turn was interrupted (e.g. by a gas alarm) after its result was already queued
        when {
            reply.busy -> Toast.makeText(this, "Still working on the last request", Toast.LENGTH_SHORT).show()
            reply.ignored -> { /* background noise in hands-free mode */ }
            else -> {
                if (reply.text.isNotBlank()) {
                    val final = ChatMessage("assistant", reply.text, sources = reply.sources)
                    if (aiIndex >= 0) adapter.replace(aiIndex, final) else adapter.add(final)
                    store.append(final)
                    scrollDown()
                }
                reply.error?.let {
                    addError(it)
                    turnFailed = true
                    b.face.emotion = FaceView.Emotion.SAD
                    sfx.playError()
                }
            }
        }
        if (reply.error != null && reply.text.isBlank()) b.face.fail()
        if (muted || reply.busy) {
            speech.stop()
            if (!reply.busy) turnFinished()
        } else {
            speech.end() // calls turnFinished() through onSpeechDone when everything has been spoken
        }
    }

    private fun turnFinished() {
        for ((_, row) in toolRows) adapter.replace(row, ChatMessage("tool_fail", "Stopped before it finished."))
        toolRows.clear()
        val hadProblem = turnFailed
        gasAlertActive = false
        speaking = false
        processing = false
        recorder.stop()
        duck(false)
        setMode(FaceView.Mode.IDLE)
        b.tvState.text = if (muted) "Voice replies muted" else "Tap the face to talk"
        handler.postDelayed({ if (!processing && !isListening()) b.face.emotion = FaceView.Emotion.NEUTRAL }, 3000)
        if (prefs.handsFree && !userStopped && !hadProblem && !musicOpen()) {
            handler.postDelayed({ if (!processing && !speaking && !isListening() && !isFinishing) startListening() }, 450)
        } else {
            armWake(900)
        }
    }

    /** Stops everything in progress (button press, leaving the screen, new conversation). */
    private fun interrupt(silent: Boolean) {
        userStopped = true
        gasAlertActive = false
        turnJob?.cancel()
        speech.stop()
        stopListening()
        speaking = false
        processing = false
        duck(false)
        setMode(FaceView.Mode.IDLE)
        b.tvState.text = if (muted) "Voice replies muted" else "Tap the face to talk"
        if (!silent) sfx.playListenStop()
    }

    private fun setMuted(m: Boolean) {
        muted = m
        sfx.playToggle(!m)
        b.btnMute.setImageResource(if (m) R.drawable.ic_volume_off else R.drawable.ic_volume_on)
        b.btnMute.imageTintList = android.content.res.ColorStateList.valueOf(getColor(if (m) R.color.status_err else R.color.text_secondary))
        if (m) {
            speech.stop()
            if (speaking) {
                speaking = false
                if (turnJob?.isActive != true) turnFinished()
            }
        }
        setMode(if (processing) b.face.mode else FaceView.Mode.IDLE)
        if (!processing) b.tvState.text = if (m) "Voice replies muted" else "Tap the face to talk"
    }

    // ------------------------------------------------------------------ music panel

    override fun onMusicState(state: MusicController.State) {
        runOnUiThread { updateMusic(state) }
    }

    override fun onMusicStage(text: String) {
        runOnUiThread { showLoading(text.ifBlank { null }) }
    }

    /** Dark overlay with a spinner and a status line on top of the video while it is starting. */
    private fun showLoading(text: String?) {
        b.ytLoading.visibility = if (text != null && b.ytPlayer.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        if (text != null) b.tvLoadStatus.text = text
    }

    private fun showMusic(show: Boolean, player: Boolean = false) {
        b.musicPanel.visibility = if (show) View.VISIBLE else View.GONE
        if (show) b.ytPlayer.visibility = if (player) View.VISIBLE else View.GONE
    }

    private fun updateMusic(s: MusicController.State) {
        if (s.source != null && wakeMode) { stopListening(); b.tvState.text = "Tap the mic to talk" }
        if (s.source == null) armWake(1200)
        if (s.source == null) {
            if (!musicToolRunning) showMusic(false)
            return
        }
        showMusic(true, player = s.source == MusicController.Source.YOUTUBE)
        b.tvNow.text = s.title.ifBlank { "Playing" } + if (s.subtitle.isNotBlank()) " - ${s.subtitle}" else ""
        b.btnMusicPlay.setImageResource(if (s.playing) R.drawable.ic_pause else R.drawable.ic_play)
        if (s.error != null) b.tvNow.text = s.error
    }

    // ------------------------------------------------------------------ gas alert

    /** Language of the alert sentence: the forced voice language, else the phone language. */
    private fun alertLanguage(): String = when (val f = prefs.voiceLang) {
        "", "auto" -> Locale.getDefault().language
        else -> f
    }

    /**
     * Announces a gas alert. Returns true when it was delivered, false when the assistant is busy and
     * the caller should try again shortly (a warning never talks over the assistant).
     * DANGER always gets through: it cuts off whatever the assistant is doing and ignores "mute".
     * (With the "Speak gas warnings" setting off, or a warning while muted, only the sound, face and banner react.)
     */
    private fun onGasAlert(level: SensorLevels.Gas, value: Double?): Boolean {
        val danger = level == SensorLevels.Gas.DANGER
        val speak = prefs.gasAlertSpoken && (danger || !muted)   // a warning respects mute, DANGER does not
        var resumeListening = true
        if (speak) {
            if (!danger && (processing || speaking)) return false
            // Keep hands-free going afterwards only if it was in use (or the user had not stopped it).
            resumeListening = !userStopped || processing || speaking || isListening()
            if (danger && (processing || speaking)) interrupt(silent = true)
            else if (isListening()) stopListening()
        }
        sfx.playError()
        b.face.emotion = FaceView.Emotion.ALERT
        if (!speak) return true
        val msg = GasAlertText.message(alertLanguage(), level, value)
        val now = System.currentTimeMillis()
        if (level != lastGasBubble || now - lastGasBubbleAt >= 5 * 60_000L) {   // one bubble per level, not one per repeat
            lastGasBubble = level
            lastGasBubbleAt = now
            adapter.add(ChatMessage("assistant", msg))
            scrollDown()
        }
        if (resumeListening) userStopped = false
        turnFailed = false
        gasAlertActive = true
        speech.begin()
        speech.speak(msg)
        speech.end()
        return true
    }

}
