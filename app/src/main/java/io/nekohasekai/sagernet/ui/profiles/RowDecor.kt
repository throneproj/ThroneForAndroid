package io.nekohasekai.sagernet.ui.profiles

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.dp2pxf
import io.nekohasekai.sagernet.ktx.getColorAttr
import java.text.NumberFormat
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What stands behind and before the rows: one tone for all of them, the accent's tint and bar for the selected one, the
 * row numbers, the running row's light in place of its number, and the line under the pinned block. Drawn by position,
 * so a move or a removal needs no rebind of the rows below.
 */
internal class RowDecor(list: RecyclerView, private val adapter: ProfileListAdapter) : RecyclerView.ItemDecoration() {

    private val context = list.context
    private val gap = dp2px(9)
    private val space get() = if (adapter.isCompact) dp2px(3) else dp2px(3) / 2
    private val inset = dp2pxf(12)
    private val round = context.resources.getDimension(R.dimen.profile_row_corner_radius)
    private val lead = context.resources.getDimension(R.dimen.profile_row_lead)
    private val lightRadius = dp2pxf(4)

    private val line = ContextCompat.getColor(context, R.color.wash_selected)
    private val tile = context.getColorAttr(R.attr.cardToneColor)
    private val selected = selectedTone(context)
    private val accent = context.getColorAttr(R.attr.colorPrimary)
    private val on = ContextCompat.getColor(context, R.color.light_on)
    private val working = ContextCompat.getColor(context, R.color.light_working)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val number = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
        fontFeatureSettings = "tnum"
    }
    private val numberSize = 12 * context.resources.displayMetrics.scaledDensity
    private val muted = ContextCompat.getColor(context, R.color.ink_muted)
    private val mutedOnWash = ContextCompat.getColor(context, R.color.ink_muted_selected)
    private val numbers = NumberFormat.getIntegerInstance().apply { isGroupingUsed = false }

    private fun endsPins(parent: RecyclerView, view: View): Boolean {
        val edge = adapter.pinEdge
        return edge != 0L && parent.getChildItemId(view) == edge
    }

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val side = if (((parent.layoutManager as? GridLayoutManager)?.spanCount ?: 1) > 1) dp2px(3) else 0
        outRect.set(side, space, side, space + if (endsPins(parent, view)) gap else 0)
    }

    private fun Paint.with(@ColorInt color: Int, alpha: Float) = apply {
        this.color = color
        this.alpha = ((color ushr 24) * alpha).roundToInt()
    }

    /** Ticked rows have their check boxes instead. */
    private fun hasBar(holder: ProfileRowHolder) = holder.washed && adapter.host?.selection?.active != true

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val rtl = parent.layoutDirection == View.LAYOUT_DIRECTION_RTL
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val holder = parent.getChildViewHolder(child) as? ProfileRowHolder ?: continue
            val left = child.left + child.translationX
            val top = child.top + child.translationY
            fun block(@ColorInt color: Int) = c.drawRoundRect(
                left, top, left + child.width, top + child.height, round, round, fill.with(color, child.alpha),
            )
            when {
                // it brings its own background
                holder.lifted -> Unit
                holder.washed -> block(selected)
                else -> block(tile)
            }
            if (hasBar(holder)) {
                val x = if (rtl) left + child.width - dp2pxf(6) else left + dp2pxf(3)
                c.drawRoundRect(
                    x, top + inset, x + dp2pxf(3), top + child.height - inset, dp2pxf(2), dp2pxf(2), fill.with(accent, child.alpha),
                )
            }
            if (endsPins(parent, child)) {
                val y = child.bottom + space + gap / 2f + child.translationY
                c.drawRect(child.left + inset, y, child.right - inset, y + dp2pxf(1), fill.with(line, child.alpha))
            }
        }
    }

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        if (adapter.isCompact || adapter.host?.selection?.active == true) return
        val rtl = parent.layoutDirection == View.LAYOUT_DIRECTION_RTL
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val holder = parent.getChildViewHolder(child) as? ProfileRowHolder ?: continue
            val x = child.translationX + if (rtl) child.right - lead / 2 else child.left + lead / 2
            val baseline = child.top + child.translationY + holder.nameBaseline
            if (holder.light != 0) {
                c.drawCircle(x, baseline - dp2pxf(5), lightRadius, fill.with(if (holder.light == 2) on else working, child.alpha))
                continue
            }
            val text = numbers.format(holder.layoutPosition + 1)
            number.textSize = numberSize
            val width = number.measureText(text)
            number.textSize = numberSize * min(1f, (lead - dp2pxf(if (hasBar(holder)) 14 else 6)) / width)
            number.color = if (holder.washed) mutedOnWash else muted
            number.alpha = (child.alpha * 255).roundToInt()
            c.drawText(text, x, baseline.toFloat(), number)
        }
    }

    companion object {
        private const val SELECTED_TINT = 0.18f

        /** Mixed from the other rows' tone, so the selected row differs from them in every theme. */
        @ColorInt
        fun selectedTone(context: Context): Int = ColorUtils.blendARGB(
            context.getColorAttr(R.attr.cardToneColor), context.getColorAttr(R.attr.colorPrimary), SELECTED_TINT,
        )
    }
}
