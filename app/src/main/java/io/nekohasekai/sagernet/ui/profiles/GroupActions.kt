package io.nekohasekai.sagernet.ui.profiles

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.GroupSort
import io.nekohasekai.sagernet.database.GroupSortAction
import io.nekohasekai.sagernet.database.GroupSortMethod
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.group.SubscriptionClient
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.confirmAction
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.ui.ConfigurationFragment
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.ui.confirmDelete
import io.nekohasekai.sagernet.ui.confirmDeleteProfiles
import io.nekohasekai.sagernet.ui.deleteMessage
import io.nekohasekai.sagernet.ui.test.TestSessionClient

/** The desktop's group actions on the current tab (mainwindow_profiles.cpp, mainwindow_setup.cpp). */
internal object GroupActions {

    fun updateSubscription(group: ProxyGroup) {
        if (group.isSubscription) SubscriptionClient.refreshGroup(group.id)
    }

    /**
     * Clear results (the column header menus' ClearTestResults): the group's results of [kind], all of them when null.
     * The exit IP takes the service checks with it while the group shows them, as they share the desktop's column.
     */
    fun clearTestResults(host: ConfigurationFragment, group: ProxyGroup, kind: ProfileManager.ResultKind?) {
        val title = when (kind) {
            null -> R.string.confirm_clear_test_results
            ProfileManager.ResultKind.LATENCY -> R.string.confirm_clear_latency
            ProfileManager.ResultKind.EXIT_IP -> R.string.confirm_clear_exit_ip
            ProfileManager.ResultKind.SPEED -> R.string.confirm_clear_speed
            ProfileManager.ResultKind.SERVICES -> R.string.confirm_clear_services
        }
        val kinds = kind?.let {
            if (it == ProfileManager.ResultKind.EXIT_IP && group.showServices) {
                listOf(it, ProfileManager.ResultKind.SERVICES)
            } else {
                listOf(it)
            }
        }
        host.requireContext().confirmAction(host.getString(title), group.displayName(), R.string.confirm_clear) {
            host.launchIo {
                ProfileManager.clearGroupTestResults(group.id, kinds)
                GroupRepo.postReload(group.id)
            }
        }
    }

    /** on_menu_delete_repeat_triggered: ProfileFilter::Uniq keeps the first of each duplicate key. */
    fun removeDuplicates(host: ConfigurationFragment, groupId: Long) {
        // The order at the first look decides which copy stays; a test may sort the group while the question is open.
        val order by lazy { ProfileManager.memberIds(groupId) }
        remove(host, R.string.profiles_no_duplicates, R.plurals.confirm_remove_duplicates, stopRunning = true) {
            val seen = HashSet<String>()
            ProfileManager.getProfiles(order).filter { !seen.add(it.dedupKey()) }.map { it.id }
        }
    }

    /** clearUnavailableProfiles: those of [candidates] whose stored latency test failed, the running one left out. */
    fun removeUnavailable(host: ConfigurationFragment, candidates: () -> List<Long>) =
        remove(host, R.string.profiles_no_unavailable, R.plurals.confirm_remove_unavailable, stopRunning = false) {
            ProfileManager.unavailableAmong(candidates()) - ProfileManager.runningProfileId()
        }

    /** on_menu_remove_insecure_triggered: EffectiveSecurity().isInsecure(). */
    fun removeInsecure(host: ConfigurationFragment, groupId: Long) =
        remove(host, R.string.profiles_no_insecure, R.plurals.confirm_remove_insecure, stopRunning = true) {
            val skipCert = DataStore.skipCert
            ProfileManager.members(groupId).filter { it.outbound.effectiveSecurity(skipCert).isInsecure }.map { it.id }
        }

    /** Asks [question] about the profiles [select] finds, [none] when there are none. */
    private fun remove(
        host: ConfigurationFragment, @StringRes none: Int, @PluralsRes question: Int, stopRunning: Boolean, select: () -> List<Long>,
    ) {
        host.launchIo {
            val ids = select()
            host.onUi {
                if (ids.isEmpty()) return@onUi snackbar(none).show()
                requireActivity().confirmDeleteProfiles(ids, question) {
                    // A test or an update can have changed them while the question was open.
                    deleteProfiles(this, stopRunning) { select().filter(ids.toHashSet()::contains) }
                }
            }
        }
    }

    /** The core validates in `:bg`; the confirmation comes first since the list is only known there. */
    fun removeInvalid(host: ConfigurationFragment, group: ProxyGroup) {
        val message = host.getString(R.string.confirm_remove_invalid_message, group.displayName())
        host.requireActivity().confirmDelete(host.getString(R.string.confirm_remove_invalid), { message }) {
            groupAction(host, group.id, "remove_invalid")
        }
    }

    /** on_menu_resolve_domain_triggered: always asks. */
    fun resolveDomains(host: ConfigurationFragment, group: ProxyGroup) {
        host.requireContext().confirmAction(
            host.getString(R.string.confirm_resolve_domains),
            host.getString(R.string.confirm_resolve_domains_message, group.displayName()),
            R.string.confirm_resolve,
        ) { groupAction(host, group.id, "resolve_domains") }
    }

    private fun groupAction(host: ConfigurationFragment, groupId: Long, action: String) {
        host.setGroupBusy(groupId, true)
        host.launchIo {
            val report = SubscriptionClient.groupAction(groupId, action)
            host.onUi {
                setGroupBusy(groupId, false)
                if (report.isNotBlank()) {
                    MaterialAlertDialogBuilder(requireContext())
                        .setMessage(report)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    /** BatchDeleteProfiles with the caller's stopRunningProfile; a kept running profile is reported. */
    fun deleteProfiles(host: ConfigurationFragment, stopRunning: Boolean, ids: () -> List<Long>) {
        host.launchIo {
            val outcome = ProfileManager.batchDeleteProfiles(ids(), stopRunning)
            TestSessionClient.pruneFailed()
            host.onUi { snackbar(requireContext().deleteMessage(outcome)).show() }
        }
    }

    /**
     * sortCurrentGroup (mainwindow_view.cpp): stores the sub-criterion the method reads ([save]), then keeps the group
     * sorted by the method from now on.
     */
    fun sort(
        host: ConfigurationFragment,
        groupId: Long,
        method: GroupSortMethod,
        descending: Boolean,
        save: ((ProxyGroup) -> Unit)? = null,
    ) {
        host.launchIo {
            if (save != null) GroupRepo.edit(groupId, save)?.let { GroupRepo.postUpdate(it) }
            GroupSort.setSort(groupId, GroupSortAction(method, descending))
            GroupSort.resortLater(groupId)
        }
    }

    /** restoreOriginalOrder (mainwindow_view.cpp): the order from before the kept sort, which stops. */
    fun restoreOriginalOrder(host: ConfigurationFragment, groupId: Long) {
        host.launchIo { ProfileManager.restoreOriginalOrder(groupId) }
    }

    /** The column header menus' Show checkboxes: whether the rows show the results of visible_columns [bit]. */
    fun setColumnShown(host: ConfigurationFragment, groupId: Long, bit: Int, shown: Boolean) {
        host.launchIo {
            GroupRepo.edit(groupId) {
                it.updateVisibleColumns(if (shown) it.visibleColumns or bit else it.visibleColumns and bit.inv())
            }?.let { GroupRepo.postUpdate(it) }
        }
    }

    /** The subscription card's close button (SubscriptionInfoCard.cpp): hide_card, until the group's settings clear it. */
    fun hideCard(host: ConfigurationFragment, groupId: Long) {
        host.launchIo {
            GroupRepo.edit(groupId) { it.subOptions = it.subOptions.copy(hideCard = true) }?.let { GroupRepo.postUpdate(it) }
        }
    }

    fun clearTraffic(host: ConfigurationFragment, group: ProxyGroup) {
        host.requireContext().confirmAction(
            host.getString(R.string.confirm_clear_traffic), group.displayName(), R.string.confirm_clear,
        ) {
            host.launchIo {
                val ids = ProfileManager.memberIds(group.id)
                onMainDispatcher { clearTraffic(host, group.id, ids) }
            }
        }
    }

    /** Without a question; the running service resets its counters too (and stores the zeros). */
    fun clearTraffic(host: ConfigurationFragment, groupId: Long, ids: List<Long>) {
        val service = (host.activity as? MainActivity)?.connection?.service
        host.listFor(groupId)?.adapter?.clearTraffic(ids)
        host.launchIo {
            try {
                service?.resetTraffic(ids.toLongArray())
            } catch (e: Exception) {
                Logs.w(e)
            }
            ProfileManager.resetTraffic(ids.toLongArray())
        }
    }

    fun clearResults(host: ConfigurationFragment, groupId: Long, ids: List<Long>) {
        host.launchIo {
            ProfileManager.clearTestResults(ids)
            GroupRepo.postReload(groupId)
        }
    }

    /** on_menu_resolve_selected_triggered. */
    fun resolve(host: ConfigurationFragment, groupId: Long, ids: List<Long>) {
        host.launchIo {
            val report = SubscriptionClient.resolveProfiles(groupId, ids)
            if (report.isNotBlank()) host.onUi { snackbar(report).show() }
        }
    }
}
