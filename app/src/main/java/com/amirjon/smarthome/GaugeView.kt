package com.amirjon.smarthome

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Classic arc gauge for the Home screen: a 240 degree track, a coloured value arc, the number in the
 * middle with its unit. Shows "--" when there is no reading, and optional coloured zones.
 */
class GaugeView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = Color.parseColor("#1B2B47") }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#94A3B8"); textAlign = Paint.Align.CENTER }
    private val rect = RectF()

    var min = 0.0
    var max = 100.0
    var unit = ""
    var decimals = 0
    var accent: Int = Color.parseColor("#00E5FF")
        set(v) { field = v; invalidate() }

    private var shown = 0f
    private var target = 0f
    private var hasValue = false
    private var text = "--"
    private var anim: ValueAnimator? = null

    fun setValue(value: Double?) {
        hasValue = value != null && !value.isNaN()
        text = if (!hasValue) "--" else if (decimals == 0) Math.round(value!!).toString() else String.format(java.util.Locale.US, "%.${decimals}f", value)
        target = SensorLevels.fraction(value, min, max)
        anim?.cancel()
        anim = ValueAnimator.ofFloat(shown, target).apply {
            duration = 600
            interpolator = DecelerateInterpolator()
            addUpdateListener { shown = it.animatedValue as Float; invalidate() }
            start()
        }
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w).let { if (it == 0) (160 * resources.displayMetrics.density).toInt() else it }
        setMeasuredDimension(width, (width * 0.82f).toInt())
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val stroke = width * 0.075f
        track.strokeWidth = stroke
        arc.strokeWidth = stroke
        val pad = stroke / 2 + width * 0.04f
        val size = minOf(width, height) - pad * 2
        val left = (width - size) / 2
        rect.set(left, pad, left + size, pad + size)
        val start = 150f
        val sweep = 240f
        c.drawArc(rect, start, sweep, false, track)
        if (hasValue) {
            arc.color = accent
            c.drawArc(rect, start, sweep * shown.coerceAtLeast(0.015f), false, arc)
        }
        valuePaint.textSize = size * 0.30f
        unitPaint.textSize = size * 0.13f
        val cy = rect.centerY()
        c.drawText(text, rect.centerX(), cy + valuePaint.textSize * 0.28f, valuePaint)
        c.drawText(unit, rect.centerX(), cy + valuePaint.textSize * 0.28f + unitPaint.textSize * 1.5f, unitPaint)
    }
}
