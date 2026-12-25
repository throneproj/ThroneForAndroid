package io.nekohasekai.sagernet.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import androidx.activity.result.contract.ActivityResultContract
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.route.RouteRule

/** A multi-select package picker: [EXTRA_PACKAGES] carries the current selection in and the final one back out. */
class AppListActivity :
    AppPickerActivity(R.string.select_apps, R.drawable.baseline_arrow_back_24, R.menu.app_list_menu) {

    companion object {
        const val EXTRA_PACKAGES = "packages"
        private const val EXTRA_UNKNOWN_ENTRY = "unknownEntry"
        private const val STATE_SELECTED = "selected"
    }

    /** [unknownEntry] lists [RouteRule.UNKNOWN_PACKAGE] first, as the row for connections without a known app. */
    class Contract(private val unknownEntry: Boolean = false) : ActivityResultContract<List<String>, List<String>?>() {
        override fun createIntent(context: Context, input: List<String>) =
            Intent(context, AppListActivity::class.java).putStringArrayListExtra(EXTRA_PACKAGES, ArrayList(input))
                .putExtra(EXTRA_UNKNOWN_ENTRY, unknownEntry)

        override fun parseResult(resultCode: Int, intent: Intent?): List<String>? =
            if (resultCode == RESULT_OK) intent?.getStringArrayListExtra(EXTRA_PACKAGES) else null
    }

    override val unknownEntry get() = intent.getBooleanExtra(EXTRA_UNKNOWN_ENTRY, false)

    override fun initialSelection(savedInstanceState: Bundle?): List<String> =
        savedInstanceState?.getStringArrayList(STATE_SELECTED) ?: intent.getStringArrayListExtra(EXTRA_PACKAGES).orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onSelectionChanged()
    }

    override fun onSelectionChanged() {
        supportActionBar?.subtitle = getString(R.string.picker_selected, selected.size)
        setResult(RESULT_OK, Intent().putStringArrayListExtra(EXTRA_PACKAGES, ArrayList(selected)))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_SELECTED, ArrayList(selected))
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId != R.id.action_copy_to_proxied_apps) return super.onOptionsItemSelected(item)
        copyToProxiedApps()
        return true
    }

    /**
     * #93: Apps VPN mode decides which apps the tun captures at all, a rule's apps only pick an outbound for captured
     * traffic, so this copies the selection there rather than merging the two. Bypass mode lists the apps kept out of
     * the VPN, so "add" there takes them off that list; a remembered bypass list is never turned into a proxy list.
     */
    private fun copyToProxiedApps() {
        val packages = selected.filter { it != RouteRule.UNKNOWN_PACKAGE }
        if (packages.isEmpty()) {
            snackbar(R.string.picker_copy_none).show()
            return
        }
        val stored = DataStore.individual.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val enabled = DataStore.proxyApps
        val bypass = DataStore.bypass

        fun save(bypassMode: Boolean, list: List<String>) {
            DataStore.proxyApps = true
            DataStore.bypass = bypassMode
            DataStore.individual = list.distinct().joinToString("\n")
            if (!enabled || bypassMode != bypass || list.toSet() != stored.toSet()) needReload()
            snackbar(R.string.picker_copy_done).show()
        }

        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.picker_copy_to_proxied_apps)
        when {
            enabled && bypass -> {
                dialog.setMessage(getString(R.string.picker_copy_bypass_message, packages.size))
                dialog.setPositiveButton(R.string.picker_copy_remove_bypass) { _, _ -> save(true, stored - packages.toSet()) }
                dialog.setNeutralButton(R.string.picker_copy_proxy_only) { _, _ -> save(false, packages) }
            }

            bypass && stored.isNotEmpty() -> {
                dialog.setMessage(getString(R.string.picker_copy_off_bypass_message, packages.size))
                dialog.setPositiveButton(R.string.picker_copy_proxy_only) { _, _ -> save(false, packages) }
            }

            else -> {
                val message = if (enabled) R.string.picker_copy_proxy_message else R.string.picker_copy_off_message
                dialog.setMessage(getString(message, packages.size))
                dialog.setPositiveButton(R.string.picker_copy_add) { _, _ -> save(false, stored + packages) }
                dialog.setNeutralButton(R.string.picker_copy_replace) { _, _ -> save(false, packages) }
            }
        }
        dialog.setNegativeButton(android.R.string.cancel, null).show()
    }
}
