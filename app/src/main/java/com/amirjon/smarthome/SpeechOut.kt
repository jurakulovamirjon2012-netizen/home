package com.amirjon.smarthome

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Sentence-by-sentence speech output on top of Android TextToSpeech.
 *
 *  - Sentences are queued as they stream in from Gemini; the engine synthesizes the next queued
 *    sentence while the current one is still playing, so there is no gap between sentences.
 *  - The voice follows the language of each sentence (English, Russian, Turkish, Uzbek, ...) unless
 *    the user forced one language in Settings. Uzbek uses the Turkish voice with respelling (the V7
 *    approach) when the device has no Uzbek voice.
 *  - Audio focus is requested only while speaking, so music ducks and then recovers.
 *
 * Everything runs on the main thread; engine callbacks are marshalled onto it.
 */
class SpeechOut(
    context: Context,
    private val prefs: Prefs,
    private val listener: Listener
) {
    interface Listener {
        /** The first sentence of an answer has begun playing. */
        fun onSpeechStart()

        /** Everything queued has been spoken (or skipped) and no more is coming. */
        fun onSpeechDone()

        /** Speech is not possible (no engine / no voice). Text is still shown. */
        fun onUnavailable(reason: String)
    }

    private data class Plan(val key: String, val locale: Locale, val respellUzbek: Boolean)
    private class Item(val text: String, val plan: Plan)

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var initFailed = false
    private var unavailableReported = false

    private val queue = ArrayDeque<Item>()
    private var inFlight = 0
    private var engineKey: String? = null
    private var generation = 0
    private var counter = 0
    private var inputClosed = true
    private var startedThisAnswer = false
    private var doneNotified = true
    private var stickyLang: String? = null
    private var watchdog: Runnable? = null
    private var focusRequest: AudioFocusRequest? = null
    private var hasFocus = false
    private val plans = HashMap<String, Plan?>()

    val isSpeaking: Boolean get() = inFlight > 0 || queue.isNotEmpty()

    init {
        tts = TextToSpeech(app) { status ->
            main.post {
                if (status == TextToSpeech.SUCCESS) {
                    ready = true
                    val engine = tts
                    engine?.setOnUtteranceProgressListener(progress)
                    applySettings()
                    pump()
                } else {
                    initFailed = true
                    reportUnavailable("No text-to-speech engine is available on this device.")
                    checkDone()
                }
            }
        }
    }

    // ------------------------------------------------------------------ public API

    /** Call when a new answer begins: drops anything still being spoken from the last one. */
    fun begin() {
        stopInternal()
        inputClosed = false
        startedThisAnswer = false
        doneNotified = false
        stickyLang = null
    }

    fun speak(sentence: String) {
        if (doneNotified) return
        val clean = SpokenText.forSpeech(sentence)
        if (!SpokenText.isSpeakable(clean)) return
        if (initFailed) return
        val plan = planFor(clean) ?: return
        val text = if (plan.respellUzbek) UzbekTts.forTurkishVoice(clean) else clean
        queue.addLast(Item(text, plan))
        pump()
    }

    /** No more sentences will arrive for this answer. */
    fun end() {
        inputClosed = true
        checkDone()
    }

    /** Hard stop (user interrupted, muted, or leaving). Does not call [Listener.onSpeechDone]. */
    fun stop() {
        stopInternal()
        inputClosed = true
        doneNotified = true
    }

    fun applySettings() {
        val engine = tts ?: return
        if (!ready) return
        engine.setSpeechRate(prefs.speechSpeed)
        engine.setPitch(0.98f)
        val usage = if (Build.VERSION.SDK_INT >= 26) AudioAttributes.USAGE_ASSISTANT else AudioAttributes.USAGE_MEDIA
        engine.setAudioAttributes(
            AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        plans.clear()      // voice availability may have changed
        engineKey = null
    }

    fun shutdown() {
        stop()
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ready = false
    }

    // ------------------------------------------------------------------ voice selection

    private fun systemLang(): String = Locale.getDefault().language.ifBlank { "en" }

    private fun planFor(sentence: String): Plan? {
        val code: String = if (!prefs.autoVoiceLanguage) {
            when (val f = prefs.voiceLang) {
                "uz-TR" -> "uz-tr"
                else -> f
            }
        } else {
            val d = LangDetect.detect(sentence)
            val lang = when {
                d.lang == null -> stickyLang ?: systemLang()
                d.words < 3 && stickyLang != null && d.lang != stickyLang -> stickyLang!!
                else -> d.lang
            }
            stickyLang = lang
            lang
        }
        return plans.getOrPut(code) { buildPlan(code) }
    }

    private fun buildPlan(code: String): Plan? {
        val engine = tts ?: return null
        fun ok(l: Locale): Boolean {
            val r = engine.isLanguageAvailable(l)
            return r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        }
        val candidates: List<Plan> = when (code) {
            "uz-tr" -> listOf(Plan("uz-tr", Locale.forLanguageTag("tr-TR"), true))
            "uz", "uz-UZ" -> listOf(
                Plan("uz", Locale.forLanguageTag("uz-UZ"), false),
                Plan("uz-tr", Locale.forLanguageTag("tr-TR"), true)
            )
            "en" -> listOf(Plan("en", Locale.US, false))
            else -> listOf(Plan(code, Locale.forLanguageTag(code), false))
        }
        candidates.firstOrNull { ok(it.locale) }?.let { return it }
        // Last resorts: English, then the system language.
        if (ok(Locale.US)) return Plan("en", Locale.US, false)
        if (ok(Locale.getDefault())) return Plan("sys", Locale.getDefault(), false)
        reportUnavailable("No installed text-to-speech voice can read this language.")
        return null
    }

    // ------------------------------------------------------------------ playback queue

    private fun pump() {
        val engine = tts ?: return
        if (!ready) return
        while (queue.isNotEmpty()) {
            val head = queue.first()
            // Same voice as what is already queued in the engine: queue immediately (gapless).
            // Different voice: wait until earlier audio finishes, because the voice is engine-wide.
            if (inFlight > 0 && head.plan.key != engineKey) break
            queue.removeFirst()
            if (engineKey != head.plan.key) {
                val r = engine.setLanguage(head.plan.locale)
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    reportUnavailable("The text-to-speech voice for this language is not installed.")
                    continue
                }
                engineKey = head.plan.key
            }
            speakNow(engine, head.text)
        }
        checkDone()
    }

    private fun speakNow(engine: TextToSpeech, text: String) {
        requestFocus()
        val id = "u${generation}_${counter++}"
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, prefs.speechVolume)
        }
        val res = engine.speak(text, TextToSpeech.QUEUE_ADD, params, id)
        if (res == TextToSpeech.ERROR) {
            reportUnavailable("The text-to-speech engine failed to speak.")
            return
        }
        inFlight++
        armWatchdog(text)
    }

    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            main.post {
                if (!current(utteranceId)) return@post
                if (!startedThisAnswer) {
                    startedThisAnswer = true
                    listener.onSpeechStart()
                }
            }
        }

        override fun onDone(utteranceId: String?) = finished(utteranceId)

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = finished(utteranceId)

        override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId)
    }

    private fun current(id: String?): Boolean = id != null && id.startsWith("u${generation}_")

    private fun finished(id: String?) {
        main.post {
            if (!current(id)) return@post
            inFlight = (inFlight - 1).coerceAtLeast(0)
            cancelWatchdog()
            if (inFlight > 0) armWatchdog("")
            pump()
        }
    }

    private fun checkDone() {
        if (doneNotified) return
        if (inputClosed && queue.isEmpty() && inFlight == 0) {
            doneNotified = true
            cancelWatchdog()
            abandonFocus()
            listener.onSpeechDone()
        }
    }

    private fun stopInternal() {
        generation++
        queue.clear()
        inFlight = 0
        engineKey = engineKey   // the engine keeps its last language; plans compare against it
        cancelWatchdog()
        try { tts?.stop() } catch (_: Exception) {}
        abandonFocus()
    }

    private fun reportUnavailable(reason: String) {
        if (unavailableReported) return
        unavailableReported = true
        listener.onUnavailable(reason)
    }

    // ------------------------------------------------------------------ watchdog

    private fun armWatchdog(text: String) {
        cancelWatchdog()
        val est = ((text.length * 90L) / prefs.speechSpeed.coerceAtLeast(0.5f)).toLong() + 6000L
        val w = Runnable {
            // The engine never reported completion: skip ahead instead of hanging the assistant.
            inFlight = 0
            try { tts?.stop() } catch (_: Exception) {}
            engineKey = null
            pump()
        }
        watchdog = w
        main.postDelayed(w, est.coerceAtMost(30_000L))
    }

    private fun cancelWatchdog() {
        watchdog?.let { main.removeCallbacks(it) }
        watchdog = null
    }

    // ------------------------------------------------------------------ audio focus

    private val audio: AudioManager get() = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun requestFocus() {
        if (hasFocus) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                    )
                    .build()
                focusRequest = req
                audio.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
            hasFocus = true
        } catch (_: Exception) {
        }
    }

    private fun abandonFocus() {
        if (!hasFocus) return
        hasFocus = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audio.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audio.abandonAudioFocus(null)
            }
        } catch (_: Exception) {
        }
    }
}
