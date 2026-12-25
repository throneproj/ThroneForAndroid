package io.nekohasekai.sagernet.ui.profile

import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.types.Http
import io.nekohasekai.sagernet.ui.ValidationForm

class HttpSettingsActivity : BindingSettingsActivity<Http>() {

    override fun createEntity() = Http()
    override val preferencesResource = R.xml.http_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort")
        pbm.text("username")
        pbm.text("password", raw = true)
        pbm.text("path")
        pbm.text("headers")
        pbm.int("version")
        pbm.bool("disable_version_fallback")
        pbm.text("connection_rotation_interval")
        TlsBlock.bind(pbm)
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort")
        passwordSummary("password")
        multilineInput("headers")
        TlsBlock.setup(this, mustTls = false)
        onMenu("version") { TlsBlock.setQuic(this, it == "3", fallback = true) }
    }

    override fun ValidationForm.bindValidation() {
        bind("headers", ::headerPairs)
    }

}
