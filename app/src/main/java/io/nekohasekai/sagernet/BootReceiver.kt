package io.nekohasekai.sagernet

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import io.nekohasekai.sagernet.bg.AppInstall
import io.nekohasekai.sagernet.bg.NetworkActions
import io.nekohasekai.sagernet.bg.tryStore
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.app

class BootReceiver : BroadcastReceiver() {
    companion object {
        private val componentName by lazy { ComponentName(app, BootReceiver::class.java) }
        var enabled: Boolean
            get() = app.packageManager.getComponentEnabledSetting(componentName) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            set(value) = app.packageManager.setComponentEnabledSetting(
                componentName, if (value) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP
            )
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!DataStore.rememberEnable) {   // sanity check
            enabled = false
            return
        }

        val doStart = when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> false // DataStore.directBootAware
            else -> SagerNet.user.isUserUnlocked
        } && DataStore.selectedProxy > 0

        if (doStart) SagerNet.startService(NetworkActions.Start.AUTOMATIC)
    }
}

/**
 * Always enabled, unlike [BootReceiver]: MY_PACKAGE_REPLACED restarts the connection the update interrupted, or
 * auto-connects when remember_enable is on.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    companion object {
        private val install get() = AppInstall.time

        /**
         * Whether the connection is on, running or paused (:bg only). Stored as the install it runs in: another one's
         * mark is left when the app was replaced, this one's when the process only died.
         */
        var connectionOn: Boolean
            get() = DataStore.resumeAfterUpdate == install
            set(value) = tryStore { DataStore.resumeAfterUpdate = if (value) install else 0L }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // On in this install already: the system has started the always-on VPN again.
        val interrupted = DataStore.resumeAfterUpdate != 0L && !connectionOn
        if (interrupted) connectionOn = false
        if ((interrupted || DataStore.rememberEnable) && DataStore.selectedProxy > 0 && SagerNet.user.isUserUnlocked) {
            // An interrupted connection goes on as it was, with what the user chose by hand on this network.
            SagerNet.startService(if (interrupted) NetworkActions.Start.RESTART else NetworkActions.Start.AUTOMATIC)
        }
    }
}
