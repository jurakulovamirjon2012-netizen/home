package com.amirjon.smarthome

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

class UiSfx {

    var enabled: Boolean = true
    var masterVolume: Float = 0.55f

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var currentJob: Job? = null

    fun playTap() = playSweep(doubleArrayOf(1180.0), intArrayOf(22), 0.25f)
    fun playActivate() = playSweep(doubleArrayOf(440.0, 659.25, 987.77), intArrayOf(35, 40, 75), 0.30f)
    fun playListenStart() = playSweep(doubleArrayOf(587.33, 880.0), intArrayOf(40, 65), 0.28f)
    fun playListenStop() = playSweep(doubleArrayOf(783.99, 523.25), intArrayOf(38, 55), 0.24f)
    fun playThinking() = playSweep(doubleArrayOf(523.25, 659.25), intArrayOf(30, 45), 0.16f)

    fun playToggle(on: Boolean) {
        if (on) {
            playSweep(doubleArrayOf(523.25, 783.99, 1046.5), intArrayOf(32, 36, 65), 0.30f)
        } else {
            playSweep(doubleArrayOf(783.99, 523.25, 392.0), intArrayOf(32, 36, 65), 0.26f)
        }
    }

    fun playSuccess() = playSweep(doubleArrayOf(659.25, 987.77, 1318.5), intArrayOf(45, 50, 90), 0.28f)
    fun playError() = playSweep(doubleArrayOf(293.66, 220.0), intArrayOf(75, 130), 0.32f)

    private fun playSweep(freqs: DoubleArray, durationsMs: IntArray, gain: Float) {
        val vol = (masterVolume * gain).coerceIn(0f, 0.85f)
        if (!enabled || vol <= 0.005f) return

        currentJob?.cancel()
        currentJob = scope.launch {
            var track: AudioTrack? = null
            try {
                val sampleRate = 24000
                var totalSamples = 0
                for (d in durationsMs) totalSamples += (sampleRate * d) / 1000
                if (totalSamples <= 0) return@launch

                val pcm = ShortArray(totalSamples)
                var offset = 0
                for (idx in freqs.indices) {
                    val freq = freqs[idx]
                    val count = (sampleRate * durationsMs[idx]) / 1000
                    for (i in 0 until count) {
                        val t = i.toDouble() / sampleRate
                        val progress = i.toDouble() / count
                        val attack = (i / (sampleRate * 0.004)).coerceAtMost(1.0)
                        val decay = exp(-4.8 * progress)
                        val env = attack * decay
                        val wave = sin(2.0 * PI * freq * t) * 0.88 + sin(3.0 * PI * freq * t) * 0.12
                        val sample = (wave * env * vol * Short.MAX_VALUE).toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        pcm[offset + i] = sample.toShort()
                    }
                    offset += count
                }

                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val format = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()

                track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(durationsMs.sum().toLong() + 35L)
            } catch (_: Exception) {
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Exception) {}
            }
        }
    }

    fun release() {
        currentJob?.cancel()
        scope.cancel()
    }
}
