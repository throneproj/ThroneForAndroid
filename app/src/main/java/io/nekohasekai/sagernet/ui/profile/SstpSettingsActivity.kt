package io.nekohasekai.sagernet.ui.profile

import androidx.preference.EditTextPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.Pem
import io.nekohasekai.sagernet.outbound.types.Sstp
import io.nekohasekai.sagernet.outbound.types.SstpChecks
import io.nekohasekai.sagernet.outbound.types.TUNNEL_DNS_NONE
import io.nekohasekai.sagernet.outbound.types.TUNNEL_DNS_PREFER
import io.nekohasekai.sagernet.outbound.types.TUNNEL_DNS_STRICT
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
        pbm.text("password")
        pbm.text("client_certificate")
        pbm.text("client_key")
        pbm.text("identity")
        TlsBlock.bind(pbm)
        pbm.int("mtu")
        pbm.bool("mppe")
        pbm.text("eap_server_name")
        pbm.text("eap_certificate")
        pbm.bool("eap_insecure")
    }

    // edit_sstp.cpp onStart: a value the menu does not list selects its fallback; EditorNumText shows 0 as empty.
    override fun Sstp.writeUnboundToCache() {
        val store = DataStore.profileCacheStore
        store.putString("tunnel_dns", tunnel_dns.takeIf { it in TUNNEL_DNS_MODES } ?: TUNNEL_DNS_PREFER)
        if (mtu == 0) store.putString("mtu", "")
        store.putStringSet(KEY_AUTH_METHODS, SstpChecks.AUTH_METHODS.filterTo(LinkedHashSet()) { it in auth_methods })
    }

    override fun Sstp.readUnboundFromCache() {
        host = QtStrings.trimmed(host)
        username = QtStrings.trimmed(username)
        identity = QtStrings.trimmed(identity)
        eap_server_name = QtStrings.trimmed(eap_server_name)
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
        defaultSummary("host")
        defaultSummary("identity")
        defaultSummary("eap_server_name")
        defaultSummary("mtu", "1500")
        findPreference<MultiSelectListPreference>(KEY_AUTH_METHODS)?.let { row ->
            row.summaryProvider = Preference.SummaryProvider<MultiSelectListPreference> { pref ->
                pref.entryValues.indices.filter { pref.entryValues[it].toString() in pref.values }
                    .joinToString(", ") { pref.entries[it] }
                    .ifEmpty { pref.context.getString(R.string.sstp_auth_methods_any) }
            }
        }
    }

    private fun PreferenceFragmentCompat.defaultSummary(key: String, value: String? = null) {
        findPreference<EditTextPreference>(key)?.summaryProvider = Preference.SummaryProvider<EditTextPreference> { pref ->
            pref.text.orEmpty().trim().ifEmpty {
                if (value == null) pref.context.getString(R.string.setting_default)
                else pref.context.getString(R.string.setting_default_value, value)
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
        private val TUNNEL_DNS_MODES = listOf(TUNNEL_DNS_NONE, TUNNEL_DNS_PREFER, TUNNEL_DNS_STRICT)
    }
}
