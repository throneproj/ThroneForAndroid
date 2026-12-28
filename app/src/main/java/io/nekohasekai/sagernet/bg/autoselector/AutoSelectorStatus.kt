package io.nekohasekai.sagernet.bg.autoselector

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** The auto-selectors that the service runs (AutoSelectorMonitor::Snapshots), without their member tables. */
@Parcelize
data class AutoSelectorReport(
    /** The started profile's, or the one being measured for its start, comes first, then those of the routing rules. */
    val selectors: List<AutoSelectorStatus> = emptyList(),
    /** The runtime's last notice (a refused pin, a rebuild), "" = none. */
    val notice: String = "",
    val noticeAtMs: Long = 0,
) : Parcelable {

    companion object {
        @JvmField
        val IDLE = AutoSelectorReport()
    }
}

/**
 * What the service reports about one auto-selector (AutoSelectorView, AutoSelectorMonitor.hpp). [members] is the core's
 * member table in rank order; only a status asked for by its [groupTag] carries it, so the callbacks stay small.
 */
@Parcelize
data class AutoSelectorStatus(
    val phase: String = PHASE_IDLE,
    /** Its outbound in the running config, "" while there is none. */
    val groupTag: String = "",
    /** Only routing rules use it: it keeps up with a part of its profiles at a time and rests while unused. */
    val forRule: Boolean = false,
    val selectorId: Long = -1,
    val selectorName: String = "",
    /** Profiles URL-tested before a (re)build ([PHASE_MEASURING]). */
    val measuring: Int = 0,
    /** While running: starting | probing | searching | ready | idle | suspended ("starting" until the core first reports). */
    val corePhase: String = "",
    val selectedId: Long = -1,
    val selectedName: String = "",
    /** The member the core holds as pinned, -1 = automatic. */
    val pinnedId: Long = -1,
    /** Unix ms of the core's last switch, 0 = none. */
    val lastSwitchMs: Long = 0,
    val lastSwitchReason: String = "",
    /** Members in the running build. */
    val membersTotal: Int = 0,
    val suspended: Boolean = false,
    /** Members dial through the chain hops in front of the selector. */
    val upstream: Boolean = false,
    val membersProbed: Int = 0,
    val membersAlive: Int = 0,
    val membersQualified: Int = 0,
    val membersCooldown: Int = 0,
    val probesInFlight: Int = 0,
    val roundsCompleted: Int = 0,
    val lastRoundMs: Long = 0,
    val nextRoundMs: Long = 0,
    val balance: Boolean = false,
    val exhaustedSinceMs: Long = 0,
    /** latency | priority ("" until the core first reports). */
    val strategy: String = "",
    /** What a recovered higher-tier member must pass before the selector moves back up to it. */
    val failbackChecks: Int = 0,
    val failbackDelayMs: Long = 0,
    /** Indexed by priority; the last entry names the members that match no tier. */
    val tierLabels: List<String> = emptyList(),
    /** The selected member's tier, -1 while none is selected; the callbacks carry no member table to read it from. */
    val selectedPriority: Int = -1,
    val membersSuspect: Int = 0,
    val membersStalled: Int = 0,
    val passive: Boolean = false,
    /** Sites holding the member that last answered them. */
    val sitesRemembered: Int = 0,
    val members: List<Member> = emptyList(),
) : Parcelable {

    /** AutoSelectorMemberView. */
    @Parcelize
    data class Member(
        val id: Long,
        val tag: String,
        val name: String = "",
        val selected: Boolean = false,
        val selectedUdp: Boolean = false,
        /** ok | degraded | suspect | untested | stalled | dead | cooldown. */
        val state: String = "",
        val rank: Int = 0,
        val qualified: Boolean = false,
        val active: Boolean = false,
        val averageMs: Int = 0,
        val deviationMs: Int = 0,
        val minMs: Int = 0,
        val maxMs: Int = 0,
        val samples: Int = 0,
        val failures: Int = 0,
        val probes: Int = 0,
        val dialTotal: Int = 0,
        val dialFail: Int = 0,
        val lastOkMs: Long = 0,
        val lastProbeMs: Long = 0,
        val cooldownUntilMs: Long = 0,
        val lastError: String = "",
        /** Tier index, 0 = most preferred. */
        val priority: Int = 0,
        /** Successful checks in a row since the last failure. */
        val streak: Int = 0,
        val lastFailureMs: Long = 0,
        /** Passive scoring, from the real connections the member carried; time-weighted average, 0 = none yet. */
        val firstByteMs: Int = 0,
        val passiveAnswered: Int = 0,
        val passiveFailed: Int = 0,
        /** Decayed and rounded: what the suspect rule weighs. */
        val recentAnswered: Int = 0,
        val recentFailed: Int = 0,
        val suspectUntilMs: Long = 0,
    ) : Parcelable {
        val isDead: Boolean get() = state == STATE_DEAD
        val isUsable: Boolean get() = state == STATE_OK || state == STATE_DEGRADED

        /** Passes its probes, but recent real connections mostly fail. */
        val isSuspect: Boolean get() = state == STATE_SUSPECT

        /** Passes its probes, but froze when the core loaded more through it. */
        val isStalled: Boolean get() = state == STATE_STALLED
        val hasProblem: Boolean
            get() = state == STATE_DEAD || state == STATE_COOLDOWN || state == STATE_DEGRADED || state == STATE_SUSPECT ||
                state == STATE_STALLED
    }

    /** A selector is being measured or run. */
    val active: Boolean get() = phase != PHASE_IDLE

    val prioritized: Boolean get() = strategy == STRATEGY_PRIORITY

    fun member(id: Long): Member? = members.firstOrNull { it.id == id }

    companion object {
        const val PHASE_IDLE = "idle"

        /** Candidates are URL-tested before the selector (re)starts. */
        const val PHASE_MEASURING = "measuring"

        /** The core runs the selector ([corePhase] tells how far it got). */
        const val PHASE_RUNNING = "running"

        const val STATE_OK = "ok"
        const val STATE_DEGRADED = "degraded"
        const val STATE_UNTESTED = "untested"
        const val STATE_DEAD = "dead"
        const val STATE_COOLDOWN = "cooldown"
        const val STATE_SUSPECT = "suspect"
        const val STATE_STALLED = "stalled"

        const val STRATEGY_PRIORITY = "priority"

        @JvmField
        val IDLE = AutoSelectorStatus()
    }
}
