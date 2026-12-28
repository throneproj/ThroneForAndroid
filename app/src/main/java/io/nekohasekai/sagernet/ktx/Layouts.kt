package io.nekohasekai.sagernet.ktx

import android.animation.ValueAnimator
import android.os.Build
import android.provider.Settings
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

}
