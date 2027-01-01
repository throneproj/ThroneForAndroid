package io.nekohasekai.sagernet.ui.profiles

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.dp2pxf
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.getDimenAttr
import kotlin.math.roundToInt

/**
 * What stands behind the rows: one tone for all of them, the accent's tint and bar for the selected one, and the line
 * under the pinned block. Drawn by position, so a move or a removal needs no rebind of the rows below.
 */
internal class RowDecor(list: RecyclerView, private val adapter: ProfileListAdapter) : RecyclerView.ItemDecoration() {

    private val context = list.context
    private val gap = dp2px(9)
    private val space get() = dp2px(if (adapter.isCompactRow) 2 else 3)
    private val inset = dp2pxf(12)
    private val round = context.getDimenAttr(R.attr.cornerMedium)

    private val line = ContextCompat.getColor(context, R.color.wash_selected)
    private val tile = context.getColorAttr(R.attr.cardToneColor)
    private val selected = selectedTone(context)
    private val accent = context.getColorAttr(R.attr.colorPrimary)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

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

    companion object {
        private const val SELECTED_INK = 0.03f

        /** The other rows' tone with a little of the accent and of the ink: the bar marks the row, not the colour. */
        @ColorInt
        fun selectedTone(context: Context): Int {
            val accent = ResourcesCompat.getFloat(context.resources, R.dimen.selected_row_accent)
            val tinted = ColorUtils.blendARGB(context.getColorAttr(R.attr.cardToneColor), context.getColorAttr(R.attr.colorPrimary), accent)
            return ColorUtils.blendARGB(tinted, context.getColorAttr(android.R.attr.textColorPrimary), SELECTED_INK)
        }
    }
}
