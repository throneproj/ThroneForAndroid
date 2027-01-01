package io.nekohasekai.sagernet.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.LayoutInflater
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.SwitchPreference
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.BootReceiver
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.ServiceNotification
import io.nekohasekai.sagernet.bg.root.RootClient
import io.nekohasekai.sagernet.bg.root.RootExtras
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ktx.remove
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.update.UpdateScheduler
import io.nekohasekai.sagernet.utils.AlwaysOnVpn
import io.nekohasekai.sagernet.utils.AppLocale
import io.nekohasekai.sagernet.utils.BatteryOptimizations
import io.nekohasekai.sagernet.utils.OemBackground
import io.nekohasekai.sagernet.utils.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.ui.ColorPickerPreference
import moe.matsuri.nb4a.ui.SimpleMenuPreference

/** Service mode, auto connect (remember_enable) and the connection behaviour switches. */
class GeneralSettingsFragment : SettingsScreenFragment(R.xml.settings_general) {

    private lateinit var autoConnect: SwitchPreference
    private lateinit var alwaysOn: Preference
    private lateinit var battery: Preference
    private lateinit var rootSettings: Preference
    private lateinit var serviceMode: SimpleMenuPreference
    private lateinit var killSwitch: SwitchPreference

    override fun bind() {
        serviceMode = pref(SettingsRegistry.SERVICE_MODE.key)
        rootSettings = pref(KEY_ROOT_SETTINGS)
        serviceMode.setOnPreferenceChangeListener { _, newValue ->
            val mode = newValue.toString()
            // Proxy and Root mode ignore disable_mixed_inbound, so the mixed inbound comes back on at its kept port.
            if (refusedByPorts(serviceMode, SettingsRegistry.SERVICE_MODE.key to mode)) return@setOnPreferenceChangeListener false
            when {
                mode == Key.MODE_ROOT && !DataStore.rootMode -> {
                    enterRootMode(serviceMode)
                    false
                }

                mode != Key.MODE_ROOT && DataStore.rootMode -> {
                    leaveRootMode(serviceMode, mode)
                    false
                }

                else -> {
                    // Also a paused service, which counts as stopped.
                    SagerNet.stopService()
                    RootExtras.syncVpnServiceComponent(requireContext(), mode)
                    showRootSettings(mode)
                    true
                }
            }
        }
        // The boot receiver follows the switch at once, not only at the next service start.
        autoConnect = pref(SettingsRegistry.REMEMBER_ENABLE.key)
        autoConnect.setOnPreferenceChangeListener { _, newValue ->
            BootReceiver.enabled = newValue as Boolean
            true
        }
        if (Build.VERSION.SDK_INT < 28) {
            pref<Preference>(SettingsRegistry.METERED_NETWORK.key).remove()
        }
        pref<SwitchPreference>(SettingsRegistry.HIDE_FROM_RECENT_APPS.key).setOnPreferenceChangeListener { _, newValue ->
            MainActivity.applyHideFromRecentApps(requireContext(), newValue as Boolean)
            true
        }
        killSwitch = pref(SettingsRegistry.KILL_SWITCH.key)
        killSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (newValue == false) {
                SagerNet.killSwitchOff()
                // Kept root rules outlive a killed service, which would have taken the broadcast.
                val state = DataStore.serviceState
                if (DataStore.rootMode && (state == BaseService.State.Stopped || state == BaseService.State.Idle)) {
                    cleanUpRoot()
                }
            } else {
                // A paused service starts again, once the value is stored.
                SagerNet.networkActionsChanged()
            }
            // It keeps the direct IPs of enable_tun_routing in the tun.
            if (DataStore.enableTunRouting) needReload()
            true
        }

        alwaysOn = pref(KEY_ALWAYS_ON_VPN)
        alwaysOn.setOnPreferenceClickListener {
            if (!AlwaysOnVpn.openSettings(requireContext())) toast(R.string.vpn_settings_missing)
            true
        }
        battery = pref(KEY_BATTERY_OPTIMIZATION)
        battery.setOnPreferenceClickListener {
            val context = requireContext()
            if (!BatteryOptimizations.launch(context, BatteryOptimizations.actionIntent(context))) {
                toast(R.string.battery_settings_missing)
            }
            true
        }
        pref<Preference>(KEY_BACKGROUND_RESTRICTIONS).setOnPreferenceClickListener {
            OemBackground.open(requireContext())
            true
        }

        pref<Preference>(KEY_UPDATES).isVisible = BuildConfig.IN_APP_UPDATER
        pref<Preference>(SettingsRegistry.UPDATE_CHECK_AUTO.key).setOnPreferenceChangeListener { _, newValue ->
            UpdateScheduler.schedule(enabled = newValue as Boolean)
            true
        }
    }

    /** The root manager asks first; without root the mode stays. */
    private fun enterRootMode(serviceMode: SimpleMenuPreference) = changeModeLater(serviceMode) {
        if (!withContext(Dispatchers.IO) { runCatching { RootClient.requestRoot() }.getOrDefault(false) }) {
            toast(R.string.root_no_access)
            return@changeModeLater
        }
        SagerNet.stopService()
        serviceMode.value = Key.MODE_ROOT
        RootExtras.syncVpnServiceComponent(requireContext())
        rootSettings.isVisible = true
    }

    /**
     * The root service stops before the mode changes and the root rules go after it: rules a kill switch kept at that
     * stop would block the apps they captured in the new mode.
     */
    private fun leaveRootMode(serviceMode: SimpleMenuPreference, mode: String) = changeModeLater(serviceMode) {
        // Leaving the screen ends this, so a stopped service is not waited for.
        if (DataStore.serviceState == BaseService.State.Stopped) SagerNet.stopService() else SagerNet.stopServiceAndWait()
        // The main activity binds the new mode's service as soon as the mode is written.
        RootExtras.syncVpnServiceComponent(requireContext(), mode)
        serviceMode.value = mode
        showRootSettings(mode)
        cleanUpRoot()
    }

    /**
     * Nothing about root shows without root this app could get, but a root setting still in use keeps what turns it
     * off: Root mode its menu entry, "Use in VPN mode" the Root screen, which VPN mode keeps for VPN + root.
     */
    private fun showRootSettings(mode: String = DataStore.serviceMode) {
        val root = RootClient.available || DataStore.rootMode
        rootSettings.isVisible = (root || DataStore.rootVpnRedirect) && mode != Key.MODE_PROXY
        killSwitch.setSummary(if (root) R.string.kill_switch_summary_root else R.string.kill_switch_summary)
        val values = resources.getStringArray(R.array.service_mode_values)
        val keep = values.indices.filter { root || values[it] != Key.MODE_ROOT }
        if (keep.size == serviceMode.entryValues?.size) return
        val entries = resources.getStringArray(R.array.service_modes)
        serviceMode.entryValues = Array<CharSequence>(keep.size) { values[keep[it]] }
        serviceMode.entries = Array<CharSequence>(keep.size) { entries[keep[it]] }
    }

    /**
     * The menu is off while [change] runs. Turning it back on rebinds it, which also drops the refused pick from its
     * spinner: picking the same entry again would not reach the listener otherwise.
     */
    private fun changeModeLater(serviceMode: SimpleMenuPreference, change: suspend () -> Unit) {
        serviceMode.isEnabled = false
        lifecycleScope.launch {
            try {
                change()
            } finally {
                serviceMode.isEnabled = true
            }
        }
    }

    private fun cleanUpRoot() {
        // granted is false in a fresh UI process; the bridge asks :bg, which has its own grant.
        if (RootClient.notDenied) runOnDefaultDispatcher { runCatching { RootClient.cleanup() }.onFailure { Logs.w(it) } }
    }

    override fun onResume() {
        super.onResume()
        refreshStates()
    }

    private fun refreshStates() {
        if (!::battery.isInitialized) return
        // The always-on VPN may have changed it.
        serviceMode.value = DataStore.serviceMode
        showRootSettings()
        val context = requireContext()
        battery.setSummary(
            when (BatteryOptimizations.state(context)) {
                BatteryOptimizations.State.UNRESTRICTED -> R.string.battery_state_unrestricted
                BatteryOptimizations.State.OPTIMIZED -> R.string.battery_state_optimized
                BatteryOptimizations.State.RESTRICTED -> R.string.battery_state_restricted
            }
        )
        val alwaysOnState = AlwaysOnVpn.state()
        alwaysOn.setSummary(
            when (alwaysOnState) {
                AlwaysOnVpn.State.OFF -> R.string.always_on_vpn_off
                AlwaysOnVpn.State.ON -> R.string.always_on_vpn_on
                AlwaysOnVpn.State.LOCKDOWN -> R.string.always_on_vpn_lockdown
                AlwaysOnVpn.State.UNKNOWN -> R.string.always_on_vpn_unknown
            }
        )
        val superseded = alwaysOnState == AlwaysOnVpn.State.ON || alwaysOnState == AlwaysOnVpn.State.LOCKDOWN
        autoConnect.setSummary(if (superseded) R.string.auto_connect_superseded else R.string.auto_connect_summary)
    }

    private companion object {
        const val KEY_ALWAYS_ON_VPN = "alwaysOnVpn"
        const val KEY_BATTERY_OPTIMIZATION = "batteryOptimization"
        const val KEY_BACKGROUND_RESTRICTIONS = "backgroundRestrictions"
        const val KEY_UPDATES = "cag_updates"
        const val KEY_ROOT_SETTINGS = "rootSettings"
    }
}

/** Theme, language, profile list and notification options (all Android-only). */
class AppearanceSettingsFragment : SettingsScreenFragment(R.xml.settings_appearance) {

    override fun bind() {
        val appTheme = pref<ColorPickerPreference>(SettingsRegistry.APP_THEME.key)
        val useSystemTheme = pref<SwitchPreference>(SettingsRegistry.USE_SYSTEM_THEME.key)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            useSystemTheme.isVisible = false
        } else {
            useSystemTheme.setOnPreferenceChangeListener { _, newValue ->
                appTheme.isEnabled = !(newValue as Boolean)
                applyThemeInstantly()
                true
            }
            appTheme.isEnabled = !DataStore.useSystemTheme
        }
        appTheme.setOnPreferenceChangeListener { _, _ ->
            applyThemeInstantly()
            true
        }
        pref<SimpleMenuPreference>(SettingsRegistry.NIGHT_THEME.key).setOnPreferenceChangeListener { _, newTheme ->
            Theme.applyNightTheme((newTheme as String).toInt())
            true
        }
        // AMOLED black: recreate the host so the overlay is applied or removed
        pref<SwitchPreference>(SettingsRegistry.AMOLED_THEME.key).setOnPreferenceChangeListener { _, _ ->
            applyThemeInstantly()
            true
        }
        pref<SimpleMenuPreference>(SettingsRegistry.BAR_STYLE.key).apply {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                entries = entries.copyOf(Theme.BARS_GLASS)
                entryValues = entryValues.copyOf(Theme.BARS_GLASS)
                // from the backup of a newer phone
                if (value == Theme.BARS_GLASS.toString()) value = Theme.BARS_SOLID.toString()
            }
            setOnPreferenceChangeListener { _, _ ->
                applyThemeInstantly()
                true
            }
        }
        pref<SimpleMenuPreference>(SettingsRegistry.CORNER_STYLE.key).setOnPreferenceChangeListener { _, _ ->
            applyThemeInstantly()
            true
        }
        pref<SimpleMenuPreference>(SettingsRegistry.APP_LANGUAGE.key).setOnPreferenceChangeListener { _, newValue ->
            AppLocale.apply(newValue as String)
            true
        }
        DataStore.configurationStore.registerChangeListener(notificationListener)

        pref<MultiSelectListPreference>(SettingsRegistry.NOTIFICATION_ACTIONS.key).summaryProvider =
            Preference.SummaryProvider<MultiSelectListPreference> { p ->
                val chosen = p.values
                p.entryValues.indices.filter { p.entryValues[it].toString() in chosen }
                    .joinToString(", ") { p.entries[it] }
                    .ifEmpty { getString(androidx.preference.R.string.not_set) }
            }
        notificationPermission = pref(KEY_NOTIFICATION_PERMISSION)
        notificationPermission.setOnPreferenceClickListener {
            openNotificationSettings()
            true
        }
    }

    private lateinit var notificationPermission: Preference

    // After the write, so the service reads the new value.
    private val notificationListener = object : OnPreferenceDataStoreChangeListener {
        override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
            if (key == SettingsRegistry.APP_LANGUAGE.key || key in NOTIFICATION_KEYS && DataStore.serviceState.started) SagerNet.refreshNotification()
        }
    }

    override fun onDestroy() {
        DataStore.configurationStore.unregisterChangeListener(notificationListener)
        super.onDestroy()
    }

    override fun onDisplayPreferenceDialog(preference: Preference) {
        if (preference.key == SettingsRegistry.NOTIFICATION_ACTIONS.key) {
            pickNotificationActions(preference as MultiSelectListPreference)
        } else {
            super.onDisplayPreferenceDialog(preference)
        }
    }

    /** The template shows three buttons: once three are ticked the others are greyed out. */
    private fun pickNotificationActions(preference: MultiSelectListPreference) {
        val builder = MaterialAlertDialogBuilder(requireContext())
        val view = LayoutInflater.from(builder.context).inflate(R.layout.layout_notification_actions, null)
        val list = view.findViewById<LinearLayout>(R.id.actions)
        val values = preference.entryValues.map { it.toString() }
        val boxes = preference.entries.mapIndexed { i, entry ->
            MaterialCheckBox(list.context).apply {
                text = entry
                isChecked = values[i] in preference.values
                list.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        }
        fun sync() {
            val full = boxes.count { it.isChecked } >= ServiceNotification.MAX_ACTIONS
            for (box in boxes) box.isEnabled = box.isChecked || !full
        }
        for (box in boxes) box.setOnCheckedChangeListener { _, _ -> sync() }
        sync()
        builder.setTitle(preference.title)
            .setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val chosen = values.filterIndexedTo(HashSet()) { i, _ -> boxes[i].isChecked }
                if (preference.callChangeListener(chosen)) preference.values = chosen
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (::notificationPermission.isInitialized) {
            notificationPermission.setSummary(
                if (NotificationManagerCompat.from(requireContext()).areNotificationsEnabled()) {
                    R.string.notification_permission_allowed
                } else {
                    R.string.notification_permission_blocked
                }
            )
        }
    }

    private fun openNotificationSettings() {
        val context = requireContext()
        val app = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            app
        }
        for (candidate in listOf(intent, app)) {
            try {
                startActivity(candidate)
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
    }

    // Appearance changes apply at once: the recreated host applies the theme and the AMOLED overlay
    // from DataStore in onCreate; posted to the next frame to stay out of the running preference/dialog transaction
    private fun applyThemeInstantly() {
        val host = activity ?: return
        host.window?.decorView?.post {
            if (!host.isFinishing && !host.isDestroyed) {
                ActivityCompat.recreate(host)
            }
        }
    }

    private companion object {
        const val KEY_NOTIFICATION_PERMISSION = "notificationPermission"
        val NOTIFICATION_KEYS = setOf(
            SettingsRegistry.NOTIFICATION_ACTIONS.key, SettingsRegistry.SHOW_DIRECT_SPEED.key,
            SettingsRegistry.SHOW_GROUP_IN_NOTIFICATION.key,
        )
    }
}
