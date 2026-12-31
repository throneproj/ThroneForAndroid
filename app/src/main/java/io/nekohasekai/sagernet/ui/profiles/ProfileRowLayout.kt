package io.nekohasekai.sagernet.ui.profiles

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import io.nekohasekai.sagernet.R

/**
 * One profile's row or tile. In a grid the shorter cards get the exact height of their tallest neighbour: the texts then
 * fill it, and the space among them moves the last line to the bottom.
 */
class ProfileRowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.EXACTLY) return
        val texts = findViewById<View>(R.id.texts)
        texts.measure(
            MeasureSpec.makeMeasureSpec(texts.measuredWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY),
        )
    }
}
