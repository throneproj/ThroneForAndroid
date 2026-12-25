package io.nekohasekai.sagernet.ui.profile

import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.types.ShadowTls

class ShadowTLSSettingsActivity : BindingSettingsActivity<ShadowTls>() {

    override fun createEntity() = ShadowTls()
    override val preferencesResource = R.xml.shadowtls_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort")
        pbm.int("version")
        pbm.text("password", raw = true)
        TlsBlock.bind(pbm)
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort")
        passwordSummary("password")
        onMenu("version") { setVisible(it == "2" || it == "3", "password") }
        TlsBlock.setup(this, mustTls = true, without = TlsBlock.REALITY_ROWS)
    }

}
