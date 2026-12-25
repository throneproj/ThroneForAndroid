package io.nekohasekai.sagernet.ui.profile

import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.outbound.types.MASQUE_CLIENT_DEFAULT_MTU
import io.nekohasekai.sagernet.outbound.types.MASQUE_CLIENT_DEFAULT_PATH
import io.nekohasekai.sagernet.outbound.types.MASQUE_CLIENT_DEFAULT_PROTOCOL
import io.nekohasekai.sagernet.outbound.types.MasqueClient
import io.nekohasekai.sagernet.outbound.types.MasqueClientChecks
import io.nekohasekai.sagernet.ui.ValidationForm
import io.nekohasekai.sagernet.validation.hostPrefixed

/** MASQUE IP endpoint (sing-box masque-client): sign-in, path and HTTP version up front, the rest under Advanced. */
class MasqueClientSettingsActivity : BindingSettingsActivity<MasqueClient>() {

    override fun createEntity() = MasqueClient()
    override val preferencesResource = R.xml.masque_client_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort")
        pbm.text("username")
        pbm.text("password", raw = true)
        pbm.text("path")
        pbm.int("version")
        pbm.bool("disable_version_fallback")
        pbm.text("connection_rotation_interval")
        pbm.text("http2_connect_mode")
        pbm.bool("capsule_include_context_id")
        pbm.text("protocol")
        pbm.text("address")
        pbm.int("mtu", blankZero = true)
        pbm.text("headers")
        TlsBlock.bind(pbm)
        QuicBlock.bind(pbm)
        DialBlock.bindQuicOpener(pbm)
    }

    // The menu lists "" for Extended.
    override fun MasqueClient.writeUnboundToCache() {
        DataStore.profileCacheStore.putString("http2_connect_mode", if (http2_connect_mode == "plain") "plain" else "")
    }

    override fun MasqueClient.readUnboundFromCache() {
        // Comma-separated addresses are accepted too, and bare ones are saved with /32 or /128.
        address = hostPrefixed(address.flatMap { it.replace(" ", "").split(',') })
    }

    override fun ValidationForm.bindValidation() {
        bind("mtu", MasqueClientChecks::mtu)
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort")
        numberInput("mtu")
        passwordSummary("password")
        multilineInput("address", "headers")
        presetTextSummary("path", "", MASQUE_CLIENT_DEFAULT_PATH)
        presetTextSummary("protocol", "", MASQUE_CLIENT_DEFAULT_PROTOCOL)
        presetTextSummary("mtu", "", MASQUE_CLIENT_DEFAULT_MTU.toString())
        findPreference<EditTextPreference>("address")?.summaryProvider = Preference.SummaryProvider<EditTextPreference> {
            it.text.orEmpty().trim().ifEmpty { it.context.getString(R.string.masque_client_address_auto) }
        }
        TlsBlock.setup(this, mustTls = true, without = TlsBlock.REALITY_ROWS + "tls.alpn")
        QuicBlock.setup(this)

        // HTTP/1.1 reads no QUIC or HTTP/2 fields, HTTP/2 only the HTTP/2 ones; Auto tries HTTP/3 first.
        onMenu("version") { version ->
            TlsBlock.setQuic(this, version != "1" && version != "2", fallback = true)
            findPreference<Preference>("http2_connect_mode")?.isEnabled = version != "1"
            findPreference<Preference>("quicCategory")?.isEnabled = version != "1"
            for (key in arrayOf("quic.initial_packet_size", "quic.disable_path_mtu_discovery", "dial.quic_opener")) {
                findPreference<Preference>(key)?.isEnabled = version != "2"
            }
        }
    }

}
