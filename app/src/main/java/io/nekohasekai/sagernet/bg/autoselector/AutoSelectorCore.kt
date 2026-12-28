package io.nekohasekai.sagernet.bg.autoselector

import io.throneproj.mobile.Instance
import io.throneproj.mobile.AutoSelectorStatus as CoreStatus

/**
 * The auto-selectors of the running core (the desktop's QueryAutoSelectors / AutoSelectorAction RPC,
 * core/mobile/autoselector.go). Every call blocks: run it off the main thread.
 */
class AutoSelectorCore(val box: Instance) {

    /** The state of every group now, by its tag. */
    fun samples(): Map<String, Sample> {
        val samples = HashMap<String, Sample>()
        val statuses = box.queryAutoSelectors() ?: return samples
        while (statuses.hasNext()) {
            val status = statuses.next() ?: continue
            samples[status.tag] = status.toSample()
        }
        return samples
    }

    /** Pins [memberTag], "" hands the group back to automatic selection; throws the core's error. */
    fun select(groupTag: String, memberTag: String) = box.autoSelectorAction(groupTag, "select", memberTag)

    /** Re-probes the members now, in the background; throws the core's error. */
    fun recheck(groupTag: String) = box.autoSelectorAction(groupTag, "recheck", "")

    /** One reading: the core's part of [status], its members in rank order by tag (id and name unset). */
    class Sample(
        val status: AutoSelectorStatus,
        val selectedTag: String,
        /** "" = automatic; differs from [selectedTag] while the pinned member is not healthy. */
        val pinnedTag: String,
    )

    private fun CoreStatus.toSample(): Sample {
        val iterator = members()
        val list = ArrayList<AutoSelectorStatus.Member>(iterator.len())
        while (iterator.hasNext()) {
            val member = iterator.next() ?: continue
            list.add(
                AutoSelectorStatus.Member(
                    id = -1,
                    tag = member.tag,
                    selected = member.selected,
                    selectedUdp = member.selectedUDP,
                    state = member.state,
                    rank = member.rank,
                    qualified = member.qualified,
                    active = member.active,
                    averageMs = member.averageMs,
                    deviationMs = member.deviationMs,
                    minMs = member.minMs,
                    maxMs = member.maxMs,
                    samples = member.samples,
                    failures = member.failures,
                    probes = member.probes,
                    dialTotal = member.dialTotal,
                    dialFail = member.dialFail,
                    lastOkMs = member.lastOkMs,
                    lastProbeMs = member.lastProbeMs,
                    cooldownUntilMs = member.cooldownUntilMs,
                    lastError = member.lastError,
                    priority = member.priority,
                    streak = member.streak,
                    lastFailureMs = member.lastFailureMs,
                    firstByteMs = member.firstByteMs,
                    passiveAnswered = member.passiveAnswered,
                    passiveFailed = member.passiveFailed,
                    recentAnswered = member.recentAnswered,
                    recentFailed = member.recentFailed,
                    suspectUntilMs = member.suspectUntilMs,
                )
            )
        }
        val status = AutoSelectorStatus(
            corePhase = phase,
            lastSwitchMs = lastSwitchMs,
            lastSwitchReason = lastSwitchReason,
            suspended = suspended,
            membersProbed = membersProbed,
            membersAlive = membersAlive,
            membersQualified = membersQualified,
            membersCooldown = membersCooldown,
            probesInFlight = probesInFlight,
            roundsCompleted = roundsCompleted,
            lastRoundMs = lastRoundMs,
            nextRoundMs = nextRoundMs,
            balance = balance,
            strategy = strategy,
            failbackChecks = failbackChecks,
            failbackDelayMs = failbackDelayMs,
            selectedPriority = list.firstOrNull { it.selected }?.priority ?: -1,
            membersSuspect = list.count { it.isSuspect },
            membersStalled = list.count { it.isStalled },
            passive = passive,
            sitesRemembered = sitesRemembered,
            members = list,
        )
        return Sample(status, selected, pinned)
    }
}
