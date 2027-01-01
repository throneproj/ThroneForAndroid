package com.simplecityapps.recyclerview_fastscroll.views

import android.content.Context
import android.util.AttributeSet
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import kotlin.math.roundToInt

/**
 * The library takes every row to be as tall as the first one on the screen. With rows of different heights its thumb
 * jumps about, stops short of the end and leaves the finger that drags it. Here the thumb's way stands for the rows
 * instead: the thumb at a third of it means that the row at a third of them stands at a third of the screen.
 *
 * In the library's package, which alone reaches the fields of [ScrollPositionState].
 */
class MixedRowsRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FastScrollRecyclerView(context, attrs, defStyleAttr) {

    private companion object {
        /** The whole way, in the pixels of a pretended single row. */
        const val WAY = 1 shl 20
    }

    private val rowManager get() = layoutManager as? LinearLayoutManager
    private val span get() = (layoutManager as? GridLayoutManager)?.spanCount ?: 1
    private val rows get() = ((adapter?.itemCount ?: 0) + span - 1) / span
    private val room get() = height - paddingTop - paddingBottom

    /** The thumb's place on its way, 0 to 1. */
    private fun progress(): Float {
        val manager = rowManager ?: return 0f
        if (!canScrollVertically(-1)) return 0f
        if (!canScrollVertically(1)) return 1f
        val rowsPerPixel = rows.toFloat() / room
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val position = getChildAdapterPosition(child)
            if (position < 0 || position % span != 0) continue
            val top = manager.getDecoratedTop(child) - paddingTop
            val tall = manager.getDecoratedMeasuredHeight(child)
            if (tall <= 0) continue
            // solves position / span + (y - top) / tall = y * rowsPerPixel: down to y lie the rows a thumb at y stands for
            val slope = rowsPerPixel - 1f / tall
            if (slope <= 0f) continue
            val y = (position / span - top.toFloat() / tall) / slope
            if (y < top + tall) return (y / room).coerceIn(0f, 1f)
        }
        return 1f
    }

    override fun updateThumbPosition(state: ScrollPositionState, rowCount: Int) {
        val scrolls = canScrollVertically(-1) || canScrollVertically(1)
        state.rowIndex = 0
        state.rowHeight = if (scrolls) WAY + room else 0
        state.rowTopOffset = paddingTop - (progress() * WAY).roundToInt()
        super.updateThumbPosition(state, 1)
    }

    override fun scrollToPositionAtProgress(touchFraction: Float): String {
        val rows = rows
        val manager = rowManager ?: return ""
        if (rows == 0) return ""
        stopScroll()
        // the library counts the padding into the finger's way, but not into the thumb's
        val way = availableScrollBarHeight.coerceAtLeast(1)
        val progress = ((touchFraction * (height - scrollBarThumbHeight) - paddingTop) / way).coerceIn(0f, 1f)
        val at = progress * rows
        val row = at.toInt().coerceAtMost(rows - 1)
        val like = manager.findViewByPosition(row * span) ?: getChildAt(childCount / 2)
        val tall = like?.let { manager.getDecoratedMeasuredHeight(it) } ?: 0
        // far above the screen at the end: the list then fills the screen with its last rows
        val top = if (progress >= 1f) -room else (progress * room - (at - row) * tall).roundToInt()
        manager.scrollToPositionWithOffset(row * span, top)
        val sections = adapter as? SectionedAdapter ?: return ""
        return sections.getSectionName((at * span).toInt().coerceAtMost(manager.itemCount - 1))
    }
}
