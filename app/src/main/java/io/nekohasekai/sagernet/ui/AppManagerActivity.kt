package io.nekohasekai.sagernet.ui

import android.graphics.Rect
import android.os.Bundle
import android.os.Process
import android.view.View
import androidx.core.view.isVisible
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.confirmAction
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.ui.settings.InboundSettingsFragment
import io.nekohasekai.sagernet.ui.settings.SettingsScreenActivity
import moe.matsuri.nb4a.utils.NGUtil
import java.util.UUID

/** Apps VPN mode; every change is stored at once. */
class AppManagerActivity :
    AppPickerActivity(R.string.proxied_apps, R.drawable.ic_navigation_close, R.menu.per_app_proxy_menu) {

    private companion object {
        const val STATE_OFFERED = "offered"
    }

    /** The [state] whose reload was offered last, or that the service started with. */
    private var offered = 0

    override fun initialSelection(savedInstanceState: Bundle?) = DataStore.individual.lines()

    override fun onSelectionChanged() {
        DataStore.individual = selected.joinToString("\n")
    }

    /** The VPN tells apps apart by uid. */
    override fun switchedWith(row: Row) =
        if (row.byName) listOf(row) else rows.filter { !it.byName && it.uid == row.uid }

    override fun exportText() = "${DataStore.bypass}\n${super.exportText()}"

    override fun importMode(bypass: Boolean): Boolean {
        binding.bypassGroup.check(if (bypass) R.id.appProxyModeBypass else R.id.appProxyModeOn)
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        offered = savedInstanceState?.getInt(STATE_OFFERED) ?: state()
        binding.showSystemApps.isChecked = true
        binding.modes.isVisible = true
        binding.autoSelectProxyApps.isVisible = true

        binding.bypassGroup.check(
            when {
                !DataStore.proxyApps -> R.id.appProxyModeDisable
                DataStore.bypass -> R.id.appProxyModeBypass
                else -> R.id.appProxyModeOn
            }
        )
        binding.bypassGroup.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.appProxyModeDisable -> DataStore.proxyApps = false
                R.id.appProxyModeOn -> setMode(bypass = false)
                R.id.appProxyModeBypass -> setMode(bypass = true)
            }
            showGuards()
        }
        binding.blockExcludedApps.isChecked = DataStore.blockExcludedApps
        binding.blockExcludedApps.setOnCheckedChangeListener { _, isChecked -> DataStore.blockExcludedApps = isChecked }
        binding.portPassword.setOnClickListener { setPortPassword() }
        binding.bypassGroup.post {
            val chip = findViewById<View>(binding.bypassGroup.checkedChipId) ?: return@post
            chip.requestRectangleOnScreen(Rect(0, 0, chip.width, chip.height), true)
        }
        binding.autoSelectProxyApps.setOnClickListener { confirmAutoSelect() }
    }

    override fun onResume() {
        super.onResume()
        showGuards()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_OFFERED, offered)
    }

    override fun finish() {
        if (state() != offered) needReload()
        super.finish()
    }

    /** What this screen changes in a running service; a mode without apps does nothing. */
    private fun state(): Int {
        val packages = if (DataStore.proxyApps) GeneratorSettings.splitLines(DataStore.individual).toSet() else emptySet()
        val mode = if (packages.isEmpty()) null else listOf(DataStore.bypass, packages, DataStore.blockExcludedApps)
        return mode.hashCode()
    }

    private fun setMode(bypass: Boolean) {
        DataStore.bypass = bypass
        DataStore.proxyApps = true
    }

    /** What keeps the excluded apps out, shown with a mode: the tun's rule, and a password while the port has none. */
    private fun showGuards() {
        val excludes = DataStore.proxyApps
        val portHidden = DataStore.rootPortLock && (DataStore.rootMode || DataStore.rootVpnRedirect)
        val portOpen = !DataStore.mixedInboundDisabled && !DataStore.inboundAuth && !DataStore.appendHttpProxy && !portHidden
        binding.blockExcludedApps.isVisible = !(DataStore.rootMode && DataStore.rootTproxy)
        binding.portPassword.isVisible = portOpen
        binding.portPassword.text = getString(R.string.apps_port_password, DataStore.inboundSocksPort)
        binding.guards.isVisible = excludes && (binding.blockExcludedApps.isVisible || portOpen)
    }

    private fun setPortPassword() {
        if (DataStore.inboundUser.isEmpty()) DataStore.inboundUser = "throne"
        if (DataStore.inboundPass.isEmpty()) DataStore.inboundPass = UUID.randomUUID().toString().replace("-", "").take(16)
        DataStore.inboundAuth = true
        needReload()
        offered = state()
        showGuards()
        snackbar(getString(R.string.apps_port_password_set, DataStore.inboundSocksPort))
            .setAction(R.string.apps_port_password_show) {
                val screen = InboundSettingsFragment::class.java.name
                startActivity(SettingsScreenActivity.intent(this, screen, getString(R.string.settings_inbound)))
            }
            .show()
    }

    private fun confirmAutoSelect() {
        confirmAction(
            getString(R.string.confirm_auto_select_apps),
            getString(R.string.auto_select_proxy_apps_message),
            R.string.confirm_replace,
        ) {
            whenLoaded {
                val proxied = NGUtil.readTextFromAssets(app, "proxy_packagename.txt").lines().toSet()
                val bypass = DataStore.bypass
                val listed = rows.filter { !it.byName }
                val wanted = listed.filter { (it.packageName in proxied || it.uid == Process.SYSTEM_UID) != bypass }
                selected.removeAll(listed.map { it.packageName }.toSet())
                wanted.flatMap(::switchedWith).mapTo(selected) { it.packageName }
                onSelectionChanged()
                sort()
            }
        }
    }
}
