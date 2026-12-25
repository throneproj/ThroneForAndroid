package io.nekohasekai.sagernet.bg

import android.content.pm.PackageManager
import android.os.Build
import io.nekohasekai.sagernet.ktx.app

object AppInstall {

    /** When the app was last installed or updated, which ends the process. */
    val time: Long by lazy {
        val pm = app.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            pm.getPackageInfo(app.packageName, 0)
        }
        info.lastUpdateTime
    }

    /** Changes with every install of the app, a reinstall of the same version included. */
    val version: String get() = time.toString()
}
