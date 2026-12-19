package io.nekohasekai.sagernet.bg.root

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import com.topjohnwu.superuser.Shell
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Root settings' extras outside the root service: battery exemptions and hiding the VpnService component. */
object RootExtras {

    /** What still holds the app back in the background. */
    class BatteryState(
        val optimized: Boolean,
        val restricted: Boolean,
        /** The standby bucket when it is below active (API 28+), else null. */
        val standbyBucket: Int?,
    ) {
        val exempt get() = !optimized && !restricted && standbyBucket == null
    }

    fun batteryState(context: Context): BatteryState {
        val optimized = context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == false
        if (Build.VERSION.SDK_INT < 28) return BatteryState(optimized, false, null)
        val restricted = context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        val bucket = context.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket
        return BatteryState(optimized, restricted, bucket?.takeIf { it > UsageStatsManager.STANDBY_BUCKET_ACTIVE })
    }

    /** Doze whitelist, background app ops and the active standby bucket, through this process's root shell. */
    suspend fun applyBatteryExemptions(context: Context): Boolean {
        if (!RootClient.requestRoot()) return false
        val pkg = context.packageName
        val commands = mutableListOf(
            "dumpsys deviceidle whitelist +$pkg",
            "cmd appops set $pkg RUN_IN_BACKGROUND allow",
        )
        if (Build.VERSION.SDK_INT >= 28) {
            commands += "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow"
            commands += "am set-standby-bucket $pkg active"
        }
        withContext(Dispatchers.IO) {
            for (command in commands) {
                val result = Shell.cmd(command).exec()
                if (!result.isSuccess) Logs.w("$command: exit ${result.code} ${result.out.joinToString(" ")}")
            }
        }
        return true
    }

    /**
     * The VpnService component is disabled in Root mode with rootHideVpnService, so apps asking the package manager
     * for VPN services miss it; every other mode needs it.
     */
    fun syncVpnServiceComponent(
        context: Context,
        mode: String = DataStore.serviceMode,
        hide: Boolean = DataStore.rootHideVpnService,
    ) {
        val component = ComponentName(context, VpnService::class.java)
        val packageManager = context.packageManager
        try {
            val state = packageManager.getComponentEnabledSetting(component)
            val disabled = state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT &&
                state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            val disable = mode == Key.MODE_ROOT && hide
            if (disable == disabled) return
            packageManager.setComponentEnabledSetting(
                component,
                if (disable) PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP,
            )
        } catch (e: RuntimeException) {
            Logs.w(e)
        }
    }
}
