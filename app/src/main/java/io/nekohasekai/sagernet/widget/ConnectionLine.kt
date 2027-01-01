package io.nekohasekai.sagernet.widget

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isGone
import io.nekohasekai.sagernet.ktx.dp2px
import kotlin.math.max

/**
 * The [ConnectionBar]'s speeds at the start, and at the end its flag and latency. Where they do not all fit, the flag
 * gives way first, then the flag and the latency take a line of their own.
 */
class ConnectionLine @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {

    private val gap = dp2px(10)
    private val hidden = Rect()
    private val speeds get() = getChildAt(0)
    private val check get() = getChildAt(1) as ViewGroup

    /** The last measure put the flag and the latency on their own line. */
    private var split = false

    /** The width of a usual latency, which the line keeps free from the start: a test then does not change the lines. */
    var usualLatency = 0

    override fun shouldDelayChildPressedState() = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val most = MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        speeds.measure(most, free)
        check.measure(most, free)
        fun fits(taken: Int) = taken == 0 || speeds.measuredWidth + gap + taken <= width
        val flag = check.getChildAt(0)
        val flagWidth = if (flag.isGone) 0 else flag.measuredWidth
        val latency = if (check.measuredWidth == 0) 0 else max(check.measuredWidth - flagWidth, usualLatency)
        split = !fits(latency)
        flag.clipBounds = if (split || fits(flagWidth + latency)) null else hidden
        setMeasuredDimension(
            width,
            if (split) speeds.measuredHeight + check.measuredHeight else max(speeds.measuredHeight, check.measuredHeight),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        fun place(child: View, atStart: Boolean, top: Int) {
            val left = if (atStart != rtl) 0 else r - l - child.measuredWidth
            child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
        }
        if (split) {
            place(speeds, true, 0)
            place(check, false, speeds.measuredHeight)
        } else {
            place(speeds, true, (b - t - speeds.measuredHeight) / 2)
            place(check, false, (b - t - check.measuredHeight) / 2)
        }
    }
}
