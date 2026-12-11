package com.amirjon.smarthome

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.DashPathEffect
import android.util.AttributeSet
import android.view.View

/** A small line chart of gas readings with the warning and danger levels drawn as dashed lines. */
class HistoryChartView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : View(c, a) {

    private var points: List<ReadingsLog.Sample> = emptyList()
    private var warn = 400.0
    private var danger = 1000.0

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4f; color = 0xFF4FD8FF.toInt(); strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0x334FD8FF }
    private val warnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = 0xFFFFC24B.toInt(); pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f) }
    private val dangerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = 0xFFFF6B81.toInt(); pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC3CBF0.toInt(); textSize = 28f }

    fun setData(samples: List<ReadingsLog.Sample>, warnAt: Int, dangerAt: Int) {
        points = samples.filter { it.gas != null }
        warn = warnAt.toDouble(); danger = dangerAt.toDouble()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (points.size < 2) {
            text.textAlign = Paint.Align.CENTER
            canvas.drawText("Collecting readings...", w / 2, h / 2, text)
            return
        }
        val padL = 8f; val padR = 8f; val padT = 12f; val padB = 12f
        val maxV = maxOf(points.maxOf { it.gas!! }, warn * 1.1, 10.0)
        val t0 = points.first().ts; val t1 = points.last().ts
        fun x(ts: Long) = padL + (w - padL - padR) * ((ts - t0).toFloat() / (t1 - t0).coerceAtLeast(1L))
        fun y(v: Double) = padT + (h - padT - padB) * (1f - (v / maxV).toFloat().coerceIn(0f, 1f))
        for ((v, p) in listOf(warn to warnPaint, danger to dangerPaint)) if (v < maxV) canvas.drawLine(padL, y(v), w - padR, y(v), p)
        val path = Path()
        points.forEachIndexed { i, s -> if (i == 0) path.moveTo(x(s.ts), y(s.gas!!)) else path.lineTo(x(s.ts), y(s.gas!!)) }
        val area = Path(path).apply { lineTo(x(t1), h - padB); lineTo(x(t0), h - padB); close() }
        canvas.drawPath(area, fill)
        canvas.drawPath(path, line)
    }
}
