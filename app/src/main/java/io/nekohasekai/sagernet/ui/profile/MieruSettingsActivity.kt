package io.nekohasekai.sagernet.ui.profile

import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.outbound.types.MIERU_FIRST_PACKET_FRAGMENT_PATTERN
import io.nekohasekai.sagernet.outbound.types.MIERU_HTTP_NONCE_PATTERN
import io.nekohasekai.sagernet.outbound.types.Mieru
import io.nekohasekai.sagernet.outbound.types.MieruChecks
import io.nekohasekai.sagernet.outbound.types.mieruMergeTrafficPattern
import io.nekohasekai.sagernet.outbound.types.mieruSplitBinding
import io.nekohasekai.sagernet.ui.ValidationForm
import io.nekohasekai.sagernet.validation.Validation

/** edit_mieru.cpp: one Server Ports row edits server_ports and port_bindings. */
class MieruSettingsActivity : BindingSettingsActivity<Mieru>() {

    override fun createEntity() = Mieru()
    override val preferencesResource = R.xml.mieru_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort")
        pbm.text("transport")
        pbm.text("username")
        pbm.text("password")
        pbm.text("multiplexing")
        pbm.text("handshake_mode")
        pbm.int("mtu")
        pbm.text("traffic_pattern")
    }

    override fun Mieru.writeUnboundToCache() {
        val store = DataStore.profileCacheStore
        val ports = Validation.items(server_ports, Validation.Split.Comma) + Validation.items(port_bindings, Validation.Split.Comma)
        store.putString(KEY_PORTS, ports.joinToString(","))
        if (mtu == 0) store.putString("mtu", "")
    }

    // Plain ranges stay in server_ports; single ports and anything with its own protocol become port bindings.
    override fun Mieru.readUnboundFromCache() {
        val ranges = ArrayList<String>()
        val bindings = ArrayList<String>()
        for (item in Validation.items(DataStore.profileCacheStore.getString(KEY_PORTS).orEmpty(), Validation.Split.Comma)) {
            val (port, protocol) = mieruSplitBinding(item)
            if (protocol.isEmpty() && port.contains('-')) ranges.add(port)
            else bindings.add(if (protocol.isEmpty()) port else "$port/$protocol")
        }
        server_ports = ranges.joinToString(",")
        port_bindings = bindings.joinToString(",")
        transport = transport.trim()
        traffic_pattern = traffic_pattern.trim()
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort")
        numberInput("mtu")
        passwordSummary("password")
        // Presets set only their own fields, so they combine with each other and with a pasted pattern.
        for ((key, preset) in listOf(
            "traffic_pattern_preset" to MIERU_HTTP_NONCE_PATTERN,
            "traffic_pattern_preset_fragment" to MIERU_FIRST_PACKET_FRAGMENT_PATTERN,
        )) {
            findPreference<Preference>(key)?.setOnPreferenceClickListener {
                findPreference<EditTextPreference>("traffic_pattern")?.let { it.text = mieruMergeTrafficPattern(it.text.orEmpty(), preset) }
                true
            }
        }
    }

    override fun issueKey(field: String): String? = if (field == "port_bindings") KEY_PORTS else null

    override fun ValidationForm.bindValidation() {
        bind(KEY_PORTS) { MieruChecks.mieruPortBindings(it) }
        bind("mtu") { MieruChecks.mieruMtu(it) }
    }

    private companion object {
        const val KEY_PORTS = "server_ports"
    }

}
