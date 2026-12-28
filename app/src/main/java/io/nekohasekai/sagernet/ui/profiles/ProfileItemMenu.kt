package io.nekohasekai.sagernet.ui.profiles

import android.os.Bundle
import android.view.MenuItem
import android.view.View
import androidx.activity.result.ActivityResultLauncher
import io.nekohasekai.sagernet.ui.SaveDocument
import androidx.appcompat.widget.PopupMenu
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.test.TestSpec
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.confirmAction
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.openForWrite
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.ktx.startFilesForResult
import io.nekohasekai.sagernet.outbound.types.WireGuard
import io.nekohasekai.sagernet.scan.ScanProfiles
import io.nekohasekai.sagernet.ui.ConfigurationFragment
import io.nekohasekai.sagernet.ui.confirmDeleteProfiles
import io.nekohasekai.sagernet.ui.profile.ProfileConfigExport
import io.nekohasekai.sagernet.ui.profile.profileSettingsIntent
import io.nekohasekai.sagernet.ui.scan.ScanClient
import io.nekohasekai.sagernet.ui.scan.WarpFinderActivity
import io.nekohasekai.sagernet.ui.test.ServiceCheckDialog
import io.nekohasekai.sagernet.widget.showQr

/** The actions of one profile row: edit, share, the ⋮ menu (tests, resolve, clearing results / traffic, move up/down on TV, delete). */
class ProfileItemMenu(private val host: ConfigurationFragment) {

    private val saveConfig = saver("application/json", ProfileConfigExport::export)

    // No extension belongs to this type, so the picker leaves the name as it is.
    private val saveConf = saver("application/octet-stream", ProfileConfigExport::exportConf)

    private fun saver(mime: String, export: (ProxyEntity) -> Pair<String, String>) = host.registerForActivityResult(
        SaveDocument(mime)
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val profileId = host.requireArguments().getLong(ARG_EXPORT_PROFILE)
        host.launchIo {
            try {
                val profile = SagerDatabase.proxyDao.getById(profileId) ?: error(app.getString(R.string.autosel_note_missing))
                val config = export(profile).first
                uri.openForWrite().bufferedWriter().use { it.write(config) }
                host.onUi { snackbar(R.string.action_export_msg).show() }
            } catch (e: Exception) {
                Logs.w(e)
                host.onUi { snackbar(e.readableMessage).show() }
            }
        }
    }

    // MainWindow::applyFoundWarpEndpoint
    private val warpFinder = host.registerForActivityResult(WarpFinderActivity.Contract()) { choice ->
        if (choice == null) return@registerForActivityResult
        host.launchIo {
            val error = ScanClient.applyWarpEndpoint(choice.profileId, choice.entry, choice.junk, choice.http2)
            if (error.isNotEmpty()) host.onUi { snackbar(error).show() }
        }
    }

    fun edit(profile: ProxyEntity) {
        val context = host.context ?: return
        host.startActivity(profile.profileSettingsIntent(context))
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
        menu.findItem(R.id.action_clear_traffic_statistics).isVisible = profile.tx != 0L || profile.rx != 0L
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_edit -> edit(profile)
                R.id.action_share -> showShare(anchor, profile)
                R.id.action_find_warp_endpoint -> findWarpEndpoint(profile)
                R.id.action_test_url -> test(profile, TestSpec.KIND_URL)
                R.id.action_test_ip -> test(profile, TestSpec.KIND_IP)
                R.id.action_test_speed -> test(profile, TestSpec.KIND_SPEED)
                R.id.action_test_service -> ProfileTests.startServiceProfiles(host, listOf(profile.id), profile.groupId)
                R.id.action_test_compound -> ProfileTests.startCompoundProfiles(host, listOf(profile.id), profile.groupId)
                R.id.action_service_results -> showServiceResults(profile)
                R.id.action_pin ->setPinned(host, profile.groupId, listOf(profile.id), !pinned)
                R.id.action_resolve_domain -> GroupActions.resolve(host, profile.groupId, listOf(profile.id))
                R.id.action_clear_test_results -> GroupActions.clearResults(host, profile.groupId, listOf(profile.id))
                R.id.action_clear_traffic_statistics -> GroupActions.clearTraffic(host, profile.groupId, listOf(profile.id))
                R.id.action_move_up -> move(profile, -1, adapter)
                R.id.action_move_down -> move(profile, 1, adapter)
                R.id.action_delete -> host.requireActivity().confirmDeleteProfiles(listOf(profile.id)) { adapter.removeWithUndo(profile) }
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

    companion object {
        private const val ARG_EXPORT_PROFILE = "export_profile"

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
        showConfExport(popup.menu.findItem(R.id.action_group_conf), profile)
        popup.setOnMenuItemClickListener { item ->
            try {
                when (item.itemId) {
                    R.id.action_standard_qr -> showCode(profile.exportLink(), profile.displayName())
                    R.id.action_standard_clipboard -> copy(profile.exportLink())
                    R.id.action_universal_qr -> showCode(profile.exportJsonLink(), profile.displayName())
                    R.id.action_universal_clipboard -> copy(profile.exportJsonLink())
                    R.id.action_config_export_clipboard -> exportConfiguration(profile, toFile = false)
                    R.id.action_config_export_file -> exportConfiguration(profile, toFile = true)
                    R.id.action_conf_export_clipboard -> exportConfiguration(profile, toFile = false, conf = true)
                    R.id.action_conf_export_file -> exportConfiguration(profile, toFile = true, conf = true)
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

    /** The .conf export of a WireGuard [profile], named after the apps that read it; hidden for the other types. */
    fun showConfExport(item: MenuItem, profile: ProxyEntity?) {
        val wireguard = profile?.outbound as? WireGuard
        item.isVisible = wireguard != null
        if (wireguard != null) item.title = app.getString(R.string.export_conf, if (wireguard.enable_amnezia) "AmneziaWG" else "WireGuard")
    }

    /**
     * Export configuration, or with [conf] the .conf file of a WireGuard profile: the text is built off the main
     * thread, then copied or, built again, written to the file the user picks. A text too large for the clipboard
     * offers the file instead.
     */
    fun exportConfiguration(profile: ProxyEntity, toFile: Boolean, conf: Boolean = false) {
        // A copy parses its own outbound, so the row's cached one is only ever touched on the main thread.
        val entity = profile.copy()
        host.launchIo {
            val (config, fileName) = try {
                if (conf) ProfileConfigExport.exportConf(entity) else ProfileConfigExport.export(entity)
            } catch (e: Exception) {
                Logs.w(e)
                host.onUi { snackbar(e.readableMessage).show() }
                return@launchIo
            }
            val saver = if (conf) saveConf else saveConfig
            if (toFile) return@launchIo host.onUi { saveToFile(saver, entity.id, fileName) }
            host.onUi {
                if (SagerNet.trySetPrimaryClip(config)) {
                    snackbar(R.string.action_export_msg).show()
                } else {
                    snackbar(R.string.action_export_err)
                        .setAction(R.string.action_export_file) { saveToFile(saver, entity.id, fileName) }
                        .show()
                }
            }
        }
    }

    private fun saveToFile(saver: ActivityResultLauncher<String>, profileId: Long, fileName: String) {
        if (host.isStateSaved) return
        // As an argument, because Android can end the app behind the file picker.
        host.arguments = (host.arguments ?: Bundle()).apply { putLong(ARG_EXPORT_PROFILE, profileId) }
        host.startFilesForResult(saver, fileName)
    }

    private fun showCode(link: String, name: String) {
        host.showQr(link, name) { copy(link) }
    }

    private fun copy(text: String) {
        val success = SagerNet.trySetPrimaryClip(text)
        host.snackbar(if (success) R.string.action_export_msg else R.string.action_export_err).show()
    }
}
