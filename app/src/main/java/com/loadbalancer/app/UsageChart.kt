package com.loadbalancer.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.format.Formatter
import android.view.View
import com.loadbalancer.app.engine.LinkKind

/** Stacked bar chart of the data used by each network. */
class UsageChart(context: Context) : View(context) {
    private var series: Map<LinkKind, LongArray> = emptyMap()
    private var labels = emptyList<String>()
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.TEXT_DIM
        textSize = Ui.sp(context, 11f)
    }

    fun setData(series: Map<LinkKind, LongArray>, labels: List<String>) {
        this.series = series
        this.labels = labels
        contentDescription = context.getString(R.string.usage_title)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val count = series.values.maxOfOrNull { it.size } ?: 0
        val top = 18f * density
        val bottom = height - 22f * density
        val max = (0 until count).maxOfOrNull { i -> series.values.sumOf { it.getOrElse(i) { 0L } } }?.coerceAtLeast(1L) ?: 1L
        canvas.drawText(Formatter.formatShortFileSize(context, if (count == 0) 0 else max), 0f, 12f * density, text)
        paint.color = Ui.BORDER
        canvas.drawRect(0f, bottom, width.toFloat(), bottom + density, paint)

        if (count > 0) {
            val slot = width.toFloat() / count
            val barWidth = slot * 0.62f
            val radius = minOf(barWidth / 2f, 4f * density)
            for (i in 0 until count) {
                val x = i * slot + (slot - barWidth) / 2f
                var base = bottom
                for (kind in LinkKind.entries) {
                    val bytes = series[kind]?.getOrElse(i) { 0L } ?: 0L
                    if (bytes <= 0) continue
                    val barHeight = (bottom - top) * bytes / max
                    paint.color = kind.color
                    canvas.drawRoundRect(RectF(x, base - barHeight, x + barWidth, base), radius, radius, paint)
                    base -= barHeight
                }
            }
        }

        if (labels.isNotEmpty()) {
            val y = height - 5f * density
            text.textAlign = Paint.Align.LEFT
            canvas.drawText(labels.first(), 0f, y, text)
            text.textAlign = Paint.Align.RIGHT
            canvas.drawText(labels.last(), width.toFloat(), y, text)
            text.textAlign = Paint.Align.LEFT
        }
    }
}
