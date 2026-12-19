package io.nekohasekai.sagernet.ui.settings

import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.root.RootClient
import io.nekohasekai.sagernet.bg.root.RootExtras
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.needReload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * General › Root, shown in VPN and Root mode: VPN + root, the root tun, capture and tethering options, the system's
 * tethering offload and battery exemptions. Each mode shows only the options that apply to it.
 */
class RootSettingsFragment : SettingsScreenFragment(R.xml.settings_root) {

    private lateinit var status: Preference
    private lateinit var offload: SwitchPreference
    private lateinit var battery: Preference

    override fun bind() {
        status = pref(KEY_STATUS)
        showStatus(RootClient.granted, null)
        status.setOnPreferenceClickListener {
            lifecycleScope.launch {
                if (!RootClient.granted && !requestRoot()) toast(R.string.root_no_access)
                refresh()
            }
            true
        }

        val rootMode = DataStore.rootMode
        for (key in ROOT_MODE_KEYS) pref<Preference>(key).isVisible = rootMode
        val vpnRedirect = pref<SwitchPreference>(Key.ROOT_VPN_REDIRECT)
        vpnRedirect.isVisible = !rootMode
        // VPN mode locks the ports only with VPN + root.
        val portLock = pref<Preference>(Key.ROOT_PORT_LOCK)
        portLock.isEnabled = rootMode || vpnRedirect.isChecked
        vpnRedirect.setOnPreferenceChangeListener { _, newValue ->
            if (newValue == true) {
                enableVpnRedirect(vpnRedirect, portLock)
                return@setOnPreferenceChangeListener false
            }
            portLock.isEnabled = false
            needReload()
            true
        }

        reloadOn(
            Key.ROOT_TPROXY, Key.ROOT_HIDE_INTERFACE, Key.ROOT_PORT_LOCK, Key.ROOT_DNS_ALL_APPS, Key.ROOT_OTHER_USERS,
        )
        checkText(Key.ROOT_INTERFACE_NAME, R.string.invalid_value) { INTERFACE_NAME.matches(it) && it != "." && it != ".." }

        // Hotspot only captures no app, so the app options do not apply while it is on.
        val tether = pref<SwitchPreference>(Key.ROOT_TETHER)
        val hotspotOnly = pref<SwitchPreference>(Key.ROOT_HOTSPOT_ONLY)
        val appOptions = listOf(pref<Preference>(Key.ROOT_DNS_ALL_APPS), pref<Preference>(Key.ROOT_OTHER_USERS))
        fun syncAppOptions(tetherOn: Boolean = tether.isChecked, hotspotOn: Boolean = hotspotOnly.isChecked) {
            for (option in appOptions) option.isEnabled = !(tetherOn && hotspotOn)
        }
        syncAppOptions()
        tether.setOnPreferenceChangeListener { _, newValue ->
            syncAppOptions(tetherOn = newValue as Boolean)
            needReload()
            true
        }
        hotspotOnly.setOnPreferenceChangeListener { _, newValue ->
            syncAppOptions(hotspotOn = newValue as Boolean)
            needReload()
            true
        }

        offload = pref(KEY_TETHER_OFFLOAD)
        offload.isEnabled = false
        offload.setOnPreferenceChangeListener { _, newValue ->
            val disabled = newValue as Boolean
            lifecycleScope.launch {
                val stored = withContext(Dispatchers.IO) {
                    runCatching {
                        RootClient.setTetherOffloadDisabled(disabled)
                        RootClient.isTetherOffloadDisabled()
                    }.getOrNull()
                }
                if (stored == null) toast(R.string.root_no_access)
                showOffload(stored)
            }
            true
        }

        pref<SwitchPreference>(Key.ROOT_HIDE_VPN_SERVICE).setOnPreferenceChangeListener { _, newValue ->
            RootExtras.syncVpnServiceComponent(requireContext(), hide = newValue as Boolean)
            true
        }

        battery = pref(KEY_BATTERY_EXEMPTIONS)
        battery.setOnPreferenceClickListener {
            applyBatteryExemptions()
            true
        }
        showBattery()
    }

    override fun onResume() {
        super.onResume()
        if (!::status.isInitialized) return
        // Probing binds root in :bg, which can prompt: plain VPN mode probes only after a tap on the status.
        if (DataStore.rootMode || DataStore.rootVpnRedirect || RootClient.granted) refresh()
        showBattery()
    }

    private suspend fun requestRoot(): Boolean =
        withContext(Dispatchers.IO) { runCatching { RootClient.requestRoot() }.getOrDefault(false) }

    /** VPN + root asks the root manager first; without root the switch stays off. */
    private fun enableVpnRedirect(vpnRedirect: SwitchPreference, portLock: Preference) {
        vpnRedirect.isEnabled = false
        lifecycleScope.launch {
            val granted = try {
                requestRoot()
            } finally {
                vpnRedirect.isEnabled = true
            }
            if (!granted) {
                toast(R.string.root_no_access)
                return@launch
            }
            vpnRedirect.isChecked = true
            portLock.isEnabled = true
            needReload()
            refresh()
        }
    }

    private fun applyBatteryExemptions() {
        val context = requireContext().applicationContext
        battery.isEnabled = false
        lifecycleScope.launch {
            val applied = try {
                withContext(Dispatchers.IO) {
                    runCatching { RootExtras.applyBatteryExemptions(context) }.getOrDefault(false)
                }
            } finally {
                battery.isEnabled = true
            }
            if (applied) refresh() else toast(R.string.root_no_access)
            showBattery()
        }
    }

    private fun refresh() {
        lifecycleScope.launch {
            val probe = withContext(Dispatchers.IO) { runCatching { RootClient.probe() }.getOrNull() }
            showStatus(probe != null, probe?.let(::describe))
            showOffload(
                if (probe == null) null
                else withContext(Dispatchers.IO) { runCatching { RootClient.isTetherOffloadDisabled() }.getOrNull() }
            )
        }
    }

    private fun showStatus(granted: Boolean, details: String?) {
        status.setTitle(if (granted) R.string.root_status_granted else R.string.root_no_access)
        status.setIcon(if (granted) R.drawable.ic_baseline_check_circle_24 else R.drawable.ic_baseline_warning_24)
        status.summary = details?.ifEmpty { null }
    }

    /** The switch reads the system setting; without root it can neither read nor write it. */
    private fun showOffload(disabled: Boolean?) {
        offload.isEnabled = disabled != null
        offload.isChecked = disabled == true
    }

    /** What still holds the app back, or "Exempt". */
    private fun showBattery() {
        val state = RootExtras.batteryState(requireContext())
        battery.summary = if (state.exempt) {
            getString(R.string.root_battery_exempt)
        } else {
            listOfNotNull(
                getString(R.string.root_battery_restricted).takeIf { state.restricted },
                getString(R.string.root_battery_optimized).takeIf { state.optimized },
                state.standbyBucket?.let {
                    getString(R.string.root_battery_standby, STANDBY_BUCKETS[it] ?: it.toString())
                },
            ).joinToString(" · ")
        }
    }

    /** The root solution and the kernel release, as the probe reports them. */
    private fun describe(probe: JSONObject): String = listOfNotNull(
        ROOT_SOLUTIONS[probe.optString("root_solution")],
        probe.optString("kernel").ifEmpty { null },
    ).joinToString(" · ")

    private companion object {
        const val KEY_STATUS = "rootStatus"
        const val KEY_TETHER_OFFLOAD = "rootTetherOffload"
        const val KEY_BATTERY_EXEMPTIONS = "rootBatteryExemptions"

        /** Root mode's own options; VPN mode shows VPN + root instead. */
        val ROOT_MODE_KEYS = listOf(
            Key.ROOT_TPROXY, Key.ROOT_HIDE_INTERFACE, Key.ROOT_INTERFACE_NAME, Key.ROOT_DNS_ALL_APPS,
            Key.ROOT_OTHER_USERS, Key.ROOT_TETHER, Key.ROOT_HOTSPOT_ONLY, Key.ROOT_HIDE_VPN_SERVICE,
        )

        /** The names RootTunOptions takes: at most IFNAMSIZ - 1 characters. */
        val INTERFACE_NAME = Regex("[A-Za-z0-9_.-]{1,15}")

        val ROOT_SOLUTIONS = mapOf("magisk" to "Magisk", "kernelsu" to "KernelSU", "apatch" to "APatch")

        /** Standby buckets below active, named as the system's developer options show them. */
        val STANDBY_BUCKETS =
            mapOf(20 to "WORKING_SET", 30 to "FREQUENT", 40 to "RARE", 45 to "RESTRICTED", 50 to "NEVER")
    }
}
