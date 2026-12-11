package com.amirjon.smarthome

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * The assistant's face: an arc-reactor style core with animated eyes and mouth.
 *
 *  - [mode] is what the assistant is doing (idle, listening, thinking, speaking, executing, error...).
 *  - [emotion] is how it feels about it (happy, curious, sad, surprised, ...). The model picks the
 *    emotion for each reply; tool results and errors can set it too.
 *
 * Everything eases smoothly between expressions. Eyes blink on their own and the gaze wanders
 * while idle, scans while thinking or executing, and locks on you while listening.
 */
class FaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { IDLE, LISTENING, THINKING, SPEAKING, EXECUTING, HAPPY, ERROR, SLEEP, MUTED }

    enum class Emotion {
        NEUTRAL, HAPPY, EXCITED, CURIOUS, SAD, SURPRISED, THINKING, ALERT;

        companion object {
            fun parse(s: String?): Emotion? = when (s?.trim()?.lowercase()) {
                "neutral", "calm" -> NEUTRAL
                "happy", "glad", "pleased", "warm" -> HAPPY
                "excited", "joy", "enthusiastic", "playful" -> EXCITED
                "curious", "interested", "puzzled" -> CURIOUS
                "sad", "sorry", "apologetic", "concerned" -> SAD
                "surprised", "amazed", "wow" -> SURPRISED
                "thinking", "pondering" -> THINKING
                "alert", "warning", "serious", "urgent" -> ALERT
                else -> null
            }
        }
    }

    var mode: Mode = Mode.IDLE
        set(v) {
            if (field != v) {
                field = v
                modeTime = 0f
            }
        }

    var emotion: Emotion = Emotion.NEUTRAL

    /** Microphone level 0..1 (drives the ring while listening). */
    var level = 0f
    var onTap: (() -> Unit)? = null

    fun celebrate() { if (mode != Mode.MUTED) mode = Mode.HAPPY }
    fun fail() { if (mode != Mode.MUTED) mode = Mode.ERROR }

    // ------------------------------------------------------------------ animation state

    private var time = 0f
    private var modeTime = 0f
    private var lastNanos = 0L

    private val rgb = floatArrayOf(0f, 229f, 255f)
    private var smoothLevel = 0f
    private var spin = 18f
    private var rotOuter = 0f
    private var rotInner = 0f
    private var waveAmt = 0.12f
    private var pulse = 1f

    // current (animated) expression values
    private var eOpen = 1f
    private var eArc = 0f
    private var eTilt = 0f
    private var eSize = 1f
    private var eAsym = 0f
    private var mCurve = 0.25f
    private var mOpen = 0f
    private var gazeX = 0f
    private var gazeY = 0f
    private var shake = 0f

    // blinking and wandering gaze
    private var blinkIn = 2.5f
    private var blinkT = -1f
    private var gazeTargetX = 0f
    private var gazeTargetY = 0f
    private var gazeIn = 1.5f

    private var downX = 0f
    private var downY = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()

    init {
        contentDescription = "SmartHome Pro assistant face"
        isClickable = true
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val dt = min(0.05f, (now - lastNanos) / 1e9f)
            lastNanos = now
            if (isShown) {
                step(dt)
                invalidate()
            }
            postOnAnimation(this)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastNanos = System.nanoTime()
        postOnAnimation(tick)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    private fun approach(cur: Float, target: Float, k: Float, dt: Float) =
        cur + (target - cur) * (1f - exp(-k * dt))

    // ------------------------------------------------------------------ expression targets

    private class Target {
        var open = 1f
        var arc = 0f
        var tilt = 0f
        var size = 1f
        var asym = 0f
        var curve = 0.25f
        var mouthOpen = 0f
        var color = floatArrayOf(0f, 229f, 255f)
    }

    private val cCyan = floatArrayOf(0f, 229f, 255f)
    private val cGreen = floatArrayOf(16f, 200f, 140f)
    private val cMint = floatArrayOf(52f, 230f, 170f)
    private val cBlue = floatArrayOf(79f, 140f, 255f)
    private val cSky = floatArrayOf(56f, 189f, 248f)
    private val cViolet = floatArrayOf(167f, 139f, 250f)
    private val cAmber = floatArrayOf(251f, 191f, 36f)
    private val cRed = floatArrayOf(239f, 68f, 68f)
    private val cSteel = floatArrayOf(110f, 150f, 210f)
    private val cSleep = floatArrayOf(71f, 85f, 105f)

    private fun applyEmotion(t: Target, e: Emotion) {
        when (e) {
            Emotion.NEUTRAL -> { t.open = 1f; t.curve = 0.25f; t.color = cCyan }
            Emotion.HAPPY -> { t.open = 0.9f; t.arc = 1f; t.curve = 1f; t.color = cMint }
            Emotion.EXCITED -> { t.open = 1.1f; t.arc = 0.55f; t.size = 1.12f; t.curve = 1f; t.mouthOpen = 0.35f; t.color = cMint }
            Emotion.CURIOUS -> { t.open = 1f; t.tilt = -0.2f; t.asym = 0.18f; t.curve = 0.05f; t.color = cSky }
            Emotion.SAD -> { t.open = 0.7f; t.tilt = 0.85f; t.size = 0.95f; t.curve = -0.85f; t.color = cSteel }
            Emotion.SURPRISED -> { t.open = 1.2f; t.size = 1.15f; t.curve = 0f; t.mouthOpen = 0.55f; t.color = cViolet }
            Emotion.THINKING -> { t.open = 0.8f; t.asym = 0.1f; t.curve = 0f; t.color = cBlue }
            Emotion.ALERT -> { t.open = 0.65f; t.tilt = -0.85f; t.curve = -0.1f; t.color = cRed }
        }
    }

    private fun target(): Target {
        val t = Target()
        when (mode) {
            Mode.IDLE, Mode.SPEAKING -> applyEmotion(t, emotion)
            Mode.HAPPY -> applyEmotion(t, Emotion.HAPPY)
            Mode.LISTENING -> { t.open = 1.15f; t.size = 1.06f; t.curve = 0.2f; t.color = cGreen }
            Mode.THINKING -> { applyEmotion(t, Emotion.THINKING) }
            Mode.EXECUTING -> { t.open = 0.7f; t.tilt = -0.3f; t.curve = 0.1f; t.color = cAmber }
            Mode.ERROR -> { applyEmotion(t, Emotion.ALERT) }
            Mode.SLEEP -> { t.open = 0.06f; t.curve = 0.1f; t.color = cSleep }
            Mode.MUTED -> { t.open = 0.06f; t.curve = -0.05f; t.color = cSleep }
        }
        return t
    }

    private fun step(dt: Float) {
        time += dt
        modeTime += dt
        if (mode == Mode.HAPPY && modeTime > 1.5f) mode = Mode.IDLE
        if (mode == Mode.ERROR && modeTime > 2.4f) mode = Mode.IDLE

        smoothLevel = approach(smoothLevel, level, 16f, dt)

        val t = target()
        val speaking = mode == Mode.SPEAKING
        val synth = if (speaking) abs(sin(time * 9.2f) * cos(time * 5.1f + 0.7f)) else 0f
        if (speaking) t.mouthOpen = maxOf(t.mouthOpen, 0.12f + 0.88f * synth)

        // ---- ring motion
        val targetSpin: Float
        val targetWave: Float
        val targetPulse: Float
        when (mode) {
            Mode.IDLE -> { targetSpin = 18f; targetWave = 0.12f; targetPulse = 1f + 0.02f * sin(time * 2.2f) }
            Mode.LISTENING -> { targetSpin = 42f; targetWave = 0.3f + 0.7f * smoothLevel; targetPulse = 1.02f + 0.08f * smoothLevel }
            Mode.THINKING -> { targetSpin = 135f; targetWave = 0.4f; targetPulse = 1f + 0.03f * sin(time * 7f) }
            Mode.SPEAKING -> { targetSpin = 55f; targetWave = 0.25f + 0.75f * synth; targetPulse = 1.01f + 0.06f * synth }
            Mode.EXECUTING -> { targetSpin = 210f; targetWave = 0.35f; targetPulse = 1f + 0.03f * sin(time * 10f) }
            Mode.HAPPY -> { targetSpin = 65f; targetWave = 0.5f; targetPulse = 1.05f }
            Mode.ERROR -> { targetSpin = -45f; targetWave = 0.25f; targetPulse = 1f + 0.03f * sin(time * 24f) }
            Mode.SLEEP, Mode.MUTED -> { targetSpin = 4f; targetWave = 0f; targetPulse = 0.96f }
        }
        for (i in 0..2) rgb[i] = approach(rgb[i], t.color[i], 7f, dt)
        spin = approach(spin, targetSpin, 6f, dt)
        waveAmt = approach(waveAmt, targetWave, 10f, dt)
        pulse = approach(pulse, targetPulse, 12f, dt)
        rotOuter = (rotOuter + spin * dt) % 360f
        rotInner = (rotInner - spin * 1.45f * dt) % 360f

        // ---- face
        eOpen = approach(eOpen, t.open, 12f, dt)
        eArc = approach(eArc, t.arc, 10f, dt)
        eTilt = approach(eTilt, t.tilt, 9f, dt)
        eSize = approach(eSize, t.size, 10f, dt)
        eAsym = approach(eAsym, t.asym, 8f, dt)
        mCurve = approach(mCurve, t.curve, 10f, dt)
        mOpen = approach(mOpen, t.mouthOpen, if (speaking) 28f else 12f, dt)
        shake = if (mode == Mode.ERROR) sin(time * 38f) * 0.012f * (1f - modeTime / 2.4f).coerceIn(0f, 1f) else 0f

        // blinking (not while asleep)
        if (mode != Mode.SLEEP && mode != Mode.MUTED) {
            if (blinkT < 0f) {
                blinkIn -= dt
                if (blinkIn <= 0f) { blinkT = 0f }
            } else {
                blinkT += dt
                if (blinkT > 0.2f) {
                    blinkT = -1f
                    blinkIn = 2.2f + Random.nextFloat() * 3.2f
                    if (Random.nextFloat() < 0.18f) blinkIn = 0.25f   // occasional double blink
                }
            }
        }

        // gaze
        when (mode) {
            Mode.LISTENING -> { gazeTargetX = 0f; gazeTargetY = 0.05f }
            Mode.THINKING -> { gazeTargetX = sin(time * 1.8f) * 0.7f; gazeTargetY = -0.55f }
            Mode.EXECUTING -> { gazeTargetX = sin(time * 4.5f) * 0.9f; gazeTargetY = 0f }
            Mode.SPEAKING -> { gazeIn -= dt; if (gazeIn <= 0f) { gazeIn = 1.2f + Random.nextFloat() * 1.6f; gazeTargetX = (Random.nextFloat() - 0.5f) * 0.5f; gazeTargetY = (Random.nextFloat() - 0.5f) * 0.3f } }
            Mode.IDLE, Mode.HAPPY -> {
                gazeIn -= dt
                if (gazeIn <= 0f) {
                    gazeIn = 1.6f + Random.nextFloat() * 2.8f
                    gazeTargetX = (Random.nextFloat() - 0.5f) * 1.4f
                    gazeTargetY = (Random.nextFloat() - 0.5f) * 0.8f
                }
                if (emotion == Emotion.CURIOUS) { gazeTargetX = 0.5f; gazeTargetY = -0.3f }
            }
            else -> { gazeTargetX = 0f; gazeTargetY = 0f }
        }
        gazeX = approach(gazeX, gazeTargetX, 7f, dt)
        gazeY = approach(gazeY, gazeTargetY, 7f, dt)
    }

    // ------------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val s = min(w, h)
        if (s <= 0f) return

        val cx = w / 2f + shake * s
        val cy = h / 2f
        val r = rgb[0].toInt().coerceIn(0, 255)
        val g = rgb[1].toInt().coerceIn(0, 255)
        val b = rgb[2].toInt().coerceIn(0, 255)
        val accent = Color.rgb(r, g, b)

        // aura
        val auraR = s * 0.5f * pulse
        p.style = Paint.Style.FILL
        p.shader = RadialGradient(
            cx, cy, auraR.coerceAtLeast(1f),
            intArrayOf(Color.argb(70, r, g, b), Color.argb(20, r, g, b), Color.TRANSPARENT),
            floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, auraR, p)
        p.shader = null

        // outer arcs + ticks
        val outerR = s * 0.425f
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = s * 0.007f
        p.color = Color.argb(95, r, g, b)
        rect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
        for (i in 0 until 4) canvas.drawArc(rect, rotOuter + i * 90f + 10f, 62f, false, p)

        val tickIn = s * 0.445f
        val tickOut = s * 0.462f
        p.strokeWidth = s * 0.0035f
        for (i in 0 until 36) {
            val a = Math.toRadians(i * 10.0 + rotOuter * 0.25)
            val major = i % 3 == 0
            p.alpha = if (major) 150 else 50
            val r2 = if (major) tickOut + s * 0.007f else tickOut
            canvas.drawLine(
                cx + (cos(a) * tickIn).toFloat(), cy + (sin(a) * tickIn).toFloat(),
                cx + (cos(a) * r2).toFloat(), cy + (sin(a) * r2).toFloat(), p
            )
        }

        // waveform ring
        val waveBase = s * 0.335f * pulse
        p.strokeWidth = s * 0.0065f
        p.color = accent
        for (i in 0 until 56) {
            val a = (2.0 * PI * i / 56) + Math.toRadians(rotInner.toDouble() * 0.4)
            val harmonic = abs(sin(time * 6.5f + i * 0.55f) * cos(time * 3.2f - i * 0.35f))
            val len = s * 0.007f + s * 0.05f * waveAmt * harmonic
            p.alpha = (110 + 145 * harmonic * waveAmt).toInt().coerceIn(60, 255)
            canvas.drawLine(
                cx + (cos(a) * waveBase).toFloat(), cy + (sin(a) * waveBase).toFloat(),
                cx + (cos(a) * (waveBase + len)).toFloat(), cy + (sin(a) * (waveBase + len)).toFloat(), p
            )
        }

        // inner arcs
        val innerR = s * 0.305f * pulse
        p.strokeWidth = s * 0.009f
        p.color = accent
        p.alpha = 200
        rect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)
        canvas.drawArc(rect, rotInner, 120f, false, p)
        canvas.drawArc(rect, rotInner + 180f, 120f, false, p)

        // executing: small orbiting dots
        if (mode == Mode.EXECUTING) {
            p.style = Paint.Style.FILL
            for (i in 0 until 3) {
                val a = Math.toRadians((time * 220.0) + i * 120.0)
                p.color = accent
                p.alpha = 230 - i * 60
                canvas.drawCircle(cx + (cos(a) * innerR).toFloat(), cy + (sin(a) * innerR).toFloat(), s * 0.012f, p)
            }
            p.style = Paint.Style.STROKE
        }

        // face plate
        val coreR = s * 0.27f * pulse
        p.style = Paint.Style.FILL
        p.shader = RadialGradient(
            cx, cy - coreR * 0.3f, coreR * 1.2f,
            intArrayOf(Color.rgb(18, 30, 56), Color.rgb(8, 14, 28)), null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreR, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.006f
        p.color = accent
        p.alpha = 210
        canvas.drawCircle(cx, cy, coreR, p)

        drawFace(canvas, cx, cy, s, accent, r, g, b)
    }

    private fun drawFace(canvas: Canvas, cx: Float, cy: Float, s: Float, accent: Int, r: Int, g: Int, b: Int) {
        val blink = if (blinkT >= 0f) {
            val x = (blinkT / 0.2f).coerceIn(0f, 1f)
            1f - sin(x * PI.toFloat())          // 1 -> 0 -> 1
        } else 1f
        val open = (eOpen * blink).coerceIn(0.04f, 1.3f)

        val eyeDX = s * 0.098f
        val eyeY = cy - s * 0.04f + gazeY * s * 0.018f
        val baseW = s * 0.07f * eSize
        val baseH = s * 0.105f * eSize

        // cheeks when happy
        val cheek = (eArc * 0.6f + (if (mCurve > 0.8f) 0.2f else 0f)).coerceIn(0f, 1f)
        if (cheek > 0.05f) {
            p.style = Paint.Style.FILL
            p.color = Color.argb((60 * cheek).toInt(), r, g, b)
            canvas.drawCircle(cx - eyeDX * 1.55f, eyeY + s * 0.075f, s * 0.035f, p)
            canvas.drawCircle(cx + eyeDX * 1.55f, eyeY + s * 0.075f, s * 0.035f, p)
        }

        for (side in 0..1) {
            val dir = if (side == 0) -1f else 1f
            val ex = cx + dir * eyeDX + gazeX * s * 0.02f
            val asym = if (side == 0) 1f + eAsym else 1f - eAsym
            val ew = baseW * asym
            val eh = baseH * asym * open

            canvas.save()
            // sad: outer corners down (positive tilt); alert: outer corners up (negative tilt)
            canvas.rotate(dir * eTilt * 16f, ex, eyeY)

            // glow
            p.style = Paint.Style.FILL
            p.color = Color.argb(34, r, g, b)
            rect.set(ex - ew * 0.95f, eyeY - eh * 0.75f, ex + ew * 0.95f, eyeY + eh * 0.75f)
            canvas.drawOval(rect, p)

            val arcAlpha = eArc.coerceIn(0f, 1f)
            if (arcAlpha < 0.98f) {
                p.color = accent
                p.alpha = ((1f - arcAlpha) * 255).toInt()
                rect.set(ex - ew / 2f, eyeY - eh / 2f, ex + ew / 2f, eyeY + eh / 2f)
                canvas.drawRoundRect(rect, ew / 2f, ew / 2f, p)
                // pupil highlight follows the gaze
                p.color = Color.WHITE
                p.alpha = ((1f - arcAlpha) * 150).toInt()
                canvas.drawCircle(ex + gazeX * ew * 0.18f - ew * 0.12f, eyeY + gazeY * eh * 0.12f - eh * 0.2f, ew * 0.13f, p)
            }
            if (arcAlpha > 0.02f) {
                // happy eyes: ^ ^
                p.style = Paint.Style.STROKE
                p.strokeCap = Paint.Cap.ROUND
                p.strokeWidth = s * 0.016f
                p.color = accent
                p.alpha = (arcAlpha * 255).toInt()
                val ar = baseW * 0.62f
                rect.set(ex - ar, eyeY - ar * 0.55f, ex + ar, eyeY + ar * 1.45f)
                canvas.drawArc(rect, 200f, 140f, false, p)
            }
            canvas.restore()
        }

        // mouth
        val my = cy + s * 0.105f
        val hw = s * 0.07f
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = s * 0.012f
        p.color = accent
        val openAmt = mOpen.coerceIn(0f, 1f)
        if (openAmt > 0.08f) {
            val mh = s * 0.012f + openAmt * s * 0.065f
            val mw = hw * (0.55f + 0.45f * (1f - openAmt * 0.4f))
            p.style = Paint.Style.FILL
            p.alpha = (230 * openAmt.coerceIn(0.35f, 1f)).toInt()
            rect.set(cx - mw, my - mh * 0.3f, cx + mw, my + mh)
            canvas.drawRoundRect(rect, mh, mh, p)
            p.style = Paint.Style.STROKE
        }
        if (openAmt < 0.6f) {
            p.alpha = ((1f - openAmt / 0.6f) * 235).toInt()
            path.reset()
            path.moveTo(cx - hw, my)
            path.quadTo(cx, my + mCurve * s * 0.09f, cx + hw, my)
            canvas.drawPath(path, p)
        }

        // sleep: floating "z"
        if (mode == Mode.SLEEP) {
            p.style = Paint.Style.FILL
            p.color = accent
            p.alpha = (120 + 100 * sin(time * 2f)).toInt().coerceIn(60, 220)
            p.textSize = s * 0.06f
            p.textAlign = Paint.Align.CENTER
            canvas.drawText("z", cx + s * 0.17f, cy - s * 0.12f - (time * 6f % 10f), p)
        }
    }

    // ------------------------------------------------------------------ touch

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (hypot(e.x - downX, e.y - downY) < slop * 2) {
                    onTap?.invoke()
                    performClick()
                }
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean = super.performClick()
}
