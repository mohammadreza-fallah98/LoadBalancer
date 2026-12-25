package com.loadbalancer.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import com.loadbalancer.app.engine.LinkKind

/** Speed of each network over the last minute, one line per network. */
class LiveChart(context: Context) : View(context) {
    private var samples: List<Map<LinkKind, Long>> = emptyList()
    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val grid = Paint().apply { color = Ui.BORDER }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.TEXT_DIM
        textSize = Ui.sp(context, 11f)
    }
    private val path = Path()

    fun setData(history: List<Map<LinkKind, Long>>) {
        samples = history
        contentDescription = context.getString(R.string.live_title)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val top = 18f * density
        val bottom = height - 4f * density
        val max = samples.maxOfOrNull { sample -> sample.values.maxOrNull() ?: 0L }?.coerceAtLeast(1L) ?: 1L
        canvas.drawText(Ui.speed(context, if (samples.isEmpty()) 0 else max), 0f, 12f * density, text)
        canvas.drawRect(0f, bottom, width.toFloat(), bottom + density, grid)
        if (samples.size < 2) return
        val step = width.toFloat() / (BalancerState.HISTORY_SECONDS - 1)
        val start = width - step * (samples.size - 1)
        for (kind in LinkKind.entries) {
            if (samples.none { kind in it }) continue
            path.reset()
            samples.forEachIndexed { i, sample ->
                val x = start + step * i
                val y = bottom - (bottom - top) * (sample[kind] ?: 0L) / max
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            line.color = kind.color
            canvas.drawPath(path, line)
        }
    }
}
