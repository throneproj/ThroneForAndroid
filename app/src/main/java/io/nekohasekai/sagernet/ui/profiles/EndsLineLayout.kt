package io.nekohasekai.sagernet.ui.profiles

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isGone
import io.nekohasekai.sagernet.ktx.dp2px
import kotlin.math.max

/**
 * Two texts on one baseline, one at the start and one at the end. The first gives way (ellipsized) to the second until
 * too little of it is left, or not at all without an ellipsis; the second then takes a line of its own.
 */
class EndsLineLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {

    private val gap = dp2px(10)
    private val least = dp2px(72)
    private val lineGap = dp2px(2)

    private val start get() = getChildAt(0) as TextView
    private val end get() = getChildAt(1) as TextView

    /** The last measure put the second text on its own line. */
    private var split = false

    override fun shouldDelayChildPressedState() = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val bounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
        val content = if (bounded) {
            (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        } else Int.MAX_VALUE / 2
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        fun TextView.upTo(size: Int) = measure(MeasureSpec.makeMeasureSpec(size.coerceAtLeast(0), MeasureSpec.AT_MOST), free)

        if (!start.isGone) start.upTo(content)
        if (!end.isGone) end.upTo(content)
        split = false
        if (!start.isGone && !end.isGone) {
            val left = content - end.measuredWidth - gap
            if (left < start.measuredWidth) {
                split = start.ellipsize == null || left < least
                if (!split) start.upTo(left)
            }
        }
        val startWidth = if (start.isGone) 0 else start.measuredWidth
        val endWidth = if (end.isGone) 0 else end.measuredWidth
        val width = if (split) max(startWidth, endWidth) else startWidth + endWidth + if (startWidth > 0 && endWidth > 0) gap else 0
        val height = if (split) start.measuredHeight + lineGap + end.measuredHeight else lineHeight()
        setMeasuredDimension(
            resolveSize(width + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(height + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    private val shown get() = listOf(start, end).filter { !it.isGone }

    /** Emoji make a text taller than its neighbour. */
    private fun lineHeight(): Int {
        val shown = shown.ifEmpty { return 0 }
        return shown.maxOf { it.baseline } + shown.maxOf { it.measuredHeight - it.baseline }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        fun place(child: View, atStart: Boolean, top: Int) {
            val left = if (atStart != rtl) paddingLeft else r - l - paddingRight - child.measuredWidth
            child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
        }
        if (split) {
            place(start, true, paddingTop)
            place(end, false, paddingTop + start.measuredHeight + lineGap)
            return
        }
        val baseline = shown.maxOfOrNull { it.baseline } ?: return
        for (child in shown) place(child, child === start, paddingTop + baseline - child.baseline)
    }
}
