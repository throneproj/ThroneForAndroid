package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.os.Bundle
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore

class SwitchActivity : ThemedActivity(R.layout.layout_empty),
    ConfigurationFragment.SelectCallback {

    override val isDialog = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState != null) return
        supportFragmentManager.beginTransaction()
            .replace(
                R.id.fragment_holder,
                ConfigurationFragment.forSelection(null, R.string.action_switch)
            )
            .commitAllowingStateLoss()
    }

    /** A running service switches in place (a no-op for its own profile); a stopped one only changes the selection. */
    override fun returnProfile(profileId: Long) {
        DataStore.selectedProxy = profileId
        sendBroadcast(
            Intent(Action.SWITCH_PROFILE).setPackage(packageName).putExtra(Action.EXTRA_PROFILE_ID, profileId)
        )
        finish()
    }
}
