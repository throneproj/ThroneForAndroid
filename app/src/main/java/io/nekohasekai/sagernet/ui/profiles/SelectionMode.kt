package io.nekohasekai.sagernet.ui.profiles

import android.text.InputType
import android.view.MenuItem
import android.widget.FrameLayout
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.test.TestSpec
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.group.SubscriptionClient
import io.nekohasekai.sagernet.ktx.confirmAction
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.nameList
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.ui.ConfigurationFragment
import io.nekohasekai.sagernet.ui.GroupSettingsActivity
import io.nekohasekai.sagernet.ui.confirmDeleteProfiles
import io.nekohasekai.sagernet.ui.profileNames
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.widget.showQr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Multi-selection in the current tab (the desktop's selected rows): long press starts it, taps toggle, the toolbar
 * turns into its contextual actions. Back or the close icon end it. Like the desktop's per-group selected rows, a
 * tab switch parks the selection and the tab gets it back when it is shown again.
 */
class SelectionMode(private val host: ConfigurationFragment) {

    private val checked = LinkedHashSet<Long>()

    /** The selections of the tabs not shown, by group. */
    private val parked = HashMap<Long, LinkedHashSet<Long>>()

    /** The row whose long press (and drag) started the selection. */
    private var dragStartedId = 0L

    var active = false
        private set
    var groupId = 0L
        private set

    fun isChecked(id: Long) = id in checked

    fun start(profile: ProxyEntity) {
        if (active) return toggle(profile.id)
        active = true
        groupId = profile.groupId
        checked.clear()
        checked.add(profile.id)
        dragStartedId = 0L
        host.onSelectionModeChanged(true)
        refreshActions()
    }

    /** A long press that turned into a drag: selecting unless the row really moves. */
    fun startFromDrag(profile: ProxyEntity) {
        if (active) return
        start(profile)
        dragStartedId = profile.id
    }

    fun onDragFinished(moved: Boolean) {
        val startedByDrag = dragStartedId
        dragStartedId = 0L
        if (moved && startedByDrag != 0L && checked.size == 1 && startedByDrag in checked) finish()
    }

    fun toggle(id: Long) {
        if (!active) return
        dragStartedId = 0L
        if (!checked.remove(id)) checked.add(id)
        if (checked.isEmpty()) {
            finish()
        } else {
            host.onSelectionChanged(listOf(id))
            refreshActions()
        }
    }

    fun finish() {
        if (!active) return
        active = false
        checked.clear()
        dragStartedId = 0L
        host.onSelectionModeChanged(false)
    }

    /** The screen goes away: every tab's selection ends. */
    fun reset() {
        parked.clear()
        finish()
    }

    /** The tab of [shownGroupId] came into view: the previous tab's selection is parked and this one's restored. */
    fun onGroupShown(shownGroupId: Long) {
        if (active && shownGroupId == groupId) return
        if (active) parked[groupId] = LinkedHashSet(checked)
        val restored = parked.remove(shownGroupId)
        if (restored.isNullOrEmpty()) return finish()
        active = true
        groupId = shownGroupId
        checked.clear()
        checked.addAll(restored)
        dragStartedId = 0L
        host.onSelectionModeChanged(true)
        refreshActions()
    }

    /** The list of [listGroupId] was read again: the profiles that left the group are no longer selected. */
    fun onMembersChanged(listGroupId: Long, members: Set<Long>) {
        parked[listGroupId]?.retainAll(members)
        if (!active || listGroupId != groupId || !checked.retainAll(members)) return
        if (checked.isEmpty()) return finish()
        host.onSelectionChanged(null)
        refreshActions()
    }

    val count: Int get() = checked.size

    /** The checked profiles in list order. */
    fun ids(): List<Long> {
        val order = host.listFor(groupId)?.adapter?.memberIds ?: return checked.toList()
        return order.filter { it in checked }
    }

    private fun selectAll() {
        val shown = host.listFor(groupId)?.adapter?.displayedIds ?: return
        checked.addAll(shown)
        host.onSelectionChanged(null)
        refreshActions()
    }

    private fun invertSelection() {
        val shown = host.listFor(groupId)?.adapter?.displayedIds ?: return
        for (id in shown) {
            if (!checked.remove(id)) checked.add(id)
        }
        if (checked.isEmpty()) return finish()
        host.onSelectionChanged(null)
        refreshActions()
    }

    /** Every checked profile is pinned, so the action unpins (refresh_pin_action). */
    private fun allPinned(): Boolean {
        val adapter = host.listFor(groupId)?.adapter ?: return false
        return checked.isNotEmpty() && checked.all(adapter::isPinned)
    }

    private fun refreshActions() {
        val menu = host.toolbar?.menu ?: return
        menu.findItem(R.id.action_selection_pin)?.setTitle(if (allPinned()) R.string.profiles_unpin else R.string.profiles_pin)
        menu.findItem(R.id.action_selection_config)?.isVisible = checked.size == 1
        menu.findItem(R.id.action_selection_conf)?.let { item ->
            host.itemMenu.showConfExport(item, checked.singleOrNull()?.let { host.listFor(groupId)?.adapter?.loaded(it) })
        }
    }

    /** on_menu_pin_triggered. */
    private fun pin(ids: List<Long>) {
        val gid = groupId
        val unpin = allPinned()
        finish()
        ProfileItemMenu.setPinned(host, gid, ids, pin = !unpin)
    }

    fun onMenuItemClick(item: MenuItem): Boolean {
        if (!active) return false
        val ids = ids()
        when (item.itemId) {
            R.id.action_selection_test_url -> test(TestSpec.KIND_URL, ids)
            R.id.action_selection_test_ip -> test(TestSpec.KIND_IP, ids)
            R.id.action_selection_test_speed -> test(TestSpec.KIND_SPEED, ids)
            R.id.action_selection_test_service -> {
                ProfileTests.startServiceProfiles(host, ids, groupId)
                finish()
            }

            R.id.action_selection_test_compound -> {
                ProfileTests.startCompoundProfiles(host, ids, groupId)
                finish()
            }

            R.id.action_selection_all -> selectAll()
            R.id.action_selection_invert -> invertSelection()
            R.id.action_selection_delete -> delete(ids)
            R.id.action_selection_pin -> pin(ids)
            R.id.action_selection_clear_results ->
                confirmClear(ids, R.string.confirm_clear_test_results, GroupActions::clearResults)

            R.id.action_selection_resolve_domain -> {
                GroupActions.resolve(host, groupId, ids)
                finish()
            }

            R.id.action_selection_clear_traffic ->
                confirmClear(ids, R.string.confirm_clear_traffic, GroupActions::clearTraffic)

            R.id.action_selection_move -> moveToGroup(ids)
            R.id.action_selection_copy_links -> copyLinks(ids, throne = false)
            R.id.action_selection_copy_throne -> copyLinks(ids, throne = true)
            R.id.action_selection_qr_links -> showQr(ids, throne = false)
            R.id.action_selection_qr_throne -> showQr(ids, throne = true)
            R.id.action_selection_config_clipboard -> exportConfig(ids, toFile = false)
            R.id.action_selection_config_file -> exportConfig(ids, toFile = true)
            R.id.action_selection_conf_clipboard -> exportConfig(ids, toFile = false, conf = true)
            R.id.action_selection_conf_file -> exportConfig(ids, toFile = true, conf = true)
            else -> return false
        }
        return true
    }

    private fun test(kind: Int, ids: List<Long>) {
        ProfileTests.startProfiles(host, kind, ids, groupId)
        finish()
    }

    /** on_menu_delete_triggered: the running profile is stopped. */
    private fun delete(ids: List<Long>) {
        if (ids.isEmpty()) return
        host.requireActivity().confirmDeleteProfiles(ids) {
            finish()
            GroupActions.deleteProfiles(host, stopRunning = true) { ids }
        }
    }

    /** Asks [title] above the names of [ids], then ends the selection and clears. */
    private fun confirmClear(ids: List<Long>, @StringRes title: Int, clear: (ConfigurationFragment, Long, List<Long>) -> Unit) {
        val gid = groupId
        val context = host.requireContext()
        host.launchIo {
            val names = context.profileNames(ids)
            host.onUi {
                context.confirmAction(getString(title), names, R.string.confirm_clear) {
                    this@SelectionMode.finish()
                    clear(this, gid, ids)
                }
            }
        }
    }

    /** on_menu_move_to_group: to the end of another group (as the profile editor's "Move"), ProfileService::MoveToGroup. */
    private fun moveToGroup(ids: List<Long>) {
        val activity = host.activity ?: return
        val scope = host.viewLifecycleOwner.lifecycleScope
        pickMoveTarget(activity, scope, host.groups(), groupId) { target, created ->
            val outcome = ProfileManager.moveToGroup(ids, target.id, SubscriptionClient.states.value.keys)
            host.onUi {
                val refusal = outcome.refusal
                if (refusal == null) {
                    this@SelectionMode.finish()
                    if (created) GroupSettingsActivity.start(requireContext(), target.id)
                }
                snackbar(
                    if (refusal != null) SubscriptionClient.refusalText(refusal)
                    else resources.getQuantityString(R.plurals.profiles_moved, outcome.moved, outcome.moved, target.displayName())
                ).show()
            }
        }
    }

    /** on_menu_copy_links (share link, the Throne link when there is none) / on_menu_copy_links_nkr. */
    private fun copyLinks(ids: List<Long>, throne: Boolean) {
        finish()
        host.launchIo {
            val links = links(ids, throne).map { it.first }
            if (links.isEmpty()) return@launchIo
            host.onUi { copy(links) }
        }
    }

    /** Android extra (#140): the links copyLinks would copy, in one code; when they do not fit, the copy is offered. */
    private fun showQr(ids: List<Long>, throne: Boolean) {
        finish()
        host.launchIo {
            val named = links(ids, throne)
            if (named.isEmpty()) return@launchIo
            val links = named.map { it.first }
            host.onUi {
                showQr(links.joinToString("\n"), requireContext().nameList(named.map { it.second }, limit = 3)) { copy(links) }
            }
        }
    }

    /** on_menu_export_config_triggered: only with one profile selected, like the desktop. */
    private fun exportConfig(ids: List<Long>, toFile: Boolean, conf: Boolean = false) {
        val id = ids.singleOrNull() ?: return
        finish()
        host.launchIo {
            val profile = ProfileManager.getProfile(id) ?: return@launchIo
            host.onUi { itemMenu.exportConfiguration(profile, toFile, conf) }
        }
    }

    /** The links of [ids] in list order with their profile names, profiles without one left out. */
    private fun links(ids: List<Long>, throne: Boolean): List<Pair<String, String>> {
        val position = ids.withIndex().associate { it.value to it.index }
        return ProfileManager.getProfiles(ids).sortedBy { position[it.id] }.mapNotNull { profile ->
            val link = if (throne) profile.exportJsonLink() else profile.exportLink().ifEmpty { profile.exportJsonLink() }
            if (link.isEmpty()) null else link to profile.displayName()
        }
    }

    private fun ConfigurationFragment.copy(links: List<String>) {
        val copied = SagerNet.trySetPrimaryClip(links.joinToString("\n"))
        snackbar(
            if (copied) resources.getQuantityString(R.plurals.profiles_copied, links.size, links.size)
            else getString(R.string.action_export_err)
        ).show()
    }

    companion object {

        /**
         * The "Move to group" menu (mainwindow_menus.cpp): the [groups] a move may target (not [sourceGid], not
         * archived), then "New group", which asks for a name and adds a basic group. [onPicked] gets the
         * target off the main thread, and whether "New group" just created it. The subscription queue's states are
         * watched from the menu on (within [scope]), so the move knows which groups are updating.
         */
        fun pickMoveTarget(
            activity: FragmentActivity,
            scope: CoroutineScope,
            groups: List<ProxyGroup>,
            sourceGid: Long,
            onPicked: suspend (target: ProxyGroup, created: Boolean) -> Unit,
        ) {
            val targets = groups.filter { it.id != sourceGid && !it.archive }
            val watch = scope.launch { SubscriptionClient.states.collect {} }
            var picked = false
            fun pick(created: Boolean, target: suspend () -> ProxyGroup) = runOnDefaultDispatcher {
                try {
                    onPicked(target(), created)
                } finally {
                    watch.cancel()
                }
            }
            val names = targets.map { it.displayName() } + activity.getString(R.string.grp_new_group)
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.profiles_move_to_group)
                .setItems(names.toTypedArray()) { _, which ->
                    picked = true
                    if (which < targets.size) {
                        pick(created = false) { targets[which] }
                    } else {
                        askGroupName(activity, onCancel = { watch.cancel() }) { name ->
                            pick(created = true) { GroupRepo.add(ProxyGroup(name = name)) }
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { if (!picked) watch.cancel() }
                .show()
        }

        /** DialogEditGroup's name for a new basic group; [onName] gets it trimmed, never blank. */
        private fun askGroupName(activity: FragmentActivity, onCancel: () -> Unit, onName: (String) -> Unit) {
            val layout = TextInputLayout(activity).apply { hint = activity.getString(R.string.grp_name) }
            val input = TextInputEditText(layout.context).apply {
                inputType = InputType.TYPE_CLASS_TEXT
                isSingleLine = true
            }
            layout.addView(input)
            val container = FrameLayout(activity).apply {
                setPadding(dp2px(20), dp2px(12), dp2px(20), 0)
                addView(layout)
            }
            var named = false
            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.grp_new_group)
                .setView(container)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { if (!named) onCancel() }
                .show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text?.toString()?.trim().orEmpty()
                val problem = Validation.required(name)
                if (problem.isNotEmpty()) {
                    layout.error = problem
                    return@setOnClickListener
                }
                named = true
                dialog.dismiss()
                onName(name)
            }
        }
    }
}
