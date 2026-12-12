package io.nekohasekai.sagernet.ui.profile

import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.outbound.types.Shadowsocks
import io.nekohasekai.sagernet.outbound.types.shadowsocksPluginName
import io.nekohasekai.sagernet.ui.json.ProfileJson

class ShadowsocksSettingsActivity : BindingSettingsActivity<Shadowsocks>() {

    override fun createEntity() = Shadowsocks()
    override val preferencesResource = R.xml.shadowsocks_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort")
        pbm.text("method")
        pbm.text("password")
        pbm.text("plugin")
        pbm.text("plugin_opts")
        pbm.bool("uot")
        MuxBlock.bind(pbm)
    }

    override fun Shadowsocks.init() {
        pbm.writeToCacheAll(this)
        DataStore.profileCacheStore.putString(KEY_RAW_JSON, ProfileJson.text(this))
        // edit_shadowsocks.cpp: older entries may hold a plugin under another of its names
        DataStore.profileCacheStore.putString("plugin", shadowsocksPluginName(plugin))
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort")
        passwordSummary("password")
        MuxBlock.setup(this)
        // The core builds no multiplex client while UDP over TCP is on.
        onSwitch("uot") { findPreference<PreferenceCategory>("muxCategory")?.isEnabled = !it }
    }

}
