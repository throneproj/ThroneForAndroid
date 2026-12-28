package io.nekohasekai.sagernet.ui.profile

import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.types.Tailscale
import io.nekohasekai.sagernet.outbound.types.TailscaleChecks
import io.nekohasekai.sagernet.ui.ValidationForm

/** Tailscale endpoint (edit_tailscale.cpp); the desktop's Advanced section is the Relay servers category. */
class TailscaleSettingsActivity : BindingSettingsActivity<Tailscale>() {

    override fun createEntity() = Tailscale()
    override val preferencesResource = R.xml.tailscale_preferences

    init {
        pbm.text("name")
        pbm.text("control_url")
        pbm.text("auth_key", raw = true)
        pbm.text("hostname")
        pbm.bool("ephemeral")
        pbm.text("exit_node")
        pbm.bool("exit_node_allow_lan_access")
        pbm.bool("advertise_exit_node")
        pbm.bool("accept_routes")
        pbm.text("advertise_routes")
        pbm.bool("globalDNS")
        pbm.int("derp_region", blankZero = true)
        pbm.text("derp_servers")
        pbm.bool("disable_control_derp_servers")
    }

    override fun Tailscale.readUnboundFromCache() {
        control_url = control_url.ifEmpty { Tailscale.DEFAULT_CONTROL_URL }
        advertise_routes = commaItems(advertise_routes)
        derp_servers = commaItems(derp_servers)
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        numberInput("derp_region")
        multilineInput("advertise_routes", "derp_servers")
        passwordSummary("auth_key", empty = R.string.vpn_browser_sign_in)
        presetTextSummary("control_url", "", Tailscale.DEFAULT_CONTROL_URL)
        for (key in arrayOf("hostname", "derp_region")) presetTextSummary(key, "")
    }

    /** Number text the binding would read as 0; Tailscale.validate checks the rest. */
    override fun ValidationForm.bindValidation() {
        bind("derp_region", TailscaleChecks::derpRegion)
    }
}
