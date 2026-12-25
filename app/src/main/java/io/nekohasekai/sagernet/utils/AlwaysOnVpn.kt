package io.nekohasekai.sagernet.utils

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.DataStore

/** Whether Throne is the always-on VPN of this user (API 29+). Android only tells while a tunnel of the app is up. */
object AlwaysOnVpn {

    enum class State { UNKNOWN, OFF, ON, LOCKDOWN }

    // VpnService.isAlwaysOn asks the system about the calling app, so an instance that never runs can ask.
    private class Probe : VpnService()

    fun state(): State {
        if (Build.VERSION.SDK_INT < 29) return State.UNKNOWN
        return try {
            val probe = Probe()
            when {
                !probe.isAlwaysOn ->
                    if (DataStore.serviceState.connected && DataStore.serviceMode == Key.MODE_VPN) State.OFF else State.UNKNOWN
                probe.isLockdownEnabled -> State.LOCKDOWN
                else -> State.ON
            }
        } catch (_: Throwable) {
            State.UNKNOWN
        }
    }

    /** Whether Android blocks connections without VPN; the stored setting tells so without a tunnel too. */
    fun blocksOthers(context: Context): Boolean = try {
        Settings.Secure.getInt(context.contentResolver, "always_on_vpn_lockdown", 0) == 1
    } catch (_: Exception) {
        state() == State.LOCKDOWN
    }

    fun openSettings(context: Context): Boolean = try {
        context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
