package com.amirjon.callcore.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min

/**
 * Soft concentric rings that expand and fade behind the avatar: ringing, calling and the live
 * "speaking" pulse while connected. Pure Canvas, no images, works on API 25.
 */
class PulseRingsView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var phase = 0f
    private var animator: ValueAnimator? = null

    /** Ring colour (ARGB without alpha influence; alpha is animated). */
    var color: Int = 0xFF4FD8FF.toInt()
        set(v) { field = v; invalidate() }

    /** 0 = calm (connected), 1 = strong (ringing). */
    var intensity: Float = 1f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }

    var rings = 3

    fun start(periodMs: Long = 2400) {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = periodMs
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun stop() {
        animator?.cancel(); animator = null
        phase = 0f; invalidate()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = min(width, height) / 2f
        val minR = maxR * 0.42f
        for (i in 0 until rings) {
            val p = (phase + i.toFloat() / rings) % 1f
            val r = minR + (maxR - minR) * p
            val alpha = ((1f - p) * 90f * (0.35f + 0.65f * intensity)).toInt().coerceIn(0, 255)
            paint.color = (alpha shl 24) or (color and 0x00FFFFFF)
            canvas.drawCircle(cx, cy, r, paint)
        }
    }
}
