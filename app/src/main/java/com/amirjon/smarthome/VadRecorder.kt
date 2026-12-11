package com.amirjon.smarthome

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Silent microphone listener (no system beeps). It watches the mic level, starts recording when
 * you speak, stops after a short silence (default 700 ms, adjustable in Settings), and hands you
 * the recording as a WAV file. After one utterance it stops by itself; the activity starts it
 * again when the answer is done. All callbacks arrive on the main thread.
 *
 * Speed notes: audio is analysed in 50 ms chunks, the noise floor is learned from only the first
 * 150 ms (using the quietest chunk, so speaking immediately after the tap still works), and a
 * 400 ms pre-roll keeps the first syllable.
 */
class VadRecorder(private val cb: Callback) {

    interface Callback {
        fun onLevel(level: Float)
        fun onSpeechStart()
        fun onUtterance(wav: ByteArray)
        fun onTimeout()
        fun onError(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var session = 0
    @Volatile var active = false
        private set

    /** System.nanoTime() of the moment the speaker most likely stopped talking (for latency measurement). */
    @Volatile var lastSpeechEndNanos: Long = 0L
        private set

    /**
     * @param waitLimitMs give up if nobody speaks for that long (0 = listen forever)
     * @param endSilenceMs silence that ends an utterance
     * @param bargeIn listen while the assistant is speaking: uses the echo-cancelling mic source and
     *                needs clearly louder, longer speech so the assistant's own voice is not picked up
     */
    fun start(waitLimitMs: Long, endSilenceMs: Int = 700, bargeIn: Boolean = false) {
        stop()
        val mine = ++session
        active = true
        Thread { loop(mine, waitLimitMs, endSilenceMs.coerceIn(400, 2000), bargeIn) }.apply { isDaemon = true; start() }
    }

    fun stop() {
        session++
        active = false
    }

    private fun alive(mine: Int) = mine == session

    private fun loop(mine: Int, waitLimitMs: Long, endSilenceMs: Int, bargeIn: Boolean) {
        val rate = 16000
        val chunkMs = 50
        val chunk = rate * chunkMs / 1000                    // 800 samples
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val source = if (bargeIn) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.MIC
        var rec: AudioRecord? = null
        for (attempt in 0 until 5) {                         // mic may still be busy for a moment
            if (!alive(mine)) return
            val r = try {
                AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, max(minBuf, chunk * 2 * 8))
            } catch (e: Exception) { null }
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) { rec = r; break }
            r?.release()
            try { Thread.sleep(120) } catch (_: InterruptedException) {}
        }
        if (rec == null) {
            if (alive(mine)) { active = false; main.post { cb.onError("Microphone is busy or not allowed") } }
            return
        }

        try {
            rec.startRecording()
            val buf = ShortArray(chunk)
            val pre = ArrayDeque<ShortArray>()               // 400 ms before speech starts
            val speech = ByteArrayOutputStream()
            var noise = Float.MAX_VALUE
            var calib = 0
            var inSpeech = false
            var loudRun = 0
            var silentMs = 0
            var speechMs = 0
            var waitedMs = 0
            var smooth = 0f
            var tick = 0
            val needRun = if (bargeIn) 6 else 2

            while (alive(mine)) {
                val n = rec.read(buf, 0, chunk)
                if (n < 0) { main.post { cb.onError("Microphone read error") }; break }
                if (n == 0) continue
                var sum = 0.0
                for (i in 0 until n) sum += buf[i].toDouble() * buf[i]
                val rms = sqrt(sum / n).toFloat()

                if (calib < 3) {                              // first 150 ms: quietest chunk = noise floor
                    noise = minOf(noise, rms)
                    calib++
                    pre.addLast(buf.copyOf(n))
                    continue
                }
                if (calib == 3) { noise = noise.coerceIn(0f, 1200f); calib++ }

                val level = ((rms - noise) / 4000f).coerceIn(0f, 1f)
                smooth = smooth * 0.5f + level * 0.5f
                if (++tick % 2 == 0) {
                    val shown = smooth
                    if (alive(mine)) main.post { cb.onLevel(shown) }
                }

                val threshold = if (bargeIn) max(noise * 3.5f, 1800f) else max(noise * 2.5f, 500f)
                val loud = rms > threshold
                if (!inSpeech) {
                    if (!loud) noise = (noise * 0.95f + rms * 0.05f).coerceAtMost(1200f)
                    pre.addLast(buf.copyOf(n))
                    while (pre.size > 8) pre.removeFirst()
                    loudRun = if (loud) loudRun + 1 else 0
                    waitedMs += chunkMs
                    if (loudRun >= needRun) {
                        inSpeech = true
                        speechMs = 0
                        silentMs = 0
                        for (c in pre) { writeShorts(speech, c); speechMs += chunkMs }
                        pre.clear()
                        main.post { if (alive(mine)) cb.onSpeechStart() }
                    } else if (waitLimitMs > 0 && waitedMs >= waitLimitMs) {
                        if (alive(mine)) { active = false; main.post { cb.onTimeout() } }
                        break
                    }
                } else {
                    writeShorts(speech, buf.copyOf(n))
                    speechMs += chunkMs
                    if (loud) silentMs = 0 else silentMs += chunkMs
                    if (silentMs >= endSilenceMs || speechMs >= 20000) {
                        if (speechMs - silentMs >= 350) {
                            lastSpeechEndNanos = System.nanoTime() - silentMs * 1_000_000L
                            val wav = toWav(speech.toByteArray(), rate)
                            if (alive(mine)) {
                                active = false
                                main.post { cb.onLevel(0f); cb.onUtterance(wav) }
                            }
                            break
                        }
                        inSpeech = false                      // too short: a click or cough
                        speech.reset()
                        loudRun = 0
                        silentMs = 0
                    }
                }
            }
        } catch (e: Exception) {
            if (alive(mine)) { active = false; main.post { cb.onError("Microphone error") } }
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
        }
    }

    private fun writeShorts(out: ByteArrayOutputStream, s: ShortArray) {
        for (v in s) {
            out.write(v.toInt() and 0xFF)
            out.write((v.toInt() shr 8) and 0xFF)
        }
    }

    private fun toWav(pcm: ByteArray, rate: Int): ByteArray {
        val total = pcm.size + 36
        val h = ByteArrayOutputStream()
        fun int(v: Int) { for (i in 0..3) h.write((v shr (8 * i)) and 0xFF) }
        fun short(v: Int) { h.write(v and 0xFF); h.write((v shr 8) and 0xFF) }
        h.write("RIFF".toByteArray()); int(total)
        h.write("WAVE".toByteArray())
        h.write("fmt ".toByteArray()); int(16); short(1); short(1)
        int(rate); int(rate * 2); short(2); short(16)
        h.write("data".toByteArray()); int(pcm.size)
        h.write(pcm)
        return h.toByteArray()
    }
}
