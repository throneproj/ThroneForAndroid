package io.nekohasekai.sagernet.ui.profiles

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.Menu
import android.view.MenuItem
import androidx.activity.result.contract.ActivityResultContracts
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.ktx.startFilesForResult
import io.nekohasekai.sagernet.outbound.Protocols
import io.nekohasekai.sagernet.ui.ConfigurationFragment
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.ui.ScannerActivity
import io.nekohasekai.sagernet.ui.SubscribeFlows
import io.nekohasekai.sagernet.ui.profile.settingsActivityFor

/** The "+" menu: scan, clipboard, file and the new-profile editors. Imports go to the current tab's group. */
class ProfileImports(private val host: ConfigurationFragment) {

    private val importFiles = host.registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) SubscribeFlows.importUris(host.requireActivity() as MainActivity, uris, host.currentGroupId)
    }

    fun prepare(menu: Menu) {
        // Devices without a camera (TVs) have nothing to scan with.
        menu.findItem(R.id.action_scan_qr_code)?.isVisible = hasCamera(host.requireContext())
        val manual = menu.findItem(R.id.action_new_profile)?.subMenu ?: return
        for (protocol in Protocols.ALL) {
            if (protocol.create == null) continue
            manual.add(protocol.label).setOnMenuItemClickListener {
                host.startActivity(Intent(host.requireContext(), settingsActivityFor(protocol.id)))
                true
            }
        }
    }

    private fun hasCamera(context: Context) =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

    fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_scan_qr_code -> host.startActivity(Intent(host.requireContext(), ScannerActivity::class.java))
            R.id.action_import_clipboard -> importClipboard()
            R.id.action_import_file -> host.startFilesForResult(importFiles, "*/*")
            else -> return false
        }
        return true
    }

    /** import_or_handle_deeplink: links, documents, deep links and subscription URLs, into the current tab's group. */
    private fun importClipboard() {
        val text = SagerNet.getClipboardText()
        if (text.isBlank()) {
            host.snackbar(R.string.clipboard_empty).show()
        } else {
            SubscribeFlows.importText(host.requireActivity() as MainActivity, text, host.currentGroupId)
        }
    }
}
