package io.nekohasekai.sagernet.ktx

import android.animation.ValueAnimator
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.core.content.getSystemService
import androidx.core.view.GravityCompat
import androidx.core.view.doOnNextLayout
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.simplecityapps.recyclerview_fastscroll.interfaces.OnFastScrollStateChangeListener
import com.simplecityapps.recyclerview_fastscroll.views.FastScrollRecyclerView

/**
 * The system's "Remove animations". Animators already honour it; Scroller-driven motion (drawers, pager switches,
 * smooth scrolls) does not, so those ask here.
 */
fun animationsEnabled(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
    ValueAnimator.areAnimatorsEnabled()
} else {
    Settings.Global.getFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
}

/**
 * A smooth scroll passes every row on its way at a fixed speed, seconds in a long list: a target more than two screens
 * away is approached with a jump, and only the last two screens are animated.
 */
fun RecyclerView.scrollToPositionAnimated(position: Int) {
    val rows = layoutManager as? LinearLayoutManager
    val first = rows?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
    val last = rows?.findLastVisibleItemPosition() ?: RecyclerView.NO_POSITION
    if (!animationsEnabled() || first == RecyclerView.NO_POSITION) {
        scrollToPosition(position)
        return
    }
    val near = 2 * (last - first + 1)
    val landing = when {
        position > last + near -> position - near
        position < first - near -> position + near
        else -> null
    }
    if (landing == null) {
        smoothScrollToPosition(position)
    } else {
        scrollToPosition(landing)
        doOnNextLayout { smoothScrollToPosition(position) }
    }
}

/**
 * Dragging the list or its fast scroll thumb puts the keyboard away. The search field also loses the focus, or a
 * SearchView would open the keyboard again after every menu or dialog; an empty one keeps it, since it closes without.
 */
fun RecyclerView.hideKeyboardOnDrag() {
    fun hide() {
        context.getSystemService<InputMethodManager>()?.hideSoftInputFromWindow(windowToken, 0)
        (rootView.findFocus() as? EditText)?.takeIf { it.text.isNotEmpty() }?.clearFocus()
    }
    addOnScrollListener(object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_DRAGGING) hide()
        }
    })
    (this as? FastScrollRecyclerView)?.setOnFastScrollStateChangeListener(object : OnFastScrollStateChangeListener {
        override fun onFastScrollStart() = hide()
        override fun onFastScrollStop() = Unit
    })
}

/** Sideways from a row through its own buttons and back, in the order of [views]: the D-pad finds none inside the focused row. */
fun linkSideways(views: List<View>) {
    val rtl = views.first().resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
    views.zipWithNext { before, after ->
        if (rtl) {
            before.nextFocusLeftId = after.id
            after.nextFocusRightId = before.id
        } else {
            before.nextFocusRightId = after.id
            after.nextFocusLeftId = before.id
        }
    }
}

/** Arrow keys enter a row of [linkSideways] as a whole: its buttons can be the nearer target and would keep the focus in their column. */
private fun RecyclerView.LayoutManager.addRowFocusables(views: ArrayList<View>, direction: Int, mode: Int): Boolean {
    if (direction == View.FOCUS_FORWARD || direction == View.FOCUS_BACKWARD) return false
    val before = views.size
    for (i in 0 until childCount) {
        val row = getChildAt(i) ?: continue
        val own = ArrayList<View>()
        row.addFocusables(own, direction, mode)
        val linked = row.nextFocusLeftId != View.NO_ID || row.nextFocusRightId != View.NO_ID
        if (linked && row in own) views.add(row) else views.addAll(own)
    }
    return views.size > before
}

/** A held arrow key outruns the smooth scroll: a focused [row] out of sight would go with the next layout, and the focus with it. */
private fun RecyclerView.mustJumpTo(row: View): Boolean {
    if (row.top < height && row.bottom > 0) return false
    stopScroll()
    return true
}

fun DrawerLayout.openNavigation() = openDrawer(GravityCompat.START, animationsEnabled())

fun DrawerLayout.closeNavigation() = closeDrawer(GravityCompat.START, animationsEnabled())

class FixedLinearLayoutManager(val recyclerView: RecyclerView) :
    LinearLayoutManager(recyclerView.context, RecyclerView.VERTICAL, false) {

    override fun onLayoutChildren(recycler: RecyclerView.Recycler?, state: RecyclerView.State?) {
        try {
            super.onLayoutChildren(recycler, state)
        } catch (ignored: IndexOutOfBoundsException) {
        }
    }

    override fun supportsPredictiveItemAnimations(): Boolean {
        return false
    }

    override fun onAddFocusables(recyclerView: RecyclerView, views: ArrayList<View>, direction: Int, focusableMode: Int) =
        addRowFocusables(views, direction, focusableMode)

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView, child: View, rect: Rect, immediate: Boolean, focusedChildVisible: Boolean
    ) = super.requestChildRectangleOnScreen(parent, child, rect, immediate || parent.mustJumpTo(child), focusedChildVisible)

}

class FixedGridLayoutManager(val recyclerView: RecyclerView, spanCount: Int) :
    GridLayoutManager(recyclerView.context, spanCount) {

    override fun onLayoutChildren(recycler: RecyclerView.Recycler?, state: RecyclerView.State?) {
        try {
            super.onLayoutChildren(recycler, state)
        } catch (ignored: IndexOutOfBoundsException) {
        }
    }

    override fun supportsPredictiveItemAnimations(): Boolean {
        return false
    }

    override fun onAddFocusables(recyclerView: RecyclerView, views: ArrayList<View>, direction: Int, focusableMode: Int) =
        addRowFocusables(views, direction, focusableMode)

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView, child: View, rect: Rect, immediate: Boolean, focusedChildVisible: Boolean
    ) = super.requestChildRectangleOnScreen(parent, child, rect, immediate || parent.mustJumpTo(child), focusedChildVisible)

}
