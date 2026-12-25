package io.nekohasekai.sagernet.ui.profile

import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.outbound.common.Pem
import io.nekohasekai.sagernet.outbound.types.IKEV2_AUTH_CERTIFICATE
import io.nekohasekai.sagernet.outbound.types.IKEV2_AUTH_EAP_MSCHAPV2
import io.nekohasekai.sagernet.outbound.types.IKEV2_AUTH_EAP_TLS
import io.nekohasekai.sagernet.outbound.types.IKEV2_AUTH_PSK
import io.nekohasekai.sagernet.outbound.types.Ikev2
import io.nekohasekai.sagernet.outbound.types.Ikev2Checks
import io.nekohasekai.sagernet.ui.ValidationForm
import io.nekohasekai.sagernet.validation.Validation

/**
 * IKEv2 endpoint (edit_ikev2.cpp): the authentication method shows its own rows, and the desktop's Advanced dialog
 * (edit_ikev2_advanced.cpp) is the Advanced category, whose rows the transport rules out stay visible but disabled.
 */
class Ikev2SettingsActivity : BindingSettingsActivity<Ikev2>() {

    override fun createEntity() = Ikev2()
    override val preferencesResource = R.xml.ikev2_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort", blankZero = true)
        pbm.text("transport")
        pbm.text("remote_id")
        pbm.text("local_id")
        pbm.text("certificate")
        pbm.bool("only_advertised_routes")
        pbm.text("tunnel_dns")
        pbm.text("auth")
        pbm.text("pre_shared_key", raw = true)
        pbm.text("username")
        pbm.text("password", raw = true)
        pbm.text("eap_identity")
        pbm.text("eap_server_name")
        pbm.text("client_certificate")
        pbm.text("client_key")
        pbm.text("eap_certificate")
        pbm.int("nat_traversal_port", blankZero = true)
        pbm.bool("tcp_fallback")
        pbm.int("tcp_fallback_port", blankZero = true)
        pbm.int("mtu", blankZero = true)
        pbm.text("dpd_interval")
        pbm.text("ike_proposals")
        pbm.text("esp_proposals")
        pbm.text("post_quantum")
        pbm.text("ike_lifetime")
        pbm.text("child_lifetime")
    }

    private var selectedTransport = "udp"
    private var tcpFallback = false

    // edit_ikev2.cpp onStart: a value the menus do not list selects their fallback.
    override fun Ikev2.writeUnboundToCache() {
        val store = DataStore.profileCacheStore
        store.putString("transport", transport.takeIf { it in Ikev2Checks.TRANSPORTS } ?: "udp")
        store.putString("auth", auth.takeIf { it in Ikev2Checks.AUTHS } ?: IKEV2_AUTH_EAP_MSCHAPV2)
        writeTunnelDns(tunnel_dns)
        store.putString("post_quantum", post_quantum.takeIf { it in Ikev2Checks.POST_QUANTUM } ?: "")
    }

    // edit_ikev2.cpp saveInto: the rows the method hides are cleared.
    override fun Ikev2.readUnboundFromCache() {
        if (transport == "udp") transport = ""
        val certificateAuth = auth == IKEV2_AUTH_CERTIFICATE || auth == IKEV2_AUTH_EAP_TLS
        if (auth != IKEV2_AUTH_PSK) pre_shared_key = ""
        if (auth != IKEV2_AUTH_EAP_MSCHAPV2) {
            username = ""
            password = ""
        }
        if (!certificateAuth) {
            client_certificate = ArrayList()
            client_key = ArrayList()
        }
        if (auth != IKEV2_AUTH_EAP_TLS) {
            eap_identity = ""
            eap_server_name = ""
            eap_certificate = ArrayList()
        }
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort", "nat_traversal_port", "tcp_fallback_port")
        numberInput("mtu")
        passwordSummary("pre_shared_key", "password")
        multilineInput("ike_proposals", "esp_proposals")
        pemInput(Pem.Kind.Certificate, "certificate", "client_certificate", "eap_certificate")
        pemInput(Pem.Kind.PrivateKey, "client_key")

        // The desktop placeholders and "Empty: …" tooltips: the core's defaults.
        presetTextSummary("nat_traversal_port", "", "4500")
        presetTextSummary("tcp_fallback_port", "", "4500")
        presetTextSummary("mtu", "")
        presetTextSummary("dpd_interval", "", "2m")
        presetTextSummary("ike_proposals", "")
        presetTextSummary("esp_proposals", "")
        presetTextSummary("ike_lifetime", "", "4h")
        presetTextSummary("child_lifetime", "", "2h")

        onMenu("auth") { method ->
            val certificateAuth = method == IKEV2_AUTH_CERTIFICATE || method == IKEV2_AUTH_EAP_TLS
            val eapTls = method == IKEV2_AUTH_EAP_TLS
            setVisible(method == IKEV2_AUTH_PSK, "pre_shared_key")
            setVisible(method == IKEV2_AUTH_EAP_MSCHAPV2, "username", "password")
            setVisible(eapTls, "eap_identity", "eap_server_name", "eap_certificate")
            setVisible(certificateAuth, "client_certificate", "client_key")
        }
        // The port follows the transport while it still holds the previous transport's default.
        var previous: String? = null
        onMenu("transport") { selected ->
            selectedTransport = selected.ifEmpty { "udp" }
            val last = previous
            val port = findPreference<EditTextPreference>("serverPort")
            if (last != null && port != null && port.text.orEmpty().trim() == Ikev2Checks.defaultPort(last).toString()) {
                port.text = Ikev2Checks.defaultPort(selectedTransport).toString()
            }
            previous = selectedTransport
            presetTextSummary("serverPort", "", Ikev2Checks.defaultPort(selectedTransport).toString())
            updateAdvanced()
        }
        onSwitch("tcp_fallback") { on ->
            tcpFallback = on
            updateAdvanced()
        }
    }

    /** edit_ikev2_advanced.cpp updateControls. */
    private fun PreferenceFragmentCompat.updateAdvanced() {
        val tcp = selectedTransport == "tcp"
        findPreference<Preference>("nat_traversal_port")?.isEnabled = Ikev2Checks.udpTransport(selectedTransport)
        findPreference<Preference>("tcp_fallback")?.isEnabled = !tcp
        findPreference<Preference>("tcp_fallback_port")?.isEnabled = !tcp && tcpFallback
    }

    override fun issueKey(field: String): String? = when (field) {
        "eap_tls.client_certificate" -> "client_certificate"
        "eap_tls.client_key" -> "client_key"
        "eap_tls.server_name" -> "eap_server_name"
        "eap_tls.certificate" -> "eap_certificate"
        else -> null
    }

    /** Number text the binding would read as 0 (edit_ikev2_advanced.cpp bindValidation); Ikev2.validate checks the rest. */
    override fun ValidationForm.bindValidation() {
        bind("nat_traversal_port", Ikev2Checks::optionalPort)
        bind("tcp_fallback_port", Ikev2Checks::optionalPort)
        bind("mtu", Validation.Rules.int(0, 65535))
    }
}
