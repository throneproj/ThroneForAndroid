package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.outbound.config.GroupProxy

class ProfileSelectActivity : ThemedActivity(R.layout.layout_empty),
    ConfigurationFragment.SelectCallback {

    companion object {
        const val EXTRA_SELECTED = "selected"
        const val EXTRA_PROFILE_ID = "id"

        /** The [GroupProxy] being picked; profiles that cannot be one are left out. */
        const val EXTRA_GROUP_PROXY = "groupProxy"

        /** The id of the profile whose handshake carrier is being picked, 0 for a new one; profiles that cannot be it are left out. */
        const val EXTRA_HANDSHAKE_OF = "handshakeOf"

        /** Whether the profile of [EXTRA_HANDSHAKE_OF] is a MASQUE one, which more profiles can carry. */
        const val EXTRA_HANDSHAKE_MASQUE = "handshakeMasque"

        /** The ids a routing profile already lists as endpoints when another one is being picked; profiles that cannot be one are left out. */
        const val EXTRA_ROUTE_ENDPOINTS = "routeEndpoints"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState != null) return
        val selected = intent.getParcelableExtra<ProxyEntity>(EXTRA_SELECTED)
        val groupProxy = intent.getStringExtra(EXTRA_GROUP_PROXY)?.let(GroupProxy::valueOf)
        val handshakeOf = if (intent.hasExtra(EXTRA_HANDSHAKE_OF)) intent.getLongExtra(EXTRA_HANDSHAKE_OF, 0L) else null

        supportFragmentManager.beginTransaction()
            .replace(
                R.id.fragment_holder,
                ConfigurationFragment.forSelection(
                    selected, R.string.select_profile, groupProxy, handshakeOf, intent.getLongArrayExtra(EXTRA_ROUTE_ENDPOINTS),
                    intent.getBooleanExtra(EXTRA_HANDSHAKE_MASQUE, false)
                )
            )
            .commitAllowingStateLoss()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent) = super.onKeyDown(keyCode, event) ||
        (supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ToolbarFragment)?.onKeyDown(keyCode, event) == true

    override fun returnProfile(profileId: Long) {
        setResult(RESULT_OK, Intent().apply {
            putExtra(EXTRA_PROFILE_ID, profileId)
        })
        finish()
    }

}
