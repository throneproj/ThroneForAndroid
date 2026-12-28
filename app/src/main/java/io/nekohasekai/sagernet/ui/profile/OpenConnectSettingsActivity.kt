package io.nekohasekai.sagernet.ui.profile

import androidx.preference.EditTextPreference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.outbound.common.Pem
import io.nekohasekai.sagernet.outbound.types.OpenConnect
import io.nekohasekai.sagernet.outbound.types.OpenConnectChecks
import io.nekohasekai.sagernet.ui.ValidationForm
import io.nekohasekai.sagernet.ui.warp.setFieldText
import io.nekohasekai.sagernet.validation.Validation

/**
 * OpenConnect endpoint: the primary fields on the screen, the full option set through the Raw JSON preference. The
 * desktop's Advanced dialog and table checks run in OpenConnect.validate; issues of fields without a row are listed at save.
 */
class OpenConnectSettingsActivity : BindingSettingsActivity<OpenConnect>() {

    override fun createEntity() = OpenConnect()
    override val preferencesResource = R.xml.openconnect_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort")
        pbm.text("server_path")
        pbm.text("flavor")
        pbm.text("username")
        pbm.text("password", raw = true)
        pbm.text("auth_group")
        pbm.int("mtu", blankZero = true)
        pbm.bool("only_advertised_routes")
        pbm.text("tunnel_dns")
        pbm.text("tls.server_name")
        pbm.bool("tls.insecure")
        pbm.text("tls.certificate_authority")
        pbm.text("tls.client_certificate")
        pbm.text("tls.client_key")
    }

    override fun OpenConnect.writeUnboundToCache() = writeTunnelDns(tunnel_dns)

    override fun OpenConnect.readUnboundFromCache() = tls.dropReplacedPaths()

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort")
        findPreference<EditTextPreference>("server")?.setOnPreferenceChangeListener { _, value -> !splitServerUrl(value as String) }
        numberInput("mtu")
        passwordSummary("password")
        pemInput(Pem.Kind.Certificate, "tls.certificate_authority", "tls.client_certificate")
        pemInput(Pem.Kind.PrivateKey, "tls.client_key")
    }

    /** Spreads a pasted server URL, such as https://vpn.example.com:8443/?secret, over the fields; false when [text] is none. */
    private fun PreferenceFragmentCompat.splitServerUrl(text: String): Boolean {
        if ('/' !in text && '?' !in text) return false
        val url = OpenConnect().apply { setServerUrl(text) }
        if (url.server.isEmpty()) return false
        setFieldText("server", url.server)
        setFieldText("serverPort", (if (url.serverPort > 0) url.serverPort else DEFAULT_PORT).toString())
        setFieldText("server_path", url.server_path)
        return true
    }

    /** edit_openconnect.cpp bindValidation: everything else it binds is checked by OpenConnect.validate. */
    override fun ValidationForm.bindValidation() {
        bind("mtu", Validation.Rules.int(0, 65535))
        // The reported OS is set in Raw JSON, so the protocol row says why the pair fails.
        addRule(listOf("flavor")) {
            val os = ensureEditingOutbound().reported_os
            val flavor = DataStore.profileCacheStore.getString("flavor").orEmpty().trim()
            if (OpenConnectChecks.openConnectReportedOs(flavor, os).isEmpty()) ""
            else getString(R.string.validation_oc_flavor_reported_os, os)
        }
    }

    private companion object {
        const val DEFAULT_PORT = 443
    }

}
