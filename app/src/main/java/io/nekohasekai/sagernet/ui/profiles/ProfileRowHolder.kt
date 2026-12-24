package io.nekohasekai.sagernet.ui.profiles

import android.content.Context
import android.graphics.Color
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.preference.PreferenceDataStore
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.elevation.ElevationOverlayProvider
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.ktx.alert
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.tryToShow
import io.nekohasekai.sagernet.ui.test.LatencyColors
import io.nekohasekai.sagernet.ui.test.RowPhase
import io.nekohasekai.sagernet.ui.test.ServiceCheckDialog
import io.nekohasekai.sagernet.ui.test.ServiceResults
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.Protocols.getProtocolColor
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * The texts of one card, computed apart from the views. The result line ([ResultLineLayout]) starts with the latency,
 * or the live test phase, and the speeds (Profile::DisplayLatency, DisplaySpeed) and ends with the exit IP
 * (DisplayExitIP), as far as the group's visible_columns show them; the service icons of show_services have a line of
 * their own, and the error line is the Android-only `test_error` of a failed test. A [brief] row (compactProfileRows)
 * shows the latency and the exit flag only, without address, services, traffic or error line: its result still opens
 * the error.
 */
internal class RowContent(
    val result: CharSequence,
    val resultDescription: String?,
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

        fun of(context: Context, profile: ProxyEntity, adapter: ProfileListAdapter): RowContent {
            val secondary = context.getColorAttr(android.R.attr.textColorSecondary)
            val brief = adapter.isCompactRow
            val columns = adapter.visibleColumns
            val showSpeed = !brief && columns and ProxyGroup.VisibleColumns.SPEED != 0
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
                latency(context, profile, adapter.latencyColors(context))?.let { items += it }
            }
            if (showSpeed) speeds(context, profile.dlSpeed, profile.ulSpeed, secondary)?.let { items += it }

            var exitIp = ""
            var exitIpDescription: String? = null
            val country = profile.testCountry.orEmpty()
            val ip = profile.ipOut.orEmpty()
            if (columns and ProxyGroup.VisibleColumns.EXIT_IP != 0 && (country.isNotEmpty() || ip.isNotEmpty())) {
                val code = country.length == 2 && country.all { it in 'A'..'Z' || it in 'a'..'z' }
                val flag = if (code) ProxyEntity.countryFlag(country) else country
                val spokenCountry = if (code) countryName(country) else country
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
            val checks = if (brief || !adapter.showServices) {
                emptyList<ServiceResults.Check>()
            } else {
                ServiceResults.shown(profile.serviceChecks)
            }
            return RowContent(
                result = result,
                resultDescription = items.joinToString(", ") { it.spoken }.ifEmpty { null },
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
            val color = colors.of(latency)
            val verdict = when {
                latency == ProxyEntity.LATENCY_CONNECT_ONLY -> R.string.test_connect_ok
                latency == ProxyEntity.LATENCY_INCONCLUSIVE -> R.string.test_unknown
                latency == ProxyEntity.LATENCY_STALLED -> R.string.test_stalls
                latency < 0 -> R.string.unavailable
                latency > 0 -> return Item("$latency${NBSP}ms", color, "$latency ms", ltr = true)
                else -> return null
            }
            val text = context.getString(verdict)
            return Item(text, color, text, ltr = false)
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

        private fun countryName(code: String): String =
            runCatching { Locale.Builder().setRegion(code.uppercase(Locale.ROOT)).build().displayCountry }
                .getOrNull()?.takeIf { it.isNotEmpty() } ?: code
    }
}

/**
 * The type text of a card (ProfilesTableModel.cpp ColType): the type, then the security in parentheses while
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

internal class ProfileRowHolder(view: View, private val adapter: ProfileListAdapter) :
    RecyclerView.ViewHolder(view) {

    private val card = view as MaterialCardView
    private val selectCheck: CheckBox = view.findViewById(R.id.select_check)
    private val name: TextView = view.findViewById(R.id.profile_name)
    private val editButton: View = view.findViewById(R.id.edit)
    private val shareButton: View = view.findViewById(R.id.share)
    private val moreButton: View = view.findViewById(R.id.more)
    private val address: TextView = view.findViewById(R.id.profile_address)

    /** The card's [ResultLineLayout]; the compact row holds its result itself. */
    private val resultLine: View? = view.findViewById(R.id.result_line)
    private val result: TextView = view.findViewById(R.id.profile_result)
    private val exitIp: TextView = view.findViewById(R.id.profile_exit_ip)
    private val testProgress: View = view.findViewById(R.id.test_progress)
    private val services: TextView = view.findViewById(R.id.profile_services)
    private val type: TextView = view.findViewById(R.id.profile_type)
    private val traffic: TextView = view.findViewById(R.id.traffic_text)
    private val error: TextView = view.findViewById(R.id.profile_error)
    private val selectedIndicator: View = view.findViewById(R.id.selected_indicator)
    private val pinIcon: View = view.findViewById(R.id.pin_icon)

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
        editButton.setOnClickListener {
            boundProfile?.let { adapter.host?.itemMenu?.edit(it, adapter.group) }
        }
        shareButton.setOnClickListener { button ->
            boundProfile?.let { adapter.host?.itemMenu?.showShare(button, it) }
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
        view.findViewById<ImageView>(R.id.shareIcon).setColorFilter(Color.GRAY)
    }

    fun bind(profile: ProxyEntity) {
        this.profile = profile
        placeholder = false
        val context = itemView.context
        name.text = profile.displayName()
        pinIcon.isVisible = adapter.isPinned(profile.id)
        type.text = TypeLabel.of(profile)
        type.setTextColor(context.getProtocolColor(profile.type))
        bindContent()
        bindState()
    }

    /** The address, results, service icons, traffic and error texts. */
    fun bindContent() {
        val content = RowContent.of(itemView.context, profile, adapter)
        address.text = content.address
        address.isVisible = content.address.isNotEmpty()
        val alpha = if (content.dimmed) 0.5f else 1f
        result.text = content.result
        result.contentDescription = content.resultDescription
        result.alpha = alpha
        result.isVisible = content.result.isNotEmpty()
        exitIp.text = content.exitIp
        exitIp.contentDescription = content.exitIpDescription
        exitIp.alpha = alpha
        exitIp.isVisible = content.exitIp.isNotEmpty()
        testProgress.isVisible = content.testing
        resultLine?.isVisible = content.testing || content.result.isNotEmpty() || content.exitIp.isNotEmpty()
        services.text = content.services
        services.contentDescription = content.servicesDescription
        services.alpha = alpha
        services.isVisible = content.services.isNotEmpty()
        traffic.text = content.traffic
        traffic.contentDescription = content.trafficDescription
        traffic.isVisible = content.traffic.isNotEmpty()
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

    /** A row whose profile is not loaded yet: an empty card of the usual height until [bind]. */
    fun bindPlaceholder() {
        placeholder = true
        detail = null
        name.text = ""
        type.text = ""
        for (view in arrayOf(
            address, resultLine, result, exitIp, testProgress, services, traffic, error, selectCheck, editButton,
            shareButton, moreButton, pinIcon,
        )) {
            view?.isVisible = false
        }
        applyCardColors(selected = false, checked = false)
        onRecycled()
    }

    /** A recycled card shows no profile's texts until its next full bind. */
    fun onRecycled() {
        contentBound = false
        boundTx = Long.MIN_VALUE
        boundRx = Long.MIN_VALUE
    }

    /** Selection, running state, multi-select check and the row buttons. */
    fun bindState() {
        val host = adapter.host ?: return
        val id = boundProfile?.id ?: return
        val selecting = host.selection.active
        val buttons = !host.select && !selecting
        selectCheck.isVisible = selecting
        selectCheck.isChecked = selecting && host.selection.isChecked(id)
        editButton.isVisible = buttons && !adapter.isCompact && !adapter.isCompactRow
        shareButton.isVisible = buttons && !adapter.isCompact && !adapter.isCompactRow
        moreButton.isVisible = buttons
        applyCardColors(host.isSelectedProfile(id), selectCheck.isChecked)
    }

    private fun applyCardColors(selected: Boolean, checked: Boolean) {
        val context = card.context
        selectedIndicator.isVisible = selected
        // The shadow does not show on OLED black, so that theme outlines the card instead
        val stroke = context.getColorAttr(R.attr.profileCardStrokeColor)
        if (stroke != 0) card.strokeColor = stroke
        card.strokeWidth = if (stroke != 0) context.resources.getDimensionPixelSize(R.dimen.card_stroke_width) else 0
        card.cardElevation = context.resources.getDimension(R.dimen.profile_card_elevation_classic)
        card.setCardBackgroundColor(cardBackground(context, selected, checked))
    }

    companion object {
        /** The surface, tinted for the selected profile and again for a checked row. */
        @ColorInt
        private fun cardBackground(context: Context, selected: Boolean, checked: Boolean): Int {
            var background = context.getColorAttr(R.attr.colorSurface)
            if (selected) {
                val primary = context.getColorAttr(R.attr.selectedColorPrimary)
                background = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(primary, 20), background)
            }
            if (checked) {
                val accent = context.getColorAttr(R.attr.colorAccent)
                background = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(accent, 48), background)
            }
            return background
        }

        /**
         * Latency colours readable on every card background: plain (with the elevation overlay a dark theme paints
         * on the bare surface), selected, checked and both.
         */
        fun latencyColors(context: Context): LatencyColors {
            val elevation = context.resources.getDimension(R.dimen.profile_card_elevation_classic)
            val plain = ElevationOverlayProvider(context)
                .compositeOverlayIfNeeded(cardBackground(context, selected = false, checked = false), elevation)
            return LatencyColors.text(
                context,
                plain,
                cardBackground(context, selected = true, checked = false),
                cardBackground(context, selected = false, checked = true),
                cardBackground(context, selected = true, checked = true),
            )
        }
    }
}
