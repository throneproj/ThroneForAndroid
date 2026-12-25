package io.nekohasekai.sagernet.ui.profile

import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.common.Pem
import io.nekohasekai.sagernet.outbound.types.OpenVpn
import io.nekohasekai.sagernet.ui.ValidationForm
import io.nekohasekai.sagernet.validation.Validation

/**
 * OpenVPN endpoint: the primary fields on the screen, the full option set through the Raw JSON preference. The
 * desktop's Advanced dialog and table checks run in OpenVpn.validate; issues of fields without a row are listed at save.
 */
class OpenVpnSettingsActivity : BindingSettingsActivity<OpenVpn>() {

    override fun createEntity() = OpenVpn()
    override val preferencesResource = R.xml.openvpn_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort")
        pbm.text("network")
        pbm.text("username")
        pbm.text("password", raw = true)
        pbm.text("static_challenge", raw = true)
        pbm.int("mtu", blankZero = true)
        pbm.bool("only_advertised_routes")
        pbm.text("tunnel_dns")
        pbm.text("tls.server_name")
        pbm.text("tls.certificate")
        pbm.text("tls.client_certificate")
        pbm.text("tls.client_key")
        pbm.text("tls.control_wrap.key")
    }

    override fun OpenVpn.writeUnboundToCache() = writeTunnelDns(tunnel_dns)

    override fun OpenVpn.readUnboundFromCache() = tls.dropReplacedPaths()

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort")
        numberInput("mtu")
        passwordSummary("password")
        pemInput(Pem.Kind.Certificate, "tls.certificate", "tls.client_certificate")
        pemInput(Pem.Kind.PrivateKey, "tls.client_key")
        pemInput(Pem.Kind.OpenVPNKey, "tls.control_wrap.key")
        // Only an imported config sets the wrap's type and direction.
        setVisible(ensureEditingOutbound().tls.control_wrap.type.isNotEmpty(), "tls.control_wrap.key")
    }

    /** edit_openvpn.cpp bindValidation: everything else it binds is checked by OpenVpn.validate. */
    override fun ValidationForm.bindValidation() {
        bind("mtu", Validation.Rules.int(0, 65535))
    }

}
