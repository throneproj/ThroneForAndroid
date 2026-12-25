package io.nekohasekai.sagernet.ui.profile

import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.outbound.common.Pem
import io.nekohasekai.sagernet.outbound.types.Sstp
import io.nekohasekai.sagernet.outbound.types.SstpChecks
import io.nekohasekai.sagernet.ui.ValidationForm

/**
 * SSTP endpoint (edit_sstp.cpp); the desktop's Advanced dialog (edit_sstp_advanced.cpp) is the Advanced and
 * Inner TLS categories.
 */
class SstpSettingsActivity : BindingSettingsActivity<Sstp>() {

    override fun createEntity() = Sstp()
    override val preferencesResource = R.xml.sstp_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort")
        pbm.text("host")
        pbm.bool("only_advertised_routes")
        pbm.text("tunnel_dns")
        pbm.text("username")
        pbm.text("password", raw = true)
        pbm.text("client_certificate")
        pbm.text("client_key")
        pbm.text("identity")
        TlsBlock.bind(pbm)
        pbm.int("mtu", blankZero = true)
        pbm.bool("mppe")
        pbm.text("eap_server_name")
        pbm.text("eap_certificate")
        pbm.bool("eap_insecure")
    }

    override fun Sstp.writeUnboundToCache() {
        writeTunnelDns(tunnel_dns)
        DataStore.profileCacheStore.putStringSet(KEY_AUTH_METHODS, SstpChecks.AUTH_METHODS.filterTo(LinkedHashSet()) { it in auth_methods })
    }

    override fun Sstp.readUnboundFromCache() {
        // The client offers the methods in list order, so an unchanged selection keeps an imported order.
        val checked = DataStore.profileCacheStore.getStringSet(KEY_AUTH_METHODS).orEmpty()
        if (checked != auth_methods.toSet()) auth_methods = SstpChecks.AUTH_METHODS.filterTo(ArrayList()) { it in checked }
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort")
        numberInput("mtu")
        passwordSummary("password")
        pemInput(Pem.Kind.Certificate, "client_certificate", "eap_certificate")
        pemInput(Pem.Kind.PrivateKey, "client_key")
        TlsBlock.setup(this, mustTls = true)

        // The desktop placeholders and "Empty: …" tooltips.
        for (key in arrayOf("host", "identity", "eap_server_name")) presetTextSummary(key, "")
        presetTextSummary("mtu", "", "1500")
        findPreference<MultiSelectListPreference>(KEY_AUTH_METHODS)?.let { row ->
            row.summaryProvider = Preference.SummaryProvider<MultiSelectListPreference> { pref ->
                pref.entryValues.indices.filter { pref.entryValues[it].toString() in pref.values }
                    .joinToString(", ") { pref.entries[it] }
                    .ifEmpty { pref.context.getString(R.string.sstp_auth_methods_any) }
            }
        }
    }

    override fun issueKey(field: String): String? = when (field) {
        "eap_tls.client_certificate", "eap_tls" -> "client_certificate"
        "eap_tls.client_key" -> "client_key"
        "eap_tls.server_name" -> "eap_server_name"
        "eap_tls.certificate" -> "eap_certificate"
        else -> null
    }

    /** Number text the binding would read as 0; Sstp.validate checks the rest. */
    override fun ValidationForm.bindValidation() {
        bind("mtu", SstpChecks::sstpMtu)
    }

    companion object {
        private const val KEY_AUTH_METHODS = "auth_methods"
    }
}
