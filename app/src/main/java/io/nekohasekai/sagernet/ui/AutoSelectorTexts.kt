package io.nekohasekai.sagernet.ui

import android.content.Context
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorReport
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus

/** The texts of AutoSelectorView (AutoSelectorMonitor.cpp:21-72) shared by the status line and the stats screen. */
internal object AutoSelectorTexts {

    /** refresh_auto_selector_view: the started profile's selector, else those of the routing rules; null without any. */
    fun summary(context: Context, report: AutoSelectorReport): String? {
        val first = report.selectors.firstOrNull() ?: return null
        val count = report.selectors.size
        if (count == 1 || !first.forRule) return summary(context, first)
        return context.resources.getQuantityString(
            R.plurals.autosel_status_rules, count, count, report.selectors.count { it.membersAlive > 0 }
        )
    }

    /** AutoSelectorView::summary; null when the selector is neither measured nor running. */
    fun summary(context: Context, status: AutoSelectorStatus, now: Long = System.currentTimeMillis()): String? {
        if (!status.active) return null
        if (status.phase == AutoSelectorStatus.PHASE_MEASURING) {
            return context.getString(R.string.autosel_status_measuring, status.measuring)
        }
        val total = status.membersTotal
        val name = status.selectorName
        return when {
            status.forRule && total == 0 -> context.getString(R.string.autosel_status_rule_blocked, name)
            status.suspended && status.upstream -> context.getString(R.string.autosel_status_paused_upstream, total)
            status.suspended -> context.getString(R.string.autosel_status_paused, total)
            status.corePhase == "starting" || status.corePhase == "probing" && status.membersProbed == 0 ->
                context.getString(R.string.autosel_status_starting, total)

            status.corePhase == "probing" -> context.getString(R.string.autosel_status_probing, status.membersProbed, total)
            status.corePhase == "idle" -> context.getString(R.string.autosel_status_idle, name)
            status.corePhase == "searching" -> context.getString(R.string.autosel_status_searching, name, total)
            status.membersAlive == 0 -> context.getString(R.string.autosel_status_no_working, total)
            else -> {
                val tier = status.selectedPriority
                val base = if (status.forRule) {
                    context.getString(R.string.autosel_status_rule_on, name, status.selectedName, status.membersAlive)
                } else if (status.prioritized && tier >= 0) {
                    context.getString(R.string.autosel_status_on_tier, status.selectedName, tier + 1, status.membersAlive, total)
                } else {
                    context.getString(R.string.autosel_status_on_working, status.selectedName, status.membersAlive, total)
                }
                if (status.lastSwitchMs <= 0) base
                else base + context.getString(R.string.autosel_status_switched, ago(context, status.lastSwitchMs, now))
            }
        }
    }

    /** AutoSelectorView::detail. */
    fun detail(context: Context, status: AutoSelectorStatus): String? {
        if (!status.active || status.phase == AutoSelectorStatus.PHASE_MEASURING) return null
        val total = status.membersTotal
        val parts = ArrayList<String>()
        if (status.membersProbed > 0) {
            parts.add(context.getString(R.string.autosel_detail_working, status.membersAlive))
            if (status.membersCooldown > 0) parts.add(context.getString(R.string.autosel_detail_cooling, status.membersCooldown))
            if (status.membersSuspect > 0) parts.add(context.getString(R.string.autosel_detail_suspect, status.membersSuspect))
            if (status.membersStalled > 0) parts.add(context.getString(R.string.autosel_detail_stalled, status.membersStalled))
            // A rule's selector reports only the profiles it is keeping up with.
            val untested = if (status.forRule) 0 else total - status.membersProbed
            if (untested > 0) parts.add(context.getString(R.string.autosel_detail_untested, untested))
        }
        if (status.probesInFlight > 0) parts.add(context.getString(R.string.autosel_detail_checking, status.probesInFlight))
        if (status.balance) parts.add(context.getString(R.string.autosel_detail_balancing, status.membersQualified))
        if (parts.isEmpty()) return null
        return context.getString(
            R.string.autosel_detail_health, total, parts.joinToString(context.getString(R.string.autosel_list_separator))
        )
    }

    /** AutoSelectorView::tierLabel. */
    fun tierLabel(context: Context, status: AutoSelectorStatus, priority: Int): String =
        status.tierLabels.getOrNull(priority) ?: context.getString(R.string.autosel_tier_fallback, priority + 1)

    /** elapsedText / agoText. */
    fun ago(context: Context, ms: Long, now: Long = System.currentTimeMillis()): String {
        if (ms <= 0) return context.getString(R.string.autosel_never)
        val secs = (now - ms) / 1000
        return when {
            secs < 5 -> context.getString(R.string.autosel_just_now)
            secs < 60 -> context.getString(R.string.autosel_ago_seconds, secs)
            secs < 3600 -> context.getString(R.string.autosel_ago_minutes, secs / 60)
            secs < 86400 -> context.getString(R.string.autosel_ago_hours, secs / 3600)
            else -> context.getString(R.string.autosel_ago_days, secs / 86400)
        }
    }
}
