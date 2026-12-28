package io.nekohasekai.sagernet.ui.profile

import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.types.NetBird

/** NetBird endpoint (edit_netbird.cpp). */
class NetBirdSettingsActivity : BindingSettingsActivity<NetBird>() {

    override fun createEntity() = NetBird()
    override val preferencesResource = R.xml.netbird_preferences

    init {
        pbm.text("name")
        pbm.text("management_url")
        pbm.text("setup_key")
        pbm.text("hostname")
        pbm.text("exit_node")
        pbm.text("tunnel_dns")
        pbm.text("pre_shared_key")
        pbm.text("post_quantum")
        pbm.text("extra_dns_labels")
    }

    override fun NetBird.writeUnboundToCache() = writeTunnelDns(tunnel_dns)

    override fun NetBird.readUnboundFromCache() {
        management_url = management_url.ifEmpty { NetBird.DEFAULT_MANAGEMENT_URL }
        extra_dns_labels = commaItems(extra_dns_labels)
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        multilineInput("extra_dns_labels")
        passwordSummary("setup_key", empty = R.string.vpn_browser_sign_in)
        passwordSummary("pre_shared_key")
        presetTextSummary("management_url", "", NetBird.DEFAULT_MANAGEMENT_URL)
        for (key in arrayOf("hostname", "exit_node")) presetTextSummary(key, "")
    }
}
