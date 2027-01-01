package io.nekohasekai.sagernet.widget

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.isVisible
import androidx.core.view.updatePaddingRelative
import com.google.android.material.tabs.TabLayout
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.getDimenAttr
import io.nekohasekai.sagernet.utils.Theme
import kotlin.math.max
import kotlin.math.min

/**
 * The content under the bars is a sheet with rounded top corners: the bar's colour fills the two pieces cut from it,
 * drawn over the content by the parent's overlay.
 */
private class SheetCorners(color: Int, private val radius: Float) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val path = Path()
    private var left = radius
    private var right = radius

    /** The radii, smaller where a folder tab meets the corner. */
    fun setRadii(left: Float, right: Float) {
        if (left == this.left && right == this.right) return
        this.left = left
        this.right = right
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        path.rewind()
        for (side in 0..1) {
            val r = min(if (side == 0) left else right, radius)
            if (r <= 0f) continue
            val x = (if (side == 0) b.left else b.right).toFloat()
            val dir = if (side == 0) 1f else -1f
            val top = b.top.toFloat()
            path.moveTo(x, top)
            path.lineTo(x + dir * r, top)
            path.cubicTo(x + dir * r * CURVE, top, x, top + r * CURVE, x, top + r)
            path.close()
        }
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object {
        /** A quarter circle as one cubic, measured from the corner. */
        const val CURVE = 1f - 0.5523f
    }
}

/** Rounds the sheet under the last visible of [bars], which are stacked in the same parent. */
fun roundSheetBelow(vararg bars: View, tabs: FolderTabLayout? = null) {
    val first = bars.first()
    val parent = first.parent as? ViewGroup ?: return
    if (Theme.glass && parent is ProfilesLayout) return
    if (first.getTag(R.id.sheet_corners) != null) return
    val radius = first.context.getDimenAttr(R.attr.cornerSheet)
    val corners = SheetCorners(first.context.getColorAttr(R.attr.barColor), radius)
    first.setTag(R.id.sheet_corners, corners)
    parent.overlay.add(corners)
    val follow = ViewTreeObserver.OnPreDrawListener {
        val bar = bars.lastOrNull { it.isVisible } ?: first
        val y = bar.bottom + bar.translationY.toInt()
        corners.setBounds(bar.left, y, bar.right, y + radius.toInt())
        val folder = tabs?.takeIf { it.isShown }
        corners.setRadii(folder?.roomBefore(radius) ?: radius, folder?.roomAfter(radius) ?: radius)
        true
    }
    first.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = v.viewTreeObserver.addOnPreDrawListener(follow)
        override fun onViewDetachedFromWindow(v: View) = v.viewTreeObserver.removeOnPreDrawListener(follow)
    })
    if (first.isAttachedToWindow) first.viewTreeObserver.addOnPreDrawListener(follow)
}

/** The selected group's tab is a folder tab that opens into the sheet below the strip. */
class FolderTabLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = R.attr.tabStyle,
) : TabLayout(context, attrs, defStyleAttr) {

    private val folder = FolderShape(resources.displayMetrics.density, context.getDimenAttr(R.attr.cornerSheet))

    init {
        // Its tabs take the focus, not the strip (a scroll view) itself.
        isFocusable = false
        if (Theme.glass) {
            // No sheet begins under glass: a line marks the group instead.
            setSelectedTabIndicatorGravity(INDICATOR_GRAVITY_BOTTOM)
            isTabIndicatorFullWidth = false
            setSelectedTabIndicator(R.drawable.tab_line)
            setSelectedTabIndicatorColor(context.getColorAttr(R.attr.colorPrimary))
        } else {
            setSelectedTabIndicatorGravity(INDICATOR_GRAVITY_STRETCH)
            isTabIndicatorFullWidth = true
            setSelectedTabIndicator(folder)
            // room for the last tab's flare
            getChildAt(0).updatePaddingRelative(end = folder.flare.toInt())
        }
    }

    /** What the folder leaves of [room] at the strip's left end. */
    fun roomBefore(room: Float): Float {
        val left = this.left + folder.bounds.left - scrollX - folder.flare
        val right = left + folder.bounds.width() + 2 * folder.flare
        return if (folder.bounds.isEmpty || right <= 0) room else max(0f, min(room, left))
    }

    fun roomAfter(room: Float): Float {
        val end = (parent as View).width
        val right = this.left + folder.bounds.right - scrollX + folder.flare
        val left = right - folder.bounds.width() - 2 * folder.flare
        return if (folder.bounds.isEmpty || left >= end) room else max(0f, min(room, end - right))
    }

    private class FolderShape(density: Float, sheet: Float) : Drawable() {
        val flare = sheet / 2
        private val round = sheet * 5 / 8
        private val inset = 5 * density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()

        override fun draw(canvas: Canvas) {
            val l = bounds.left.toFloat()
            val r = bounds.right.toFloat()
            val t = bounds.top + inset
            val b = bounds.bottom.toFloat()
            path.rewind()
            path.moveTo(l - flare, b)
            path.quadTo(l, b, l, b - flare)
            path.lineTo(l, t + round)
            path.quadTo(l, t, l + round, t)
            path.lineTo(r - round, t)
            path.quadTo(r, t, r, t + round)
            path.lineTo(r, b - flare)
            path.quadTo(r, b, r + flare, b)
            path.close()
            canvas.drawPath(path, paint)
        }

        override fun setTintList(tint: ColorStateList?) {
            paint.color = tint?.defaultColor ?: return
            invalidateSelf()
        }

        override fun getIntrinsicHeight() = (2 * inset).toInt()
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
