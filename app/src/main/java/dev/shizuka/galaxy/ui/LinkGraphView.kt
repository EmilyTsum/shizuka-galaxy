// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import dev.shizuka.galaxy.R

/**
 * Two stacked line charts over the last [points] samples (100 ms each = 20 s):
 * RSSI (dBm) and the encoder bitrate (kbps, with the encoder's target dashed).
 * Over aptX Adaptive LE a third chart shows packets the controller flushed
 * (lost) per second, both earbuds together. Gaps (no value) break the line.
 * Newest on the right.
 */
class LinkGraphView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var rssi: List<Int?> = emptyList()
    var bitrate: List<Long?> = emptyList()
    var target: List<Long?> = emptyList()
    var rssiTitle = ""
    var bitrateTitle = ""
    /** Lost packets per second; empty hides the third chart. */
    var lost: List<Double?> = emptyList()
    var lostTitle = ""
    var noRssi: String? = null
    var points = 200

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private val text = themeColor(android.R.attr.textColorSecondary)
    private val font = Typeface.create("sec", Typeface.NORMAL)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = text; textSize = sp(12f); typeface = font }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = text; alpha = 40; strokeWidth = dp(1f) }
    private val rssiLine = line(context.getColor(R.color.graph_rssi))
    private val bitrateLine = line(context.getColor(R.color.graph_bitrate))
    private val lostLine = line(context.getColor(R.color.graph_rssi)).apply { alpha = 200 }
    private val targetLine = line(text).apply { alpha = 140; strokeWidth = dp(1.5f); pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(4f)), 0f) }
    private val drawPath = Path()

    private fun line(c: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = c; style = Paint.Style.STROKE; strokeWidth = dp(2f); strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }

    private fun themeColor(attr: Int): Int {
        val tv = TypedValue()
        context.theme.resolveAttribute(attr, tv, true)
        return if (tv.resourceId != 0) context.getColor(tv.resourceId) else tv.data
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dp(if (showLost) 450f else 300f).toInt())
    }

    private val showLost get() = lost.isNotEmpty()

    override fun onDraw(canvas: Canvas) {
        val h = height / if (showLost) 3f else 2f
        panel(canvas, 0f, h, rssiTitle, rssi.map { it?.toDouble() }, null, rssiLine, "dBm", fixed = -90.0 to -20.0, empty = noRssi)
        panel(canvas, h, 2 * h, bitrateTitle, bitrate.map { it?.toDouble() }, target.map { it?.toDouble() }, bitrateLine, "kbps", fixed = null, empty = null)
        if (showLost) panel(canvas, 2 * h, 3 * h, lostTitle, lost, null, lostLine, "/s", fixed = null, empty = null)
    }

    /** Re-measures when the third chart appears or goes. */
    fun relayoutIfNeeded() {
        if (measuredHeight != dp(if (showLost) 450f else 300f).toInt()) requestLayout()
    }

    private fun panel(
        c: Canvas, top: Float, bottom: Float, title: String, values: List<Double?>, dashed: List<Double?>?,
        paint: Paint, unit: String, fixed: Pair<Double, Double>?, empty: String?,
    ) {
        val left = 0f
        val right = width.toFloat()
        val titleY = top + label.textSize + dp(4f)
        c.drawText(title, left, titleY, label)
        val latest = values.lastOrNull()
        latest?.let {
            val v = "${it.toLong()} $unit"
            c.drawText(v, right - label.measureText(v), titleY, label)
        }
        val chartTop = titleY + dp(10f)
        val chartBottom = bottom - dp(18f)
        val all = values.filterNotNull() + dashed.orEmpty().filterNotNull()
        if (all.isEmpty()) {
            val msg = empty ?: "—"
            c.drawText(msg, left, (chartTop + chartBottom) / 2, label)
            return
        }
        // Scale: RSSI on a fixed range (widened if needed); bitrate from 0 to a round maximum.
        var lo = fixed?.first ?: 0.0
        var hi = fixed?.second ?: niceMax(all.max())
        if (fixed != null) { lo = minOf(lo, all.min() - 5); hi = maxOf(hi, all.max() + 5) }
        val labelW = label.measureText("0000")
        val plotRight = right - labelW - dp(6f)
        for (i in 0..2) {
            val v = lo + (hi - lo) * i / 2
            val y = chartBottom - (chartBottom - chartTop) * i / 2
            c.drawLine(left, y, plotRight, y, grid)
            c.drawText(v.toLong().toString(), plotRight + dp(6f), y + label.textSize / 3, label)
        }
        fun path(series: List<Double?>, p: Paint) {
            val n = points.coerceAtLeast(2)
            val offset = n - series.size
            drawPath.reset()
            var open = false
            series.forEachIndexed { i, v ->
                if (v == null) { open = false; return@forEachIndexed }
                val x = left + (plotRight - left) * (offset + i) / (n - 1)
                val y = (chartBottom - (chartBottom - chartTop) * ((v - lo) / (hi - lo))).toFloat()
                if (open) drawPath.lineTo(x, y) else drawPath.moveTo(x, y)
                open = true
            }
            c.drawPath(drawPath, p)
        }
        dashed?.let { path(it, targetLine) }
        path(values, paint)
        if (values.isNotEmpty() && values.all { it == null } && empty != null) c.drawText(empty, left, (chartTop + chartBottom) / 2, label)
    }

    private fun niceMax(v: Double): Double {
        val steps = doubleArrayOf(10.0, 20.0, 50.0, 100.0, 200.0, 400.0, 600.0, 800.0, 1000.0, 1200.0, 1600.0, 2000.0, 2400.0, 3200.0)
        return steps.firstOrNull { it >= v * 1.1 } ?: (v * 1.2)
    }
}
