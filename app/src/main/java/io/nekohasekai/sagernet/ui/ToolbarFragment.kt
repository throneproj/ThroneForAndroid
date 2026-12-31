package io.nekohasekai.sagernet.ui

import android.graphics.Rect
import android.os.Bundle
import android.view.FocusFinder
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.Toolbar
import androidx.core.view.children
import androidx.fragment.app.Fragment
import com.google.android.material.appbar.AppBarLayout
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.widget.applyTopInset
import io.nekohasekai.sagernet.ktx.openNavigation

open class ToolbarFragment : Fragment {

    constructor() : super()
    constructor(contentLayoutId: Int) : super(contentLayoutId)

    // Null when the layout has no toolbar or the view is not created yet
    var toolbar: Toolbar? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<AppBarLayout>(R.id.appbar)?.applyTopInset()
        toolbar = view.findViewById(R.id.toolbar)
        toolbar?.setNavigationIcon(R.drawable.ic_navigation_menu)
        toolbar?.setNavigationContentDescription(R.string.navigation_open_drawer)
        toolbar?.setNavigationOnClickListener {
            (activity as? MainActivity)?.binding?.drawerLayout?.openNavigation()
        }
    }

    /** The next view for an arrow key; sideways only within the toolbar, the tabs or the list, whichever has the focus. */
    fun focusTarget(direction: Int): View? {
        val root = view as? ViewGroup ?: return null
        val focused = root.findFocus() ?: return null
        val sideways = direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT
        val parts = root.findViewById<View>(R.id.appbar)?.parent as? ViewGroup
        val part = parts?.children?.firstOrNull { sideways && it.hasFocus() } as? ViewGroup ?: root
        return FocusFinder.getInstance().findNextFocus(part, focused, direction)?.takeIf { it.getGlobalVisibleRect(Rect()) }
    }

    /** Stops a sideways key at the edge: Android's search would go on elsewhere, or make a pager lay out again and drop the focus. */
    open fun onKeyDown(ketCode: Int, event: KeyEvent): Boolean {
        val direction = when (ketCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            else -> return false
        }
        return view?.hasFocus() == true && focusTarget(direction) == null
    }
}
