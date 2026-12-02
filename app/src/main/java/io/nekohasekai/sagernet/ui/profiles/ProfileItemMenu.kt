package io.nekohasekai.sagernet.ui.profiles

import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import io.nekohasekai.sagernet.ui.SaveDocument
import androidx.appcompat.widget.PopupMenu
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorProfiles
import io.nekohasekai.sagernet.bg.test.TestSpec
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.group.SubscriptionClient
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.confirmAction
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.showAllowingStateLoss
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.ktx.startFilesForResult
import io.nekohasekai.sagernet.scan.ScanProfiles
import io.nekohasekai.sagernet.ui.ConfigurationFragment
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.ui.profile.ProfileConfigExport
import io.nekohasekai.sagernet.ui.profile.ProfileSettingsActivity
import io.nekohasekai.sagernet.ui.profile.profileSettingsIntent
import io.nekohasekai.sagernet.ui.scan.ScanClient
import io.nekohasekai.sagernet.ui.scan.WarpFinderActivity
import io.nekohasekai.sagernet.ui.test.ServiceCheckDialog
import io.nekohasekai.sagernet.widget.QRCodeDialog

/** The actions of one profile row: edit, share, the ⋮ menu (tests, resolve, clearing results / traffic, move up/down on TV, delete). */
class ProfileItemMenu(private val host: ConfigurationFragment) {

    private val exportConfig = host.registerForActivityResult(
        SaveDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val resolver = host.requireContext().contentResolver
        host.launchIo {
            try {
                resolver.openOutputStream(uri)!!.bufferedWriter().use { it.write(DataStore.serverConfig) }
                host.onUi { snackbar(R.string.action_export_msg).show() }
            } catch (e: Exception) {
                Logs.w(e)
                host.onUi { snackbar(e.readableMessage).show() }
            }
        }
    }

    private val editor = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.data?.getBooleanExtra(ProfileSettingsActivity.EXTRA_RESTART_NEEDED, false) == true) host.needReload()
    }

    // MainWindow::applyFoundWarpEndpoint
    private val warpFinder = host.registerForActivityResult(WarpFinderActivity.Contract()) { choice ->
        if (choice == null) return@registerForActivityResult
        host.launchIo {
            val error = ScanClient.applyWarpEndpoint(choice.profileId, choice.entry, choice.junk, choice.http2)
            if (error.isNotEmpty()) host.onUi { snackbar(error).show() }
        }
    }

    fun edit(profile: ProxyEntity, group: ProxyGroup?) {
        val context = host.context ?: return
        editor.launch(profile.profileSettingsIntent(context, group?.isSubscription == true))
    }

    internal fun showMenu(anchor: View, profile: ProxyEntity, adapter: ProfileListAdapter) {
        val popup = PopupMenu(anchor.context, anchor)
        popup.menuInflater.inflate(R.menu.double_column_item_menu, popup.menu)
        val menu = popup.menu
        // the compact card and the compact row have no edit / share buttons
        val noButtons = adapter.isCompact || adapter.isCompactRow
        menu.findItem(R.id.action_edit).isVisible = noButtons
        menu.findItem(R.id.action_share).isVisible = noButtons
        menu.findItem(R.id.action_find_warp_endpoint).isVisible = ScanProfiles.isWarpScanProfile(profile.outbound)
        val pinned = adapter.isPinned(profile.id)
        menu.findItem(R.id.action_pin).setTitle(if (pinned) R.string.profiles_unpin else R.string.profiles_pin)
        // TV only, where a D-pad cannot drag; a filtered list says nothing about the stored order. Never across the pinned edge.
        val index = adapter.memberIds.indexOf(profile.id)
        val head = adapter.pinnedHead()
        val movable = SagerNet.isTv && !adapter.isFiltered && index >= 0
        menu.findItem(R.id.action_move_up).apply {
            isVisible = movable
            isEnabled = index > 0 && index != head
        }
        menu.findItem(R.id.action_move_down).apply {
            isVisible = movable
            isEnabled = index in 0 until adapter.memberIds.size - 1 && index != head - 1
        }
        menu.findItem(R.id.action_delete).isEnabled = !host.isStartedProfile(profile.id)
        val address = profile.outbound.getAddress()
        menu.findItem(R.id.action_resolve_domain).isVisible =
            !profile.outbound.invalid && address.isNotEmpty() && !address.isIpAddress()
        menu.findItem(R.id.action_clear_test_results).isVisible = profile.hasTestResults()
        menu.findItem(R.id.action_service_results).isVisible = profile.serviceChecks.isNotEmpty()
        // RuntimeStatsWidget's Check button: the running connection, never an auto-selector
        menu.findItem(R.id.action_test_service_current).isVisible = host.isStartedProfile(profile.id) &&
            DataStore.serviceState.connected && profile.type != AutoSelectorProfiles.TYPE
        menu.findItem(R.id.action_clear_traffic_statistics).isVisible = profile.tx != 0L || profile.rx != 0L
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_edit -> edit(profile, adapter.group)
                R.id.action_share -> showShare(anchor, profile)
                R.id.action_find_warp_endpoint -> findWarpEndpoint(profile)
                R.id.action_test_url -> test(profile, TestSpec.KIND_URL)
                R.id.action_test_ip -> test(profile, TestSpec.KIND_IP)
                R.id.action_test_speed -> test(profile, TestSpec.KIND_SPEED)
                R.id.action_test_service -> ProfileTests.startServiceProfiles(host, listOf(profile.id), profile.groupId)
                R.id.action_test_service_current -> ProfileTests.startServiceCurrent(host)
                R.id.action_service_results -> showServiceResults(profile)
                R.id.action_pin ->setPinned(host, profile.groupId, listOf(profile.id), !pinned)
                R.id.action_resolve_domain -> resolve(profile)
                R.id.action_clear_test_results -> clearTestResults(profile)
                R.id.action_clear_traffic_statistics -> clearTraffic(profile, adapter)
                R.id.action_move_up -> move(profile, -1, adapter)
                R.id.action_move_down -> move(profile, 1, adapter)
                R.id.action_delete -> delete(profile, adapter)
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        popup.show()
    }

    private fun test(profile: ProxyEntity, kind: Int) {
        ProfileTests.startProfiles(host, kind, listOf(profile.id), profile.groupId)
    }

    /** on_menu_find_warp_endpoint_triggered: the stored profile is checked up front, not after the whole search. */
    private fun findWarpEndpoint(profile: ProxyEntity) {
        host.launchIo {
            val stored = ProfileManager.getProfile(profile.id) ?: return@launchIo
            val base = ScanProfiles.cloneWarpScanBase(stored)
            host.onUi {
                if (base.ok) warpFinder.launch(WarpFinderActivity.Request(stored.id)) else snackbar(base.error).show()
            }
        }
    }

    /** The stored service check (the desktop's test result tooltip), read fresh: the row may predate it. */
    private fun showServiceResults(profile: ProxyEntity) {
        host.launchIo {
            val stored = ProfileManager.getProfile(profile.id) ?: return@launchIo
            if (stored.serviceChecks.isEmpty()) return@launchIo
            val name = stored.displayName()
            host.onUi { ServiceCheckDialog.show(requireContext(), name, stored.serviceChecks) }
        }
    }

    /** on_menu_resolve_selected_triggered for one profile: no confirmation, like the desktop. */
    private fun resolve(profile: ProxyEntity) {
        host.launchIo {
            val report = SubscriptionClient.resolveProfiles(profile.groupId, listOf(profile.id))
            if (report.isNotBlank()) host.onUi { snackbar(report).show() }
        }
    }

    /** One profile's share of the group actions, without their confirmation (like resolve). */
    private fun clearTestResults(profile: ProxyEntity) {
        host.launchIo {
            ProfileManager.clearTestResults(listOf(profile.id))
            GroupRepo.postReload(profile.groupId)
        }
    }

    private fun clearTraffic(profile: ProxyEntity, adapter: ProfileListAdapter) {
        val service = (host.activity as? MainActivity)?.connection?.service
        val ids = longArrayOf(profile.id)
        adapter.clearTraffic(profile.id)
        host.launchIo {
            try {
                service?.resetTraffic(ids)
            } catch (e: Exception) {
                Logs.w(e)
            }
            ProfileManager.resetTraffic(ids)
        }
    }

    /**
     * One step in the stored order (the D-pad alternative to dragging), never across the pinned edge. Like a drop, a
     * step among the unpinned rows of a sorted group asks first: it replaces the order saved when the sort started.
     */
    private fun move(profile: ProxyEntity, step: Int, adapter: ProfileListAdapter) {
        fun swap() {
            host.launchIo { ProfileManager.swapProfile(profile.groupId, profile.id, step) }
        }
        if (adapter.group?.keepsSorted() != true || adapter.isPinned(profile.id)) return swap()
        host.requireContext().confirmAction(
            host.getString(R.string.profiles_order_change_title),
            host.getString(R.string.profiles_order_change_message),
            R.string.move,
        ) { swap() }
    }

    private fun delete(profile: ProxyEntity, adapter: ProfileListAdapter) {
        if (DataStore.skipDeleteConfirmation) {
            adapter.removeWithUndo(profile)
            return
        }
        val context = host.requireContext()
        context.confirmAction(
            context.resources.getQuantityString(R.plurals.confirm_remove_profiles, 1, 1),
            profile.displayName(),
            R.string.delete,
        ) { adapter.removeWithUndo(profile) }
    }

    companion object {
        /** on_menu_pin_triggered: pins [ids] at the end of the pinned block, or unpins them under the kept sort. */
        fun setPinned(host: ConfigurationFragment, groupId: Long, ids: List<Long>, pin: Boolean) {
            host.launchIo {
                if (pin) ProfileManager.pinProfiles(groupId, ids) else ProfileManager.unpinProfiles(groupId, ids)
            }
        }
    }

    fun showShare(anchor: View, profile: ProxyEntity) {
        if (host.select) return
        val popup = PopupMenu(anchor.context, anchor)
        popup.menuInflater.inflate(R.menu.profile_share_menu, popup.menu)
        // a chain has no link of its own, only the config it starts (bf89f273)
        if (profile.isChain()) {
            popup.menu.removeItem(R.id.action_group_qr)
            popup.menu.removeItem(R.id.action_standard_clipboard)
            popup.menu.removeItem(R.id.action_universal_clipboard)
        } else if (profile.exportLink().isEmpty()) {
            popup.menu.findItem(R.id.action_group_qr).subMenu?.removeItem(R.id.action_standard_qr)
            popup.menu.removeItem(R.id.action_standard_clipboard)
        }
        popup.setOnMenuItemClickListener { item ->
            try {
                when (item.itemId) {
                    R.id.action_standard_qr -> showCode(profile.exportLink(), profile.displayName())
                    R.id.action_standard_clipboard -> copy(profile.exportLink())
                    R.id.action_universal_qr -> showCode(profile.exportJsonLink(), profile.displayName())
                    R.id.action_universal_clipboard -> copy(profile.exportJsonLink())
                    R.id.action_config_export_clipboard -> exportConfiguration(profile, toFile = false)
                    R.id.action_config_export_file -> exportConfiguration(profile, toFile = true)
                    else -> return@setOnMenuItemClickListener false
                }
            } catch (e: Exception) {
                Logs.w(e)
                host.snackbar(e.readableMessage).show()
            }
            true
        }
        popup.show()
    }

    /**
     * Export configuration: the config is built off the main thread, then copied or, through the DataStore, written
     * to the file the user picks. A text too large for the clipboard offers the file instead.
     */
    fun exportConfiguration(profile: ProxyEntity, toFile: Boolean) {
        // A copy parses its own outbound, so the row's cached one is only ever touched on the main thread.
        val entity = profile.copy()
        host.launchIo {
            val (config, fileName) = try {
                ProfileConfigExport.export(entity)
            } catch (e: Exception) {
                Logs.w(e)
                host.onUi { snackbar(e.readableMessage).show() }
                return@launchIo
            }
            if (toFile) return@launchIo saveToFile(config, fileName)
            host.onUi {
                if (SagerNet.trySetPrimaryClip(config)) {
                    snackbar(R.string.action_export_msg).show()
                } else {
                    snackbar(R.string.action_export_err)
                        .setAction(R.string.action_export_file) { launchIo { saveToFile(config, fileName) } }
                        .show()
                }
            }
        }
    }

    private suspend fun saveToFile(config: String, fileName: String) {
        DataStore.serverConfig = config
        host.onUi { startFilesForResult(exportConfig, fileName) }
    }

    private fun showCode(link: String, name: String) {
        QRCodeDialog(link, name).showAllowingStateLoss(host.parentFragmentManager)
    }

    private fun copy(text: String) {
        val success = SagerNet.trySetPrimaryClip(text)
        host.snackbar(if (success) R.string.action_export_msg else R.string.action_export_err).show()
    }
}
