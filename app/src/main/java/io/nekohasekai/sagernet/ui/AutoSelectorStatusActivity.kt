package io.nekohasekai.sagernet.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.annotation.ColorInt
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorClient
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorProfiles
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorReport
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.databinding.LayoutAutoSelectorMemberBinding
import io.nekohasekai.sagernet.databinding.LayoutAutoSelectorStatusBinding
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.outbound.types.AutoSelector
import io.nekohasekai.sagernet.ui.profile.profileSettingsIntent
import io.nekohasekai.sagernet.ui.profiles.ProfilesDbWatcher
import io.nekohasekai.sagernet.ui.test.LatencyColors
import io.nekohasekai.sagernet.ui.test.TestFormat
import io.nekohasekai.sagernet.widget.applyInsetPadding
import io.nekohasekai.sagernet.widget.applyListInsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Auto Selector Stats (DialogAutoSelector, dialog_auto_selector.cpp): the headline, detail and footer of the running
 * selector, the core's member table in rank order with the selected and pinned ones marked, and Use this profile /
 * Back to automatic / Check all now. While others run, a list above picks which. Without a running selector the
 * last build is listed with its URL-test results.
 */
class AutoSelectorStatusActivity : ThemedActivity(), SagerConnection.Callback {

    companion object {
        const val EXTRA_SELECTOR_ID = "selectorId"
        private const val STATE_SELECTOR_ID = "selectorId"
        private const val STATE_FOR_RULE = "forRule"
        private const val STATE_ONLY_PROBLEMS = "onlyProblems"

        /** The service's poll interval while the screen is on. */
        private const val TICK_MS = 2_000L

        fun intent(context: Context, selectorId: Long): Intent =
            Intent(context, AutoSelectorStatusActivity::class.java).putExtra(EXTRA_SELECTOR_ID, selectorId)
    }

    private class Stored(val name: String, val lastBuilt: List<Long>, val lastBuiltAt: Long, val pinnedId: Long)

    private class Row(
        val id: Long,
        val rank: Int,
        val name: String,
        val selected: Boolean,
        val pinned: Boolean,
        /** The core's member while the selector runs, null for a row of the last build. */
        val member: AutoSelectorStatus.Member?,
        val profile: ProxyEntity?,
    ) {
        val hasProblem: Boolean
            get() = member?.hasProblem
                ?: (profile?.isUnavailable() == true || profile?.latency == ProxyEntity.LATENCY_STALLED)
    }

    private lateinit var binding: LayoutAutoSelectorStatusBinding
    private val connection = SagerConnection(SagerConnection.CONNECTION_ID_AUTO_SELECTOR, true)
    private val adapter = MemberAdapter()
    private val reloads = Channel<Unit>(Channel.CONFLATED)

    private var selectorId = -1L

    /** Whether the shown one belongs to a routing rule: the started chain may run the same selector. */
    private var forRule = false

    /** The labels in the list of running selectors. */
    private var labels: List<String> = emptyList()
    private var onlyProblems = false
    private var status = AutoSelectorStatus.IDLE
    private var stored: Stored? = null
    private var profiles: Map<Long, ProxyEntity> = emptyMap()

    /** The ids [profiles] holds; null after a database change. */
    private var profileIds: List<Long>? = null
    private var storedStale = true
    private var shownNoticeAt = 0L

    /** The member rows sit on the window background. */
    private val latencyColors by lazy {
        LatencyColors.text(this, TestFormat.themeColor(this, android.R.attr.colorBackground, Color.WHITE))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutAutoSelectorStatusBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.autosel_stats_title)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.baseline_arrow_back_24)
        }
        onlyProblems = savedInstanceState?.getBoolean(STATE_ONLY_PROBLEMS) ?: false
        val current = AutoSelectorClient.report.value
        val first = current.selectors.firstOrNull()
        selectorId = savedInstanceState?.getLong(STATE_SELECTOR_ID)
            ?: intent.getLongExtra(EXTRA_SELECTOR_ID, -1L).takeIf { it > 0 } ?: first?.selectorId ?: -1L
        forRule = savedInstanceState?.getBoolean(STATE_FOR_RULE) ?: (first?.selectorId == selectorId && first.forRule)
        // A notice from before the screen opened is not news.
        shownNoticeAt = current.noticeAtMs

        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        binding.header.applyInsetPadding(horizontal = true)
        binding.empty.applyInsetPadding(horizontal = true)
        binding.list.applyListInsets()
        binding.recheck.setOnClickListener { withService { it.autoSelectorRecheck(status.groupTag) } }
        binding.automatic.setOnClickListener { withService { it.autoSelectorSelect(status.groupTag, -1) } }
        binding.selector.setOnItemClickListener { _, _, position, _ ->
            AutoSelectorClient.report.value.selectors.getOrNull(position)?.let(::show)
            reloads.trySend(Unit)
        }
        connection.connect(this, this)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Nothing watched the database while the screen was stopped.
                storedStale = true
                launch { AutoSelectorClient.report.collect { onReport(it) } }
                launch {
                    while (true) {
                        reloads.trySend(Unit)
                        delay(TICK_MS)
                    }
                }
                ProfilesDbWatcher(onProfiles = {
                    storedStale = true
                    reloads.trySend(Unit)
                }, onGroups = {}).start(this)
                for (signal in reloads) {
                    load()
                    render()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_SELECTOR_ID, selectorId)
        outState.putBoolean(STATE_FOR_RULE, forRule)
        outState.putBoolean(STATE_ONLY_PROBLEMS, onlyProblems)
    }

    override fun onDestroy() {
        connection.disconnect(this)
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.auto_selector_status_menu, menu)
        menu.findItem(R.id.action_only_problems)?.isChecked = onlyProblems
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_only_problems -> {
            onlyProblems = !onlyProblems
            item.isChecked = onlyProblems
            render()
            true
        }

        R.id.action_edit_selector -> {
            val id = selectorId
            lifecycleScope.launch {
                val profile = withContext(Dispatchers.IO) { ProfileManager.getProfile(id) }
                if (profile != null) startActivity(profile.profileSettingsIntent(this@AutoSelectorStatusActivity))
            }
            true
        }

        else -> super.onOptionsItemSelected(item)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun snackbarInternal(text: CharSequence): Snackbar = Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG)

    // ------------------------------------------------------------------------------------------------ service

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        reloads.trySend(Unit)
    }

    override fun onServiceConnected(service: ISagerNetService) = Unit

    override fun onBinderDied() {
        connection.disconnect(this)
        connection.connect(this, this)
    }

    private fun withService(action: (ISagerNetService) -> Unit) {
        val service = connection.service
        if (service == null) {
            snackbar(R.string.autosel_stats_not_running).show()
            return
        }
        runOnDefaultDispatcher {
            try {
                action(service)
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ data

    /** The live build of this selector, when it is the one running. */
    private fun liveFor(status: AutoSelectorStatus) =
        status.active && status.selectorId == selectorId && status.members.isNotEmpty()

    private fun show(status: AutoSelectorStatus) {
        forRule = status.forRule
        if (selectorId == status.selectorId) return
        selectorId = status.selectorId
        storedStale = true
    }

    /** The client's report: the notice, the selector to show while there is none, and a reload. */
    private fun onReport(next: AutoSelectorReport) {
        (next.selectors.firstOrNull { it.selectorId == selectorId && it.forRule == forRule }
            ?: next.selectors.firstOrNull { it.selectorId == selectorId }
            ?: next.selectors.firstOrNull().takeIf { selectorId <= 0 })?.let(::show)
        if (next.notice.isNotEmpty() && next.noticeAtMs > shownNoticeAt) {
            shownNoticeAt = next.noticeAtMs
            snackbar(next.notice).show()
        }
        reloads.trySend(Unit)
    }

    private suspend fun load() {
        val id = selectorId
        status = pull()
        if (storedStale) {
            storedStale = false
            profileIds = null
            withContext(Dispatchers.IO) {
                runCatching {
                    AutoSelectorProfiles.load(id)?.let {
                        Stored(it.displayName(), it.lastBuilt.toList(), it.lastBuiltAt, it.pinnedID)
                    }
                }
            }.onSuccess { stored = it }.onFailure { Logs.w(it) }
        }
        val ids = if (liveFor(status)) status.members.map { it.id } else stored?.lastBuilt.orEmpty()
        if (ids == profileIds) return
        withContext(Dispatchers.IO) { runCatching { ProfileManager.getProfiles(ids).associateBy { it.id } } }
            .onSuccess {
                profiles = it
                profileIds = ids
            }
            .onFailure { Logs.w(it) }
    }

    /** The status with the member table the callbacks leave out, while the selector runs. */
    private suspend fun pull(): AutoSelectorStatus {
        val current = AutoSelectorClient.report.value.selectors.firstOrNull { it.selectorId == selectorId && it.forRule == forRule }
            ?: return AutoSelectorStatus.IDLE
        val service = connection.service
        if (current.groupTag.isEmpty() || service == null) return current
        return withContext(Dispatchers.IO) {
            try {
                service.autoSelectorStatus(current.groupTag)?.copy(phase = current.phase, measuring = current.measuring) ?: current
            } catch (e: Exception) {
                Logs.w(e)
                current
            }
        }
    }

    private fun rows(): List<Row> {
        val status = status
        if (liveFor(status)) {
            return status.members.map { member ->
                Row(
                    id = member.id,
                    rank = member.rank,
                    name = member.name.ifEmpty { profiles[member.id]?.displayName() ?: member.tag },
                    selected = member.selected,
                    pinned = member.id == status.pinnedId,
                    member = member,
                    profile = profiles[member.id],
                )
            }
        }
        val stored = stored.takeUnless { status.forRule } ?: return emptyList()
        return stored.lastBuilt.mapIndexed { index, id ->
            Row(id, index + 1, profiles[id]?.displayName() ?: "#$id", false, id == stored.pinnedId, null, profiles[id])
        }
    }

    // ------------------------------------------------------------------------------------------------ screen

    private fun render() {
        val status = status
        val live = liveFor(status)
        val ours = status.active && status.selectorId == selectorId
        val stored = stored
        val running = AutoSelectorClient.report.value.selectors
        val choose = running.size > if (ours) 1 else 0
        supportActionBar?.subtitle = when {
            !ours -> stored?.name
            choose -> null
            else -> status.selectorName
        }
        binding.selectorLayout.isVisible = choose
        if (choose) {
            val next = running.map { if (it.forRule) getString(R.string.autosel_stats_for_rules, it.selectorName) else it.selectorName }
            // Every status update comes through here: a new adapter would close the open list.
            if (next != labels) {
                labels = next
                binding.selector.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, next))
            }
            val shown = next.getOrNull(running.indexOfFirst { it.selectorId == selectorId && it.forRule == forRule }).orEmpty()
            if (binding.selector.text.toString() != shown) binding.selector.setText(shown, false)
        }

        binding.headline.text = if (ours) {
            AutoSelectorTexts.summary(this, status)
        } else {
            getString(R.string.autosel_stats_not_running)
        }
        val detail = when {
            live -> AutoSelectorTexts.detail(this, status)
            ours -> null
            stored == null -> null
            stored.lastBuiltAt > 0 -> getString(
                R.string.autosel_stats_last_build, AutoSelectorTexts.ago(this, stored.lastBuiltAt * 1000), stored.lastBuilt.size
            )

            else -> getString(R.string.autosel_stats_never_built)
        }
        binding.detail.text = detail
        binding.detail.isVisible = !detail.isNullOrEmpty()
        val footer = if (live) footer(status) else ""
        binding.footer.text = footer
        binding.footer.isVisible = footer.isNotEmpty()
        val measuring = ours && status.phase == AutoSelectorStatus.PHASE_MEASURING
        binding.progress.isVisible = measuring
        binding.recheck.isEnabled = live && !measuring
        binding.automatic.isVisible = live && status.pinnedId >= 0
        binding.automatic.isEnabled = !measuring

        val all = rows()
        val shown = if (onlyProblems) all.filter { it.hasProblem } else all
        adapter.submit(shown)
        binding.empty.isVisible = shown.isEmpty()
        binding.empty.setText(if (all.isNotEmpty()) R.string.autosel_stats_no_problems else R.string.autosel_stats_empty)
    }

    /** DialogAutoSelector::refresh's footer. */
    private fun footer(status: AutoSelectorStatus): String {
        val parts = ArrayList<String>()
        val now = System.currentTimeMillis()
        if (status.suspended) {
            parts.add(getString(R.string.autosel_footer_suspended))
        } else if (status.corePhase != "idle") {
            if (status.roundsCompleted > 0) {
                parts.add(getString(R.string.autosel_footer_last_round, AutoSelectorTexts.ago(this, status.lastRoundMs, now)))
            }
            val next = (status.nextRoundMs - now) / 1000
            if (status.nextRoundMs > 0 && next > 0) parts.add(getString(R.string.autosel_footer_next_round, next))
        }
        val tier = status.selectedPriority
        if (status.prioritized && tier >= 0) {
            parts.add(getString(R.string.autosel_footer_tier, tier + 1, AutoSelectorTexts.tierLabel(this, status, tier)))
            if (failback(status).selectedPriority > 0) {
                parts.add(
                    getString(R.string.autosel_footer_failback, status.failbackChecks, (status.failbackDelayMs / 1000).toInt())
                )
            }
        }
        if (status.passive) {
            parts.add(resources.getQuantityString(R.plurals.autosel_footer_sites, status.sitesRemembered, status.sitesRemembered))
        }
        status.member(status.pinnedId)?.let { member ->
            val pinned = member.name.ifEmpty { profiles[member.id]?.displayName() ?: member.tag }
            parts.add(
                if (member.id == status.selectedId) getString(R.string.autosel_footer_pinned_using, pinned)
                else getString(R.string.autosel_footer_pinned_other, pinned)
            )
        }
        if (status.lastSwitchReason.isNotEmpty() && status.lastSwitchMs > 0) {
            val ago = AutoSelectorTexts.ago(this, status.lastSwitchMs, now)
            parts.add(getString(R.string.autosel_footer_last_switch_reason, ago, status.lastSwitchReason))
        }
        if (status.forRule && status.membersTotal > AutoSelector.RULE_POOL_SIZE) {
            parts.add(getString(R.string.autosel_footer_rule_pool, AutoSelector.RULE_POOL_SIZE))
        }
        if (status.exhaustedSinceMs > 0) parts.add(getString(R.string.autosel_footer_exhausted))
        return parts.joinToString(" ")
    }

    /**
     * FailbackContext: [selectedPriority] is -1 unless the priority strategy chose the member in use; a pin holds it
     * whatever the tiers say.
     */
    private class Failback(val selectedPriority: Int = -1, val checks: Int = 0, val delayMs: Long = 0)

    private fun failback(status: AutoSelectorStatus): Failback {
        if (!status.prioritized || (status.pinnedId >= 0 && status.pinnedId == status.selectedId)) return Failback()
        return Failback(status.selectedPriority, status.failbackChecks, status.failbackDelayMs)
    }

    /** noteText (dialog_auto_selector.cpp:119-153); a row of the last build tells the choice and the last test error. */
    private fun note(row: Row, failback: Failback = failback(status)): String {
        val member = row.member
        if (row.pinned) {
            return getString(
                when {
                    row.selected -> R.string.autosel_note_pinned_selected
                    member != null -> R.string.autosel_note_pinned_unusable
                    else -> R.string.autosel_note_pinned
                }
            )
        }
        if (row.selected) return getString(R.string.autosel_note_selected)
        if (member == null) {
            val profile = row.profile ?: return getString(R.string.autosel_note_missing)
            return when {
                profile.isUnavailable() -> profile.testError.orEmpty()
                profile.latency == ProxyEntity.LATENCY_STALLED -> getString(R.string.autosel_note_stalled)
                else -> ""
            }
        }
        val now = System.currentTimeMillis()
        if (member.priority < failback.selectedPriority && member.isUsable) {
            if (member.streak < failback.checks) {
                return getString(R.string.autosel_note_recovering_checks, member.streak, failback.checks)
            }
            val remainingMs = member.lastFailureMs + failback.delayMs - now
            if (remainingMs > 0) return getString(R.string.autosel_note_recovering_in, (remainingMs + 999) / 1000)
            return getString(R.string.autosel_note_recovering)
        }
        if (member.isSuspect) {
            val remainingMs = member.suspectUntilMs - now
            if (remainingMs > 0) return getString(R.string.autosel_note_suspect_in, (remainingMs + 999) / 1000)
            return getString(R.string.autosel_note_suspect)
        }
        return when {
            member.state == AutoSelectorStatus.STATE_COOLDOWN -> {
                val secs = (member.cooldownUntilMs - System.currentTimeMillis()) / 1000
                if (secs > 0) getString(R.string.autosel_note_cooldown, secs) else getString(R.string.autosel_note_cooldown_now)
            }

            member.isStalled -> getString(R.string.autosel_note_stalled)
            member.isDead -> member.lastError.ifEmpty { getString(R.string.autosel_note_dead) }
            member.qualified -> getString(R.string.autosel_note_qualified)
            member.state == AutoSelectorStatus.STATE_UNTESTED ->
                getString(if (member.active) R.string.autosel_note_checking else R.string.autosel_note_queued)

            member.failures > 0 -> getString(R.string.autosel_note_failures, member.failures, member.samples)
            else -> ""
        }
    }

    private fun stateText(member: AutoSelectorStatus.Member): String = when (member.state) {
        AutoSelectorStatus.STATE_OK -> getString(R.string.autosel_state_ok)
        AutoSelectorStatus.STATE_DEGRADED -> getString(R.string.autosel_state_degraded)
        AutoSelectorStatus.STATE_UNTESTED -> getString(R.string.autosel_state_untested)
        AutoSelectorStatus.STATE_DEAD -> getString(R.string.autosel_state_dead)
        AutoSelectorStatus.STATE_COOLDOWN -> getString(R.string.autosel_state_cooldown)
        AutoSelectorStatus.STATE_SUSPECT -> getString(R.string.autosel_state_suspect)
        AutoSelectorStatus.STATE_STALLED -> getString(R.string.test_stalls)
        else -> member.state
    }

    private fun onRowClick(row: Row) {
        val status = status
        val lines = ArrayList<String>()
        val member = row.member
        if (member != null) {
            lines.add(getString(R.string.autosel_row_state, stateText(member)))
            if (status.prioritized) {
                val label = AutoSelectorTexts.tierLabel(this, status, member.priority)
                lines.add(getString(R.string.autosel_row_tier, member.priority + 1, label))
            }
            if (member.samples > 0 && member.averageMs > 0) {
                lines.add(getString(R.string.autosel_row_latency, member.averageMs, member.minMs, member.maxMs))
            }
            if (member.samples > 0) {
                lines.add(getString(R.string.autosel_row_checks, member.samples - member.failures, member.samples))
            }
            if (member.dialTotal > 0) {
                lines.add(getString(R.string.autosel_row_connects, member.dialTotal - member.dialFail, member.dialTotal))
            }
            if (status.passive) {
                // realTrafficTip (dialog_auto_selector.cpp:67-78) under the Real traffic cell.
                if (member.passiveAnswered > 0 || member.passiveFailed > 0) {
                    lines.add(getString(R.string.autosel_row_traffic, member.passiveAnswered, member.passiveFailed))
                }
                lines.add(
                    if (member.firstByteMs > 0) getString(R.string.autosel_traffic_first_reply, member.firstByteMs)
                    else getString(R.string.autosel_traffic_first_reply_none)
                )
                lines.add(getString(R.string.autosel_traffic_recent, member.recentAnswered, member.recentFailed))
            }
            lines.add(getString(R.string.autosel_row_last_ok, AutoSelectorTexts.ago(this, member.lastOkMs)))
            if (member.lastError.isNotEmpty()) lines.add(getString(R.string.autosel_row_error, member.lastError))
        }
        val profile = row.profile
        when {
            profile == null -> lines.add(getString(R.string.autosel_note_missing))
            profile.latency == 0 -> lines.add(getString(R.string.autosel_row_untested))
            else -> lines.add(
                getString(
                    R.string.autosel_row_tested, TestFormat.latency(this, profile.latency),
                    AutoSelectorTexts.ago(this, profile.latencyAt * 1000),
                )
            )
        }
        if (profile != null && profile.isUnavailable() && !profile.testError.isNullOrEmpty()) {
            lines.add(getString(R.string.autosel_row_error, profile.testError))
        }
        note(row).takeIf { it.isNotEmpty() && it != profile?.testError }?.let { lines.add(it) }

        val builder = MaterialAlertDialogBuilder(this).setTitle(row.name)
        val actionable = liveFor(status) && status.phase != AutoSelectorStatus.PHASE_MEASURING
        if (actionable) {
            val groupTag = status.groupTag
            if (row.pinned) {
                builder.setPositiveButton(R.string.autosel_back_to_automatic) { _, _ -> withService { it.autoSelectorSelect(groupTag, -1) } }
            } else {
                builder.setPositiveButton(R.string.autosel_use_this) { _, _ -> withService { it.autoSelectorSelect(groupTag, row.id) } }
                lines.add(getString(R.string.autosel_use_this_tip))
            }
        }
        builder.setMessage(lines.joinToString("\n\n"))
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private inner class MemberAdapter : RecyclerView.Adapter<MemberHolder>() {

        private var rows: List<Row> = emptyList()

        @SuppressLint("NotifyDataSetChanged")
        fun submit(rows: List<Row>) {
            this.rows = rows
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            MemberHolder(LayoutAutoSelectorMemberBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: MemberHolder, position: Int) = holder.bind(rows[position])
    }

    private inner class MemberHolder(private val row: LayoutAutoSelectorMemberBinding) :
        RecyclerView.ViewHolder(row.root) {

        private val plainColors = row.latency.textColors

        private fun colorLatency(@ColorInt color: Int) {
            if (color == 0) row.latency.setTextColor(plainColors) else row.latency.setTextColor(color)
        }

        fun bind(item: Row) {
            row.rank.text = item.rank.toString()
            row.name.text = item.name
            row.name.setTypeface(
                null,
                when {
                    item.selected && item.pinned -> Typeface.BOLD_ITALIC
                    item.selected -> Typeface.BOLD
                    item.pinned -> Typeface.ITALIC
                    else -> Typeface.NORMAL
                }
            )
            val note = note(item)
            row.note.text = note
            row.note.isVisible = note.isNotEmpty()

            val member = item.member
            val profile = item.profile
            val tier = member?.priority?.takeIf { status.prioritized }
            row.tier.isVisible = tier != null
            if (tier != null) row.tier.text = getString(R.string.autosel_tier_short, tier + 1)
            if (member != null) {
                val latency = when {
                    member.isStalled -> ProxyEntity.LATENCY_STALLED
                    member.averageMs > 0 -> member.averageMs
                    member.isDead -> -1
                    else -> 0
                }
                row.latency.text = if (latency > 0) TestFormat.latency(this@AutoSelectorStatusActivity, latency) else stateText(member)
                colorLatency(latencyColors.of(latency))
                row.age.text = getString(R.string.autosel_last_ok_short, AutoSelectorTexts.ago(this@AutoSelectorStatusActivity, member.lastOkMs))
                row.age.isVisible = true
            } else {
                val latency = profile?.latency ?: 0
                row.latency.text = if (latency == 0) "-" else TestFormat.latency(this@AutoSelectorStatusActivity, latency)
                colorLatency(latencyColors.of(latency))
                val at = profile?.latencyAt ?: 0L
                row.age.text = AutoSelectorTexts.ago(this@AutoSelectorStatusActivity, at * 1000)
                row.age.isVisible = latency != 0 && at > 0
            }
            row.root.setOnClickListener { onRowClick(item) }
        }
    }
}
