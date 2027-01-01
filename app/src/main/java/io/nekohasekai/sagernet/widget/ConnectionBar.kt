package io.nekohasekai.sagernet.widget

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Outline
import android.os.Build
import android.text.format.Formatter
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.core.view.marginStart
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.VpnAuthClient
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.utils.LanAddresses
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.dp2pxf
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.getDimenAttr
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ui.test.LatencyColors
import io.nekohasekai.sagernet.ui.test.TestFormat
import io.nekohasekai.sagernet.utils.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/**
 * The connection at the bottom of the profiles screen: the server's name, below it the state, or while connected the
 * speeds, the exit's flag and the latency, and beside them the start button. MainActivity decides what a tap and a long
 * press on the [body] do.
 */
class ConnectionBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private companion object {
        const val LAN_REFRESH_MS = 3000L

        /** From this much room on, the bar stands at the end side with a fixed width. */
        const val WIDE_DP = 560
        const val WIDE_BAR_DP = 416
        const val SHOW_MS = 180L
    }

    val button: ServiceButton
    val body: View
    private val name: TextView
    private val status: TextView
    private val liveLine: ConnectionLine
    private val down: TextView
    private val up: TextView
    private val lanLine: TextView
    private val flag: TextView
    private val checkProgress: View
    private val latency: TextView

    private val owner get() = context as? LifecycleOwner
    private val corner = context.getDimenAttr(R.attr.cornerBar)
    private val surface = context.getColorAttr(R.attr.floatingBarColor)
    private val toned = context.getColorAttr(R.attr.barTintBlue) != context.getColorAttr(R.attr.onBarColor)
    private val latencyColors by lazy { LatencyColors.text(context, surface) }

    private var pane: GlassPane? = null
    private var source: GlassSource? = null
    private val at = IntArray(2)

    /** The URL test through the running connection, off the main thread. */
    lateinit var urlTest: () -> Int
    lateinit var report: (CharSequence) -> Unit

    /** The bar belongs on this screen; false from the moment it starts to leave. */
    var wanted = false
        private set

    /** Where other devices reach the mixed inbound, one line per local network; empty while they cannot. */
    var lanAddresses = ""
        private set

    private var state = BaseService.State.Idle
    private var stateReported = false
    private var profileId = 0L
    private var nameJob: Job? = null
    private var pollJob: Job? = null
    private var testJob: Job? = null
    private val exitListener = { showExit() }

    init {
        inflate(context, R.layout.layout_connection_bar, this)
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = MaterialShapeDrawable(ShapeAppearanceModel.builder().setAllCornerSizes(corner).build())
            .apply { fillColor = ColorStateList.valueOf(surface) }
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, corner)
        }
        clipToOutline = true
        elevation = dp2pxf(4)
        // Taps between the parts must not reach the list below.
        isClickable = true
        isFocusable = false

        body = findViewById(R.id.connection_body)
        button = findViewById(R.id.connection_button)
        name = findViewById(R.id.connection_name)
        status = findViewById(R.id.connection_status)
        liveLine = findViewById(R.id.connection_line)
        down = findViewById(R.id.connection_down)
        up = findViewById(R.id.connection_up)
        lanLine = findViewById(R.id.connection_lan)
        flag = findViewById(R.id.connection_flag)
        checkProgress = findViewById(R.id.connection_check_progress)
        latency = findViewById(R.id.connection_latency)
        // the widest usual rate, so that a changing number moves neither the other one nor the latency
        val widest = ceil(down.paint.measureText(rate("↓", 950_000))).toInt()
        down.minWidth = widest
        up.minWidth = widest
        liveLine.usualLatency = latency.marginStart + ceil(latency.paint.measureText("888\u00A0ms")).toInt()
        updateSpeed(0, 0)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val room = MeasureSpec.getSize(widthMeasureSpec)
        val width = if (room < dp2px(WIDE_DP)) room else dp2px(WIDE_BAR_DP)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    /** From outside, the D-pad comes to the button first. */
    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
        if (hasFocus() || direction == FOCUS_FORWARD || direction == FOCUS_BACKWARD) super.addFocusables(views, direction, focusableMode)
        else button.addFocusables(views, direction, focusableMode)
    }

    /** Glass over [source], or solid again. */
    fun setGlass(source: GlassSource?) {
        this.source = source
        pane = null
        if (source != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            pane = GlassPane(context, source, ColorUtils.setAlphaComponent(surface, Theme.GLASS_TINT), corner)
        }
        background.alpha = if (pane == null) 255 else 0
        setWillNotDraw(pane == null)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pane = pane ?: return
        val source = source ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !canvas.isHardwareAccelerated) return
        source.getLocationInWindow(at)
        val x = at[0]
        val y = at[1]
        getLocationInWindow(at)
        pane.draw(canvas, at[0] - x - translationX.toInt(), at[1] - y - translationY.toInt(), width, height)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ExitIp.listener = exitListener
        showExit()
        val owner = owner ?: return
        pollJob = owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VpnAuthClient.state.map { it?.connected.orEmpty() }.distinctUntilChanged()
                        .collect { if (it.isNotEmpty()) ExitIp.tunnelUp() }
                }
                // Polled: no public callback tells when the phone's own hotspot starts or stops.
                while (true) {
                    showLan()
                    delay(LAN_REFRESH_MS)
                }
            }
        }
    }

    // A rotation keeps the lookup; a destroyed activity drops it, since the service may restart unseen meanwhile.
    override fun onDetachedFromWindow() {
        if (ExitIp.listener === exitListener) ExitIp.listener = null
        if ((context as? Activity)?.isChangingConfigurations != true) ExitIp.clear()
        pollJob?.cancel()
        pollJob = null
        super.onDetachedFromWindow()
    }

    fun setShown(show: Boolean, animate: Boolean) {
        if (wanted == show && (show == isVisible || !show)) return
        wanted = show
        animate().cancel()
        val away = dp2pxf(24)
        if (!animate || !isLaidOut) {
            isVisible = show
            alpha = 1f
            translationY = 0f
        } else if (show) {
            if (!isVisible) {
                alpha = 0f
                translationY = away
            }
            isVisible = true
            animate().alpha(1f).translationY(0f).setDuration(SHOW_MS).withEndAction(null).start()
        } else {
            animate().alpha(0f).translationY(away).setDuration(SHOW_MS).withEndAction {
                if (!wanted) isVisible = false
            }.start()
        }
    }

    // ------------------------------------------------------------------------------------------------ state

    /** The profile the service runs, or would start. */
    fun showProfile(id: Long) {
        if (id != profileId) resetTest()
        profileId = id
        refreshName()
    }

    fun refreshName() {
        nameJob?.cancel()
        val id = profileId
        nameJob = owner?.lifecycleScope?.launch {
            val text = withContext(Dispatchers.IO) { if (id > 0L) ProfileManager.getProfile(id)?.displayName() else null }
            name.text = text ?: context.getString(R.string.widget_no_profile)
        }
    }

    /** [pausedOn] is the network that paused the service, "" when none did. */
    fun changeState(state: BaseService.State, pausedOn: String, animate: Boolean) {
        // A pause repeats Stopped, which the button already shows.
        if (state != this.state || !animate) button.changeState(state, animate)
        if (state != this.state) resetTest()
        this.state = state
        val connected = state == BaseService.State.Connected
        when {
            connected -> ExitIp.ensure()
            // A new main window reports Idle before its service connection knows better: the lookup stays.
            state != BaseService.State.Idle || stateReported -> ExitIp.clear()
        }
        stateReported = true
        liveLine.isVisible = connected
        status.isVisible = !connected
        body.isLongClickable = connected
        // What a screen reader says that a tap and a long press do.
        ViewCompat.replaceAccessibilityAction(
            body, AccessibilityActionCompat.ACTION_CLICK, if (connected) context.getText(R.string.connection_test) else null, null
        )
        ViewCompat.replaceAccessibilityAction(
            body, AccessibilityActionCompat.ACTION_LONG_CLICK, if (connected) context.getText(R.string.profiles_more_options) else null, null
        )
        if (!connected) {
            updateSpeed(0, 0)
            status.text = when {
                pausedOn.isNotEmpty() -> context.getString(R.string.network_actions_paused, pausedOn)
                state == BaseService.State.Connecting -> context.getText(R.string.connecting)
                state == BaseService.State.Stopping -> context.getText(R.string.stopping)
                else -> context.getText(R.string.not_connected)
            }
        }
        showExit()
        owner?.lifecycleScope?.launch { showLan() }
    }

    private fun rate(arrow: String, value: Long) =
        "$arrow\u2009" + context.getString(R.string.speed, Formatter.formatShortFileSize(context, value))

    fun updateSpeed(txRate: Long, rxRate: Long) {
        down.text = rate("↓", rxRate)
        up.text = rate("↑", txRate)
    }

    /**
     * runningCountryInfo (mainwindow_view.cpp:151-165): the exit's flag. Hidden while exit_country_lookup is off:
     * ExitIp then holds no result and runs no lookup, a test's refresh() included.
     */
    private fun showExit() {
        val info = ExitIp.info?.takeIf { state == BaseService.State.Connected }
        val text = info?.let { TestFormat.flag(it.countryCode) }.orEmpty()
        flag.text = text
        flag.isVisible = text.isNotEmpty()
        flag.contentDescription = info?.let { TestFormat.countryName(it.countryCode) }
        flag.alpha = if (ExitIp.refreshing) 0.5f else 1f
    }

    /** label_inbound (mainwindow_view.cpp:343-352), on every local network the phone is on. */
    private suspend fun showLan() {
        val text = if (state == BaseService.State.Connected) withContext(Dispatchers.IO) { readLan() } else ""
        lanAddresses = if (state == BaseService.State.Connected) text else ""
        val line = lanAddresses.replace("\n", " · ")
        if (lanLine.text.toString() != line) lanLine.text = line
        lanLine.isVisible = line.isNotEmpty()
    }

    private fun readLan(): String {
        if (DataStore.mixedInboundDisabled || !DataStore.allowLanAccess) return ""
        val port = DataStore.inboundSocksPort
        val entries = LanAddresses.list(DataStore.inboundAddress)
        entries.singleOrNull()?.let { return context.getString(R.string.stats_mixed, "${it.ip}:$port") }
        return entries.joinToString("\n") { "${context.getString(it.network)}: ${it.ip}:$port" }
    }

    // ------------------------------------------------------------------------------------------------ test

    private fun resetTest() {
        testJob?.cancel()
        testJob = null
        showTest(testing = false, null)
    }

    private fun showTest(testing: Boolean, elapsed: Int?) {
        checkProgress.isVisible = testing
        latency.isVisible = !testing && elapsed != null
        val text = when {
            elapsed == null -> ""
            elapsed > 0 -> "$elapsed\u00A0ms"
            else -> TestFormat.latency(context, elapsed)
        }
        latency.text = text
        if (elapsed != null && toned) latency.setTextColor(latencyColors.of(elapsed))
    }

    fun testConnection() {
        if (testJob?.isActive == true) return
        showTest(testing = true, null)
        testJob = owner?.lifecycleScope?.launch {
            val result = withContext(Dispatchers.IO) { runCatching { urlTest() } }
            val elapsed = result.getOrNull()
            showTest(testing = false, elapsed)
            fun hint(@StringRes text: Int) = report(context.getText(text))
            when (elapsed) {
                ProxyEntity.LATENCY_STALLED -> hint(R.string.test_stalls_hint)
                ProxyEntity.LATENCY_INCONCLUSIVE -> hint(R.string.test_unknown_hint)
            }
            result.exceptionOrNull()?.let {
                Logs.w(it.toString())
                report(context.getString(R.string.connection_test_error, it.readableMessage))
            }
            // After the test, not beside it: one request at a time through the running connection.
            ExitIp.refresh()
        }
    }
}
