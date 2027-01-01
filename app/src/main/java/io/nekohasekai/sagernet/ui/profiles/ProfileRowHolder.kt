package io.nekohasekai.sagernet.ui.profiles

import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.preference.PreferenceDataStore
import androidx.recyclerview.widget.RecyclerView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.ktx.alert
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.linkSideways
import io.nekohasekai.sagernet.ktx.tryToShow
import io.nekohasekai.sagernet.ui.test.LatencyColors
import io.nekohasekai.sagernet.ui.test.RowPhase
import io.nekohasekai.sagernet.ui.test.ServiceCheckDialog
import io.nekohasekai.sagernet.ui.test.ServiceResults
import io.nekohasekai.sagernet.ui.test.TestFormat
import moe.matsuri.nb4a.Protocols
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The texts of one row, computed apart from the views, as far as the group's visible_columns show them: the latency or
 * the live test phase beside the name (Profile::DisplayLatency), the exit IP (DisplayExitIP), the speeds (DisplaySpeed),
 * the service icons of show_services, the Android-only `test_error` of a failed test, the type, address and traffic. A
 * [brief] row (compactProfileRows) is one line, the name with the latency and the exit flag, until there are speeds or
 * services to show: its result still opens the error.
 */
internal class RowContent(
    val result: CharSequence,
    val resultDescription: String?,
    val speeds: String,
    val speedsDescription: String?,
    val exitIp: String,
    val exitIpDescription: String?,
    val services: CharSequence,
    val servicesDescription: String?,
    /** Queued for a running test: the results are dimmed. */
    val dimmed: Boolean,
    val testing: Boolean,
    val traffic: String,
    val trafficDescription: String?,
    val address: String,
    val error: String?,
    /** What a tap on the result opens: [error], else why a no-network result says nothing (the desktop's tooltip). */
    val detail: String?,
    val brief: Boolean,
) {
    /** One result item: [spoken] stands in for its symbols; [ltr] text keeps its order in a right-to-left line. */
    private class Item(val text: String, @ColorInt val color: Int?, val spoken: String, val ltr: Boolean)

    companion object {
        private const val LRO = "‭"
        private const val PDF = "‬"
        private const val NBSP = " "

        /** Between items, where the line may break. */
        private const val GAP = "  "

        /** A core rate: "34.13Mbps". */
        private val RATE = Regex("""(\d+(?:\.\d+)?)\s*([KMG]bps)""", RegexOption.IGNORE_CASE)

        fun of(context: Context, profile: ProxyEntity, adapter: ProfileListAdapter, selected: Boolean): RowContent {
            val secondary = context.getColorAttr(android.R.attr.textColorSecondary)
            val brief = adapter.isCompactRow
            val columns = adapter.visibleColumns
            val showSpeed = columns and ProxyGroup.VisibleColumns.SPEED != 0
            val showTraffic = !brief && columns and ProxyGroup.VisibleColumns.TRAFFIC != 0 && profile.rx + profile.tx != 0L
            val up = Formatter.formatShortFileSize(context, profile.tx)
            val down = Formatter.formatShortFileSize(context, profile.rx)
            val address = if (!brief && adapter.host?.alwaysShowAddress == true && profile.outbound.name.isNotBlank()) {
                profile.displayAddress()
            } else ""

            val phase = adapter.phaseOf(profile.id)
            val items = ArrayList<Item>()
            // a running test shows in the latency's place, whichever test it is
            if (phase == RowPhase.TESTING) {
                val testing = context.getString(R.string.connection_test_testing)
                items += Item(testing, null, testing, ltr = false)
            } else if (columns and ProxyGroup.VisibleColumns.LATENCY != 0) {
                latency(context, profile, adapter.latencyColors(context, selected))?.let { items += it }
            }
            val speeds = if (showSpeed) speeds(context, profile.dlSpeed, profile.ulSpeed, secondary) else null

            var exitIp = ""
            var exitIpDescription: String? = null
            val country = profile.testCountry.orEmpty()
            val ip = profile.ipOut.orEmpty()
            if (columns and ProxyGroup.VisibleColumns.EXIT_IP != 0 && (country.isNotEmpty() || ip.isNotEmpty())) {
                val flag = TestFormat.flag(country).ifEmpty { country }
                val spokenCountry = TestFormat.countryName(country)
                if (brief) {
                    if (flag.isNotEmpty()) items += Item(flag, null, spokenCountry, ltr = true)
                } else {
                    exitIp = LRO + listOf(flag, ip).filter { it.isNotEmpty() }.joinToString(NBSP)
                    exitIpDescription = listOfNotNull(
                        spokenCountry.takeIf { it.isNotEmpty() },
                        ip.takeIf { it.isNotEmpty() }?.let { context.getString(R.string.profile_row_ip, it) },
                    ).joinToString(", ")
                }
            }
            if (items.isEmpty() && phase == RowPhase.QUEUED) {
                val queued = context.getString(R.string.profiles_test_queued)
                items += Item(queued, null, queued, ltr = false)
            }

            val result = SpannableStringBuilder()
            var overridden = false
            items.forEachIndexed { index, item ->
                if (index > 0) result.append(GAP)
                // numbers and arrows keep their order in a right-to-left line; translated words stay out of it
                if (item.ltr != overridden) {
                    result.append(if (item.ltr) LRO else PDF)
                    overridden = item.ltr
                }
                if (item.color == null) {
                    result.append(item.text)
                } else {
                    result.append(item.text, ForegroundColorSpan(item.color), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }

            val error = if (phase == null) profile.testError?.takeIf { it.isNotBlank() } else null
            val hint = when {
                phase != null || columns and ProxyGroup.VisibleColumns.LATENCY == 0 -> 0
                profile.latency == ProxyEntity.LATENCY_INCONCLUSIVE -> R.string.test_unknown_hint
                profile.latency == ProxyEntity.LATENCY_STALLED -> R.string.test_stalls_hint
                else -> 0
            }
            // ProfilesTableModel ServiceItemsRole: the stored check's icons, as the group shows them
            val checks = if (adapter.showServices) ServiceResults.shown(profile.serviceChecks) else emptyList()
            return RowContent(
                result = result,
                resultDescription = items.joinToString(", ") { it.spoken }.ifEmpty { null },
                speeds = speeds?.let { LRO + it.text }.orEmpty(),
                speedsDescription = speeds?.spoken,
                exitIp = exitIp,
                exitIpDescription = exitIpDescription,
                services = if (checks.isEmpty()) "" else ServiceResults.iconStrip(context, checks),
                servicesDescription = if (checks.isEmpty()) null else ServiceResults.spoken(context, checks),
                dimmed = phase == RowPhase.QUEUED,
                testing = phase == RowPhase.TESTING,
                traffic = if (showTraffic) context.getString(R.string.traffic, up, down) else "",
                trafficDescription = if (showTraffic) context.getString(R.string.profile_row_traffic, up, down) else null,
                address = address,
                error = error,
                detail = error ?: if (hint != 0) context.getString(hint) else null,
                brief = brief,
            )
        }

        /**
         * Profile::DisplayLatency in the latency colour: "135 ms", or the verdict of a failed, connect-only, stalled
         * or no-network test; null while untested.
         */
        private fun latency(context: Context, profile: ProxyEntity, colors: LatencyColors): Item? {
            val latency = profile.latency
            if (latency == 0) return null
            val color = colors.of(latency)
            if (latency > 0) return Item("$latency${NBSP}ms", color, "$latency ms", ltr = true)
            val verdict = TestFormat.latency(context, latency)
            return Item(verdict, color, verdict, ltr = false)
        }

        /**
         * Profile::DisplaySpeed: "↓34.1 ↑11.6 Mbps", three significant digits and one unit when both rates share it;
         * a failed test's "N/A" stays.
         */
        private fun speeds(context: Context, dl: String?, ul: String?, @ColorInt color: Int): Item? {
            fun parse(text: String?): Pair<String, String>? {
                if (text.isNullOrEmpty()) return null
                val match = RATE.matchEntire(text.trim()) ?: return text to ""
                val value = BigDecimal(match.groupValues[1])
                val decimals = when {
                    value >= BigDecimal(100) -> 0
                    value >= BigDecimal.TEN -> 1
                    else -> 2
                }
                return value.setScale(decimals, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() to
                    match.groupValues[2]
            }

            val down = parse(dl)
            val up = parse(ul)
            if (down == null && up == null) return null
            val shared = down != null && up != null && down.second.isNotEmpty() && down.second == up.second
            fun part(arrow: String, rate: Pair<String, String>, unit: Boolean) =
                arrow + rate.first + if (unit && rate.second.isNotEmpty()) NBSP + rate.second else ""

            val text = listOfNotNull(down?.let { part("↓", it, !shared) }, up?.let { part("↑", it, true) })
                .joinToString(NBSP)
            val spoken = listOfNotNull(
                down?.let { context.getString(R.string.profile_row_download, "${it.first} ${it.second}".trim()) },
                up?.let { context.getString(R.string.profile_row_upload, "${it.first} ${it.second}".trim()) },
            ).joinToString(", ")
            return Item(text, color, spoken, ltr = true)
        }
    }
}

/**
 * The type text of a row (ProfilesTableModel.cpp ColType): the type, then the security in parentheses while
 * show_config_security is on, e.g. "HTTP (TLS)". Both settings it reads are cached until either is written.
 */
private object TypeLabel : OnPreferenceDataStoreChangeListener {
    private class Flags(val showSecurity: Boolean, val skipCert: Boolean)

    @Volatile
    private var flags: Flags? = null

    init {
        DataStore.configurationStore.registerChangeListener(this)
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key == SettingsRegistry.SHOW_CONFIG_SECURITY.key || key == SettingsRegistry.SKIP_CERT.key) flags = null
    }

    fun of(profile: ProxyEntity): String {
        val current = flags ?: Flags(
            SettingsRegistry.SHOW_CONFIG_SECURITY.read(DataStore.configurationStore),
            DataStore.skipCert,
        ).also { flags = it }
        val type = profile.displayType()
        if (!current.showSecurity) return type
        val security = profile.outbound.displaySecurity(current.skipCert)
        return if (security.isEmpty()) type else "$type ($security)"
    }
}

/** A start icon on the first line of [text]; a TextView would centre it over all of them. */
private class FirstLineIcon(private val text: TextView, icon: Drawable, width: Int, height: Int) : DrawableWrapper(icon) {
    init {
        setBounds(0, 0, width, height)
    }

    override fun draw(canvas: Canvas) {
        val lines = text.layout ?: return
        val up = (lines.height - lines.getLineBottom(0)) / 2f
        canvas.translate(0f, -up)
        super.draw(canvas)
        canvas.translate(0f, up)
    }
}

internal class ProfileRowHolder(view: View, private val adapter: ProfileListAdapter) :
    RecyclerView.ViewHolder(view) {

    private val selectCheck: CheckBox = view.findViewById(R.id.select_check)
    private val name: TextView = view.findViewById(R.id.profile_name)
    private val moreButton: View = view.findViewById(R.id.more)
    private val result: TextView = view.findViewById(R.id.profile_result)
    private val testProgress: View? = view.findViewById(R.id.test_progress)
    private val address: TextView = view.findViewById(R.id.profile_address)
    /** The type of a tile, beside the latency. */
    private val tileType: TextView? = view.findViewById(R.id.profile_type)
    private val upperLine: View = view.findViewById(R.id.upper_line)
    private val upperStart: TextView = view.findViewById(R.id.upper_start)
    private val upperEnd: TextView = view.findViewById(R.id.upper_end)
    private val services: TextView = view.findViewById(R.id.profile_services)
    private val error: TextView = view.findViewById(R.id.profile_error)
    private val lowerLine: View = view.findViewById(R.id.lower_line)
    private val lowerStart: TextView = view.findViewById(R.id.lower_start)
    private val lowerEnd: TextView = view.findViewById(R.id.lower_end)

    /** For [RowDecor]: the selected profile, or while ticking rows a ticked one. */
    var washed = false
        private set

    /** The row is under the finger: it hides the ones it passes. */
    var lifted = false
        set(value) {
            if (field == value) return
            field = value
            itemView.setBackgroundResource(if (value) R.drawable.bg_profile_row_lifted else R.drawable.bg_profile_row)
        }

    lateinit var profile: ProxyEntity
        private set

    /** The row's profile is still loading: the card is blank and ignores taps. */
    var placeholder = false
        private set

    /** The bound profile, null while [placeholder] or before the first bind. */
    val boundProfile: ProxyEntity? get() = if (placeholder || !::profile.isInitialized) null else profile

    /** [profile]'s texts are bound, so a state change alone rebinds only the state; false after a recycle. */
    var contentBound = false
        private set
    var boundTx = Long.MIN_VALUE
        private set
    var boundRx = Long.MIN_VALUE
        private set

    private var detail: String? = null

    init {
        view.setOnClickListener {
            boundProfile?.let { adapter.host?.onRowClick(it) }
        }
        view.setOnLongClickListener { v ->
            val profile = boundProfile
            profile != null && adapter.host?.onRowLongClick(this, profile, v.isInTouchMode) == true
        }
        moreButton.setOnClickListener { button ->
            boundProfile?.let { adapter.host?.itemMenu?.showMenu(button, it, adapter) }
        }
        // Only the result opens the error; the error line and exit IP select the profile like the rest of the card.
        result.setOnClickListener {
            detail?.let { text -> it.context.alert(text).tryToShow() }
        }
        services.setOnClickListener {
            val profile = boundProfile ?: return@setOnClickListener
            ServiceCheckDialog.show(it.context, profile.displayName(), profile.serviceChecks)
        }
        result.isFocusable = false
        services.isFocusable = false
        linkSideways(listOf(view, moreButton))
        if (adapter.isCompactRow) {
            view.findViewById<View>(R.id.texts).updatePadding(top = dp2px(10), bottom = dp2px(10))
            moreButton.updateLayoutParams { height = dp2px(44) }
        }
    }

    private fun isWashed(id: Long): Boolean {
        val host = adapter.host ?: return false
        return if (host.selection.active) host.selection.isChecked(id) else host.isSelectedProfile(id)
    }

    fun bind(profile: ProxyEntity) {
        this.profile = profile
        placeholder = false
        name.text = profile.displayName()
        washed = isWashed(profile.id)
        bindContent()
        bindState()
    }

    /**
     * The address, type, results, service icons, traffic and error texts. The traffic keeps the end of the last line. The
     * type goes beside it, or beside an exit IP, which has the end of the line above the icons.
     */
    private fun bindContent() {
        val content = RowContent.of(itemView.context, profile, adapter, washed)
        val alpha = if (content.dimmed) 0.5f else 1f
        fun TextView.show(text: CharSequence, description: String?, resultAlpha: Float = 1f) {
            this.text = text
            contentDescription = description
            this.alpha = resultAlpha
            isVisible = text.isNotEmpty()
        }
        result.show(content.result, content.resultDescription, alpha)
        testProgress?.isVisible = content.testing
        address.show(content.address, null)
        val type = if (content.brief) "" else TypeLabel.of(profile)
        val typeAbove = tileType == null && content.exitIp.isNotEmpty()
        tileType?.text = type
        (if (typeAbove) lowerStart else upperStart).run {
            ellipsize = null
            show(content.speeds, content.speedsDescription, alpha)
        }
        (if (typeAbove) upperStart else lowerStart).run {
            ellipsize = TextUtils.TruncateAt.MIDDLE
            show(if (tileType == null) type else "", null)
        }
        upperEnd.show(content.exitIp, content.exitIpDescription, alpha)
        lowerEnd.show(content.traffic, content.trafficDescription)
        upperLine.isVisible = upperStart.isVisible || upperEnd.isVisible
        lowerLine.isVisible = lowerStart.isVisible || lowerEnd.isVisible
        services.show(content.services, content.servicesDescription, alpha)
        error.text = content.error?.let(Protocols::genFriendlyMsg)
        error.maxLines = if (adapter.isCompact) 1 else 2
        error.isVisible = content.error != null && !content.brief
        detail = content.detail
        result.isClickable = content.detail != null
        services.isClickable = content.services.isNotEmpty()
        contentBound = true
        boundTx = profile.tx
        boundRx = profile.rx
    }

    /** A row whose profile is not loaded yet: blank and of the usual height until [bind]. */
    fun bindPlaceholder() {
        placeholder = true
        detail = null
        name.text = ""
        name.setCompoundDrawablesRelative(null, null, null, null)
        name.contentDescription = null
        for (view in arrayOf(result, testProgress, upperLine, services, error, lowerLine, lowerEnd, selectCheck, moreButton)) {
            view?.isVisible = false
        }
        address.text = ""
        address.isVisible = !adapter.isCompactRow && adapter.host?.alwaysShowAddress == true
        if (tileType != null) {
            tileType.text = ""
        } else {
            lowerStart.text = ""
            lowerStart.isVisible = true
            lowerLine.isVisible = !adapter.isCompactRow
        }
        washed = false
        onRecycled()
    }

    /** A recycled card shows no profile's texts until its next full bind. */
    fun onRecycled() {
        contentBound = false
        boundTx = Long.MIN_VALUE
        boundRx = Long.MIN_VALUE
    }

    /** Selection, running state, pin, multi-select check and the menu button. */
    fun bindState() {
        val host = adapter.host ?: return
        val id = boundProfile?.id ?: return
        val selecting = host.selection.active
        val wash = isWashed(id)
        if (wash != washed) {
            washed = wash
            // the latency has its own colours on the selected tone
            bindContent()
        }
        val light = if (host.select) 0 else host.lightOf(id)
        selectCheck.isVisible = selecting
        selectCheck.isChecked = selecting && washed
        moreButton.isVisible = !host.select && !selecting
        val tile = tileType != null
        itemView.setPaddingRelative(
            if (selecting) 0 else dp2px(if (tile) 12 else 16), 0, if (moreButton.isVisible || tile) 0 else dp2px(16), 0,
        )
        itemView.isSelected = washed
        val context = itemView.context
        val running = light == 2
        name.setTextColor(if (running) ContextCompat.getColor(context, R.color.tint_blue) else context.getColorAttr(android.R.attr.textColorPrimary))
        val pin = if (adapter.isPinned(id)) AppCompatResources.getDrawable(context, R.drawable.ic_line_pin) else null
        val dot = if (light != 0) ContextCompat.getDrawable(context, if (running) R.drawable.light_on else R.drawable.light_working) else null
        name.setCompoundDrawablesRelative(nameIcon(dot, pin), null, null, null)
        // The light and the pin are drawings: a screen reader gets them as words.
        val words = listOfNotNull(
            name.text,
            if (light != 0) context.getText(if (running) R.string.widget_connected else R.string.connecting) else null,
            if (pin != null) context.getText(R.string.profiles_pinned) else null,
        )
        name.contentDescription = if (words.size > 1) words.joinToString(", ") else null
        (itemView.parent as? View)?.invalidate()
    }

    /** The running row's light and the pin before the name. */
    private fun nameIcon(dot: Drawable?, pin: Drawable?): Drawable? {
        val dotSize = dp2px(9)
        val pinSize = dp2px(15)
        if (dot == null || pin == null) {
            return pin?.let { FirstLineIcon(name, it, pinSize, pinSize) } ?: dot?.let { FirstLineIcon(name, it, dotSize, dotSize) }
        }
        val both = LayerDrawable(arrayOf(dot, pin))
        both.setLayerSize(0, dotSize, dotSize)
        both.setLayerGravity(0, Gravity.START or Gravity.CENTER_VERTICAL)
        both.setLayerSize(1, pinSize, pinSize)
        both.setLayerGravity(1, Gravity.END or Gravity.CENTER_VERTICAL)
        return FirstLineIcon(name, both, dotSize + name.compoundDrawablePadding + pinSize, pinSize)
    }
}
