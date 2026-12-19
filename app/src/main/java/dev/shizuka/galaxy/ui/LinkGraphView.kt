// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import dev.shizuka.galaxy.R
import java.util.Locale

/**
 * Two stacked line charts over the last [points] samples (100 ms each = 20 s):
 * RSSI (dBm) and the encoder bitrate (kbps, with the encoder's target dashed).
 * Over aptX Adaptive LE a third chart shows packets the controller flushed
 * (lost) per second, both earbuds together. Gaps (no value) break the line.
 * Newest on the right.
 */
class LinkGraphView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var rssi: List<Number?> = emptyList()
    var bitrate: List<Number?> = emptyList()
    var target: List<Number?> = emptyList()
    var rssiTitle = ""
    var bitrateTitle = ""
    /** Lost packets per second; empty hides the third chart. */
    var lost: List<Number?> = emptyList()
    var lostTitle = ""
    var noRssi: String? = null
    var points = 200

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private val dp4 = dp(4f)
    private val dp6 = dp(6f)
    private val dp10 = dp(10f)
    private val dp18 = dp(18f)
    private val height2 = dp(300f).toInt()
    private val height3 = dp(450f).toInt()

    private val text = context.themeColor(android.R.attr.textColorSecondary)
    private val font = Typeface.create("sec", Typeface.NORMAL)
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = text; textSize = sp(12f); typeface = font }
    private val labelW = label.measureText("0000")
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = text; alpha = 40; strokeWidth = dp(1f) }
    private val rssiLine = line(context.getColor(R.color.graph_rssi))
    private val bitrateLine = line(context.getColor(R.color.graph_bitrate))
    private val lostLine = line(context.getColor(R.color.link_bad)).apply { alpha = 220 }
    private val lostFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.link_bad)
        style = Paint.Style.FILL
        alpha = 36
    }
    private val targetLine = line(text).apply { alpha = 140; strokeWidth = dp(1.5f); pathEffect = DashPathEffect(floatArrayOf(dp4, dp4), 0f) }
    private val drawPath = Path()
    private val fillPath = Path()

    private fun line(c: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = c; style = Paint.Style.STROKE; strokeWidth = dp(2f); strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), if (showLost) height3 else height2)
    }

    private val showLost get() = lost.isNotEmpty()

    override fun onDraw(canvas: Canvas) {
        val h = height / if (showLost) 3f else 2f
        panel(canvas, 0f, h, rssiTitle, rssi, null, rssiLine, "dBm", hasFixed = true, fixedLo = -90.0, fixedHi = -20.0, empty = noRssi)
        panel(canvas, h, 2 * h, bitrateTitle, bitrate, target, bitrateLine, "kbps", hasFixed = false, fixedLo = 0.0, fixedHi = 0.0, empty = null)
        if (showLost) {
            panel(canvas, 2 * h, 3 * h, lostTitle, lost, null, lostLine, "/s", hasFixed = false, fixedLo = 0.0, fixedHi = 0.0, empty = null, fractional = true, fill = lostFill)
        }
    }

    /** Re-measures when the third chart appears or goes. */
    fun relayoutIfNeeded() {
        if (measuredHeight != (if (showLost) height3 else height2)) requestLayout()
    }

    private fun panel(
        c: Canvas, top: Float, bottom: Float, title: String, values: List<Number?>, dashed: List<Number?>?,
        paint: Paint, unit: String, hasFixed: Boolean, fixedLo: Double, fixedHi: Double, empty: String?,
        fractional: Boolean = false, fill: Paint? = null,
    ) {
        val left = 0f
        val right = width.toFloat()
        val titleY = top + label.textSize + dp4
        val latest = values.lastOrNull()
        val latestText = latest?.let {
            val formatted = if (fractional) "%.1f".format(Locale.ROOT, it.toDouble()) else it.toLong().toString()
            "$formatted $unit"
        }
        val valueW = if (latestText != null) label.measureText(latestText) else 0f
        val availTitleW = (right - left - if (latestText != null) valueW + dp10 else 0f).coerceAtLeast(0f)
        val drawTitle = TextUtils.ellipsize(title, label, availTitleW, TextUtils.TruncateAt.END).toString()
        c.drawText(drawTitle, left, titleY, label)
        if (latestText != null) {
            c.drawText(latestText, right - valueW, titleY, label)
        }
        val chartTop = titleY + dp10
        val chartBottom = bottom - dp18

        var hasAny = false
        var hasValue = false
        var minVal = Double.POSITIVE_INFINITY
        var maxVal = Double.NEGATIVE_INFINITY
        for (i in values.indices) {
            val v = values[i]?.toDouble()?.takeIf { it.isFinite() } ?: continue
            hasAny = true
            hasValue = true
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
        }
        if (dashed != null) {
            for (i in dashed.indices) {
                val v = dashed[i]?.toDouble()?.takeIf { it.isFinite() } ?: continue
                hasAny = true
                if (v < minVal) minVal = v
                if (v > maxVal) maxVal = v
            }
        }
        if (!hasAny) {
            val msg = empty ?: "—"
            c.drawText(msg, left, (chartTop + chartBottom) / 2, label)
            return
        }
        // Scale: RSSI on a fixed range (widened if needed); bitrate/lost from 0 to a round maximum.
        var lo = if (hasFixed) fixedLo else 0.0
        var hi = if (hasFixed) fixedHi else niceMax(maxVal, fractional)
        if (hasFixed) {
            if (minVal - 5 < lo) lo = minVal - 5
            if (maxVal + 5 > hi) hi = maxVal + 5
        }
        val plotRight = right - labelW - dp6
        val chartSpan = chartBottom - chartTop
        val valSpan = hi - lo
        val fractionalAxis = fractional && hi < 10.0
        for (i in 0..2) {
            val v = lo + valSpan * i / 2
            val y = chartBottom - chartSpan * i / 2
            c.drawLine(left, y, plotRight, y, grid)
            val axisText = if (fractionalAxis) "%.1f".format(Locale.ROOT, v) else v.toLong().toString()
            c.drawText(axisText, plotRight + dp6, y + label.textSize / 3, label)
        }
        if (dashed != null) drawSeries(c, dashed, targetLine, left, plotRight, chartBottom, chartSpan, lo, valSpan)
        drawSeries(c, values, paint, left, plotRight, chartBottom, chartSpan, lo, valSpan, fill)
        if (values.isNotEmpty() && !hasValue && empty != null) c.drawText(empty, left, (chartTop + chartBottom) / 2, label)
    }

    private fun drawSeries(
        c: Canvas, series: List<Number?>, p: Paint,
        left: Float, plotRight: Float, chartBottom: Float, chartSpan: Float, lo: Double, valSpan: Double,
        fill: Paint? = null,
    ) {
        val n = points.coerceAtLeast(2)
        val slice = series.takeLast(n)
        val offset = n - slice.size
        val plotW = plotRight - left
        val denom = (n - 1).toFloat()
        drawPath.reset()
        fillPath.reset()
        var open = false
        var segmentLen = 0
        var segStartX = 0f
        var lastX = 0f
        var lastY = 0f
        for (i in slice.indices) {
            val num = slice[i]
            val v = num?.toDouble()?.takeIf { it.isFinite() }
            if (v == null) {
                if (fill != null && segmentLen >= 2) {
                    fillPath.lineTo(lastX, chartBottom)
                    fillPath.lineTo(segStartX, chartBottom)
                    fillPath.close()
                }
                if (segmentLen == 1) c.drawPoint(lastX, lastY, p)
                open = false
                segmentLen = 0
                continue
            }
            val x = left + plotW * (offset + i) / denom
            val y = (chartBottom - chartSpan * ((v - lo) / valSpan)).toFloat()
            if (open) {
                drawPath.lineTo(x, y)
                if (fill != null) fillPath.lineTo(x, y)
            } else {
                drawPath.moveTo(x, y)
                if (fill != null) fillPath.moveTo(x, y)
                segStartX = x
            }
            open = true
            segmentLen++
            lastX = x
            lastY = y
        }
        if (fill != null && segmentLen >= 2) {
            fillPath.lineTo(lastX, chartBottom)
            fillPath.lineTo(segStartX, chartBottom)
            fillPath.close()
        }
        if (fill != null && !fillPath.isEmpty) c.drawPath(fillPath, fill)
        if (segmentLen == 1) c.drawPoint(lastX, lastY, p)
        c.drawPath(drawPath, p)
    }

    private fun niceMax(v: Double, fractional: Boolean): Double {
        val target = v * 1.1
        val steps = if (fractional) NICE_STEPS_FRACTIONAL else NICE_STEPS
        for (s in steps) if (s >= target) return s
        return v * 1.2
    }

    companion object {
        private val NICE_STEPS_FRACTIONAL = doubleArrayOf(0.2, 0.4, 1.0, 2.0, 4.0, 10.0, 20.0, 50.0, 100.0, 200.0)
        private val NICE_STEPS = doubleArrayOf(10.0, 20.0, 50.0, 100.0, 200.0, 400.0, 600.0, 800.0, 1000.0, 1200.0, 1600.0, 2000.0, 2400.0, 3200.0)
    }
}
