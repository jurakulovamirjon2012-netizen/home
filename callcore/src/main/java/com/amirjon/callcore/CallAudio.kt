package com.amirjon.callcore

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/** Audio routing for an active call: communication mode, speaker / earpiece, audio focus. */
class CallAudio(ctx: Context) {
    private val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var savedMode = AudioManager.MODE_NORMAL
    private var active = false

    fun start(speaker: Boolean) {
        if (active) return
        active = true
        savedMode = am.mode
        if (Build.VERSION.SDK_INT >= 26) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                ).build()
            focusRequest = req
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        }
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        setSpeaker(speaker)
    }

    fun setSpeaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 31) {
            if (on) {
                val spk = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (spk != null) am.setCommunicationDevice(spk) else am.clearCommunicationDevice()
            } else {
                am.clearCommunicationDevice()   // back to the earpiece / headset
            }
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
        }
    }

    fun stop() {
        if (!active) return
        active = false
        try { setSpeaker(false) } catch (_: Exception) {}
        am.mode = savedMode
        if (Build.VERSION.SDK_INT >= 26) focusRequest?.let { am.abandonAudioFocusRequest(it) }
        else @Suppress("DEPRECATION") am.abandonAudioFocus(null)
        focusRequest = null
    }
}

/** The phone's ringtone + vibration for an incoming call. Respects silent / vibrate mode. */
class Ringer(ctx: Context) {
    private val app = ctx.applicationContext
    private var player: MediaPlayer? = null
    private var vibrating = false

    fun start() {
        stop()
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mode = am.ringerMode
        if (mode == AudioManager.RINGER_MODE_NORMAL) {
            try {
                val uri = RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_RINGTONE)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                    )
                    setDataSource(app, uri)
                    isLooping = true
                    prepare()
                    start()
                }
            } catch (e: Exception) {
                Log.w("Ringer", "ringtone failed: ${e.message}")
                player = null
            }
        }
        if (mode != AudioManager.RINGER_MODE_SILENT) vibrate()
    }

    private fun vibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) (app.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        else @Suppress("DEPRECATION") (app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)

    private fun vibrate() {
        val v = vibrator() ?: return
        val pattern = longArrayOf(0, 800, 600, 800, 1400)
        try {
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, 0))
            else @Suppress("DEPRECATION") v.vibrate(pattern, 0)
            vibrating = true
        } catch (_: Exception) {}
    }

    fun stop() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        if (vibrating) { try { vibrator()?.cancel() } catch (_: Exception) {}; vibrating = false }
    }
}

/** The "tuu… tuu…" the caller hears while the other phone rings. */
class Ringback {
    private var tone: ToneGenerator? = null
    fun start() {
        stop()
        tone = try { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70).also { it.startTone(ToneGenerator.TONE_SUP_RINGTONE) } } catch (_: Exception) { null }
    }
    fun stop() {
        try { tone?.stopTone(); tone?.release() } catch (_: Exception) {}
        tone = null
    }
}

/** Shared text-to-speech used for "say" and "alert" commands on either phone. */
class CallTts(ctx: Context) : TextToSpeech.OnInitListener {
    private val app = ctx.applicationContext
    private var ready = false
    private val queue = ArrayList<Pair<String, Boolean>>()
    private val tts = TextToSpeech(app, this)

    override fun onInit(status: Int) {
        ready = status == TextToSpeech.SUCCESS
        if (ready) { queue.forEach { speakNow(it.first, it.second) }; queue.clear() }
    }

    /** [loud] raises the media volume to the maximum first (alerts). */
    fun speak(text: String, loud: Boolean = false) {
        if (!ready) { queue += text to loud; return }
        speakNow(text, loud)
    }

    private fun speakNow(text: String, loud: Boolean) {
        if (loud) {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
        }
        val lang = when {
            text.any { it in '\u0400'..'\u04FF' } -> Locale("ru")
            else -> Locale.getDefault()
        }
        try { tts.language = lang } catch (_: Exception) {}
        tts.speak(text.take(TextToSpeech.getMaxSpeechInputLength() - 1), TextToSpeech.QUEUE_ADD, null, "call-" + System.nanoTime())
    }

    fun shutdown() { try { tts.stop(); tts.shutdown() } catch (_: Exception) {} }
}
