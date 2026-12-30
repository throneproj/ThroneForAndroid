package io.nekohasekai.sagernet.widget

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.widget.LinearLayout
import androidx.core.view.children
import androidx.core.view.isGone

/** The button row of a dialog; buttons too wide for one row are stacked, the last one on top, as in alert dialogs. */
class DialogButtonBar(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {

    private var stacked = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    // Decided on every pass, since the labels change while the dialog is open.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limited = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
        stack(limited && rowWidth() > MeasureSpec.getSize(widthMeasureSpec))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun rowWidth(): Int {
        val unlimited = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        return paddingLeft + paddingRight + children.filterNot { it.isGone }.sumOf {
            measureChild(it, unlimited, unlimited)
            val params = it.layoutParams as LayoutParams
            it.measuredWidth + params.marginStart + params.marginEnd
        }
    }

    private fun stack(value: Boolean) {
        if (stacked == value) return
        stacked = value
        orientation = if (value) VERTICAL else HORIZONTAL
        gravity = if (value) Gravity.END else Gravity.CENTER_VERTICAL
        // Reverses the children.
        for (i in childCount - 2 downTo 0) bringChildToFront(getChildAt(i))
    }
}
