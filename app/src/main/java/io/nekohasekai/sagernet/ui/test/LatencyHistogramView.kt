package io.nekohasekai.sagernet.ui.test

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.annotation.ColorInt
import io.nekohasekai.sagernet.R
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Latency distribution: five bars per desktop colour band (≤100, ≤300, >300 ms, in the [colors] of their
 * latency), then the failed results and, when present, the VPN connect-only ones.
 */
class LatencyHistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = density }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, resources.displayMetrics)
    }
    private val bar = RectF()

    private val failedLabel = context.getString(R.string.test_panel_axis_failed)
    private val stalledLabel = context.getString(R.string.test_panel_axis_stalls)
    private val connectOnlyLabel = context.getString(R.string.test_panel_axis_connect_only)

    /** The columns of the verdicts without a latency are as wide as their labels; the bins share the rest. */
    private val failedWidth = verdictWidth(failedLabel)
    private val stalledWidth = verdictWidth(stalledLabel)
    private val connectOnlyWidth = verdictWidth(connectOnlyLabel)

    /** Bar colours for the background the view is drawn on; the theme surface's until the panel sets its own. */
    internal var colors = LatencyColors.graphic(context, TestFormat.themeColor(context, R.attr.colorSurface, Color.WHITE))
        set(value) {
            field = value
            invalidate()
        }

    @ColorInt
    var labelColor = 0x8A808080.toInt()
        set(value) {
            field = value
            invalidate()
        }

    @ColorInt
    var axisColor = 0x33808080
        set(value) {
            field = value
            invalidate()
        }

    private var data = LatencyHistogram()

    private fun verdictWidth(label: String): Float = max(labelPaint.measureText(label) + 5 * density, 18 * density)

    fun setData(histogram: LatencyHistogram) {
        if (histogram == data) return
        data = histogram
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = (96 * density).roundToInt() + paddingTop + paddingBottom
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(desired, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val bins = data.bins
        val n = bins.size
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val textHeight = labelPaint.textSize
        val baseY = height - paddingBottom - textHeight - 6 * density
        val topY = paddingTop + textHeight + 4 * density
        if (right <= left || baseY <= topY) return

        var verdictsW = failedWidth
        if (data.stalled > 0) verdictsW += stalledWidth
        if (data.connectOnly > 0) verdictsW += connectOnlyWidth
        val slotW = (right - left - verdictsW) / (n + GAP_SLOTS)
        val barW = slotW * 0.74f
        val radius = min(barW / 2, 2 * density)
        var maxCount = max(max(data.failed, data.connectOnly), data.stalled)
        for (count in bins) maxCount = max(maxCount, count)
        maxCount = max(maxCount, 1)
        val plotH = baseY - topY

        fun drawBar(center: Float, room: Float, count: Int, @ColorInt color: Int) {
            if (count <= 0) return
            val h = max(plotH * count / maxCount, 2 * density)
            bar.set(center - barW / 2, baseY - h, center + barW / 2, baseY)
            barPaint.color = color
            canvas.drawRoundRect(bar, radius, radius, barPaint)
            val text = count.toString()
            if (labelPaint.measureText(text) <= room + 2 * density) {
                labelPaint.color = labelColor
                labelPaint.textAlign = Paint.Align.CENTER
                canvas.drawText(text, center, baseY - h - 2 * density, labelPaint)
            }
        }

        for (i in 0 until n) drawBar(left + (i + 0.5f) * slotW, slotW, bins[i], colors.of(LatencyHistogram.sampleOf(i)))

        axisPaint.color = axisColor
        canvas.drawLine(left, baseY, left + n * slotW, baseY, axisPaint)
        canvas.drawLine(right - verdictsW, baseY, right, baseY, axisPaint)

        // Ticks at the band edges (bins 5 and 10) and at 1 s; the last bin is open ("2s+").
        val labelY = baseY + 4 * density + textHeight
        labelPaint.color = labelColor
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("0", left, labelY, labelPaint)
        labelPaint.textAlign = Paint.Align.CENTER
        for ((boundary, text) in TICKS) {
            val x = left + boundary * slotW
            canvas.drawLine(x, baseY, x, baseY + 3 * density, axisPaint)
            canvas.drawText(text, x, labelY, labelPaint)
        }
        canvas.drawText(OPEN_BIN_LABEL, left + (n - 0.5f) * slotW, labelY, labelPaint)

        var verdictX = right - verdictsW
        fun drawVerdict(label: String, width: Float, count: Int, @ColorInt color: Int) {
            val center = verdictX + width / 2
            drawBar(center, width, count, color)
            canvas.drawText(label, center, labelY, labelPaint)
            verdictX += width
        }
        if (data.stalled > 0) drawVerdict(stalledLabel, stalledWidth, data.stalled, colors.danger)
        drawVerdict(failedLabel, failedWidth, data.failed, colors.muted)
        if (data.connectOnly > 0) drawVerdict(connectOnlyLabel, connectOnlyWidth, data.connectOnly, colors.info)
    }

    private companion object {
        const val GAP_SLOTS = 0.8f
        val TICKS = listOf(5 to "100", 10 to "300", 13 to "1s")
        const val OPEN_BIN_LABEL = "2s+"
    }
}
