package io.nekohasekai.sagernet.ui

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.LiveStatsBatch
import io.nekohasekai.sagernet.databinding.LayoutMainBinding
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.dp2pxf
import io.nekohasekai.sagernet.ui.test.TestFormat
import io.nekohasekai.sagernet.widget.ExitIp
import io.nekohasekai.sagernet.widget.LiveChartView
import io.nekohasekai.sagernet.widget.bars
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the connection bar opens: the traffic of the last minutes, the exit, the LAN addresses and the tests. */
class ConnectionPanel(private val activity: MainActivity, main: LayoutMainBinding, onAction: (View) -> Unit) {

    private companion object {
        const val POLL_MS = 500L
        const val WINDOW_MS = 120_000L
        const val TICK_MS = 30_000L
        const val SHOW_MS = 160L
    }

    private val bar = main.connection
    private val scrim = main.connectionScrim
    private val views = main.connectionPanelContent
    private val panel = views.root
    private var job: Job? = null
    private var back: OnBackPressedCallback? = null

    var isOpen = false
        private set

    private val follow = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }

    /** The D-pad left the panel for something it covers. */
    private val focus = ViewTreeObserver.OnGlobalFocusChangeListener { _, view ->
        if (view != null && !view.isInTouchMode && !view.isInside(panel) && !view.isInside(bar)) close()
    }

    init {
        val context = panel.context
        fun row(key: String, label: Int, color: Int, field: Int) = LiveChartView.Row(
            key, activity.getString(label), ContextCompat.getColor(context, color), true, intArrayOf(field),
        )
        views.connectionChart.setup(
            listOf(
                row("down", R.string.live_graph_down, R.color.tint_blue, LiveStatsBatch.PROXY_DOWN),
                row("up", R.string.live_graph_up, R.color.tint_green, LiveStatsBatch.PROXY_UP),
            ),
            listOf(LiveChartView.Column("v", "", dashed = false, wash = true)),
            LiveChartView.rateAxis(context),
        )
        views.connectionChart.apply {
            data = LiveHistory.series
            windowMs = WINDOW_MS
            tickMs = TICK_MS
        }
        val lan = AppCompatResources.getDrawable(context, R.drawable.ic_line_lan)
        lan?.setBounds(0, 0, dp2px(20), dp2px(20))
        views.connectionLanAddresses.setCompoundDrawablesRelative(lan, null, null, null)
        for (action in arrayOf(views.connectionGoToRunning, views.connectionTestSpeed, views.connectionTestServices, views.connectionLiveGraphs)) {
            action.compoundDrawablesRelative[0]?.setBounds(0, 0, dp2px(20), dp2px(20))
            action.setCompoundDrawablesRelative(action.compoundDrawablesRelative[0], null, null, null)
            action.setOnClickListener {
                close()
                onAction(it)
            }
        }
        scrim.setOnClickListener { close() }
    }

    fun toggle() = if (isOpen) close() else open()

    private fun open() {
        if (isOpen) return
        isOpen = true
        render()
        place()
        bar.addOnLayoutChangeListener(follow)
        panel.viewTreeObserver.addOnGlobalFocusChangeListener(focus)
        for (view in arrayOf(scrim, panel)) {
            view.animate().cancel()
            if (!view.isVisible) view.alpha = 0f
            view.isVisible = true
            view.animate().alpha(1f).translationY(0f).setDuration(SHOW_MS).withEndAction(null).start()
        }
        panel.translationY = dp2pxf(12)
        // Added at each opening, so it comes before the callbacks of the screen below.
        back = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = close()
        }.also { activity.onBackPressedDispatcher.addCallback(it) }
        if (!panel.isInTouchMode) panel.post { if (isOpen) views.connectionGoToRunning.requestFocus() }
        job = activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    activity.connection.service?.let { LiveHistory.pull(it) }
                    render()
                    delay(POLL_MS)
                }
            }
        }
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        job?.cancel()
        back?.remove()
        back = null
        bar.removeOnLayoutChangeListener(follow)
        panel.viewTreeObserver.removeOnGlobalFocusChangeListener(focus)
        if (panel.hasFocus()) bar.body.requestFocus()
        for (view in arrayOf(scrim, panel)) {
            view.animate().cancel()
            view.animate().alpha(0f).translationY(if (view === panel) dp2pxf(12) else 0f).setDuration(SHOW_MS)
                .withEndAction { if (!isOpen) view.isVisible = false }.start()
        }
    }

    /** Over the bar, as wide as it, and never under the status bar. */
    private fun place() {
        val from = bar.layoutParams as ViewGroup.MarginLayoutParams
        val to = panel.layoutParams as ViewGroup.MarginLayoutParams
        val top = (ViewCompat.getRootWindowInsets(bar)?.bars()?.top ?: 0) + dp2px(8)
        val bottom = from.bottomMargin + bar.height + dp2px(8)
        if (to.width == bar.width && to.bottomMargin == bottom && to.topMargin == top && to.marginStart == from.marginStart &&
            to.marginEnd == from.marginEnd
        ) return
        to.width = bar.width
        to.topMargin = top
        to.bottomMargin = bottom
        to.marginStart = from.marginStart
        to.marginEnd = from.marginEnd
        panel.post { panel.layoutParams = to }
    }

    private fun render() {
        views.connectionChart.invalidate()
        val info = ExitIp.info
        views.connectionExit.isVisible = info != null
        if (info != null) {
            val known = TestFormat.isCountryCode(info.countryCode)
            val country = if (known) TestFormat.countryName(info.countryCode) else info.country
            val place = listOf(country, info.city).filter { it.isNotBlank() }.distinct().joinToString(", ")
            views.connectionExitPlace.text = listOf(TestFormat.flag(info.countryCode), place).filter { it.isNotEmpty() }.joinToString("\u00A0")
            views.connectionExitIp.text = info.ip
        }
        views.connectionLanAddresses.text = bar.lanAddresses
        views.connectionLanAddresses.isVisible = bar.lanAddresses.isNotEmpty()
    }

    private fun View.isInside(root: View): Boolean {
        var view: View? = this
        while (view != null) {
            if (view === root) return true
            view = view.parent as? View
        }
        return false
    }
}
