package io.nekohasekai.sagernet

import android.annotation.SuppressLint
import android.app.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.StrictMode
import android.os.UserManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import io.nekohasekai.sagernet.appwidget.Widgets
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.bg.NetworkActions
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.bg.VpnAuthRuntime
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorRuntime
import io.nekohasekai.sagernet.bg.root.RootExtras
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.group.RemoteRouteUpdater
import io.nekohasekai.sagernet.group.SubscriptionScheduler
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.broadcastReceiver
import io.nekohasekai.sagernet.ktx.isOss
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.scan.ScannerStartup
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.update.UpdateManager
import io.nekohasekai.sagernet.utils.*
import kotlinx.coroutines.DEBUG_PROPERTY_NAME
import kotlinx.coroutines.DEBUG_PROPERTY_VALUE_ON
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import moe.matsuri.nb4a.utils.JavaUtil
import moe.matsuri.nb4a.utils.cleanWebview
import androidx.work.Configuration as WorkConfiguration

class SagerNet : Application(),
    WorkConfiguration.Provider {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)

        application = this
    }

    val process: String = JavaUtil.getProcessName()
    private val isMainProcess = process == BuildConfig.APPLICATION_ID
    val isBgProcess = process.endsWith(":bg")

    override fun onCreate() {
        super.onCreate()

        Thread.setDefaultUncaughtExceptionHandler(CrashHandler)

        if (isMainProcess || isBgProcess) {
            SettingsMapper.installOutboundHooks()
            if (isBgProcess) {
                AppLocale.localizeApp()
                // The settings change the language in the main process.
                ContextCompat.registerReceiver(
                    this,
                    broadcastReceiver { _, _ ->
                        AppLocale.localizeApp()
                        Widgets.push(this)
                    },
                    IntentFilter(Action.REFRESH_NOTIFICATION), ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                // The tile, shortcuts, widgets and the boot receiver start the foreground service from here.
                updateNotificationChannels()
                // A new :bg process means no service runs: heal what a killed one left on, widgets and the update mark.
                Widgets.push(this)
                if (PackageReplacedReceiver.connectionOn) PackageReplacedReceiver.connectionOn = false
                // The core (and its JNI library) is loaded in the :bg process only.
                CoreRuntime.setup(this)
                AutoSelectorRuntime.install()
                runOnDefaultDispatcher { ProfileManager.tidyNodeStates() }
                // Warm the default-network cache so a box's interface monitor gets its interface synchronously.
                runOnDefaultDispatcher {
                    DefaultNetworkListener.start(this@SagerNet) {
                        underlyingNetwork = it
                    }
                }
            }

            // fix multi process issue in Android 9+
            JavaUtil.handleWebviewDir(this)

            runOnDefaultDispatcher {
                PackageCache.register()
                cleanWebview()
            }
        }

        if (isMainProcess) {
            // Before MainActivity binds the mode's service: a disabled VpnService outlives a restore or a data clear.
            RootExtras.syncVpnServiceComponent(this)
            Theme.apply(this)
            Theme.applyNightTheme()
            // Theme resolves "follow battery saver" itself, so the saver's changes are followed here.
            ContextCompat.registerReceiver(
                this,
                broadcastReceiver { _, _ ->
                    if (DataStore.nightTheme == Theme.NIGHT_AUTO_BATTERY) Theme.applyNightTheme()
                },
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            AppLocale.applyStored()
            UpdateManager.onAppStart(this)
            runOnDefaultDispatcher {
                DefaultNetworkListener.start(this) {
                    underlyingNetwork = it
                }

                updateNotificationChannels()
            }
            // The icon pack of the removed custom icon feature; a no-op once it is gone.
            runOnDefaultDispatcher { File(filesDir, "custom_icon").deleteRecursively() }
            RemoteRouteUpdater.schedule()
            SubscriptionScheduler.schedule()
            ScannerStartup.start()
            Widgets.watchSelection(this)
        }

        if (BuildConfig.DEBUG) {
            System.setProperty(DEBUG_PROPERTY_NAME, DEBUG_PROPERTY_VALUE_ON)
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()
                    .detectLeakedClosableObjects()
                    .detectLeakedRegistrationObjects()
                    .penaltyLog()
                    .build()
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLocale.localizeApp()
        updateNotificationChannels()
    }

    // Enqueueing (RemoteWorkManagerService) and SystemJobService live in the main process, so the reschedule after a
    // reboot, force-stop or update (ForceStopRunnable, default process only) must run there too; workers hop to :bg.
    override val workManagerConfiguration: WorkConfiguration
        get() = WorkConfiguration.Builder()
            .setDefaultProcessName(BuildConfig.APPLICATION_ID)
            .build()

    @SuppressLint("InlinedApi")
    companion object {

        lateinit var application: SagerNet

        val isTv by lazy {
            uiMode.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                application.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        }

        val configureIntent: (Context) -> PendingIntent by lazy {
            {
                PendingIntent.getActivity(
                    it,
                    0,
                    Intent(
                        application, MainActivity::class.java
                    ).setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                    PendingIntent.FLAG_IMMUTABLE
                )
            }
        }
        val activity by lazy { application.getSystemService<ActivityManager>()!! }
        val clipboard by lazy { application.getSystemService<ClipboardManager>()!! }
        val connectivity by lazy { application.getSystemService<ConnectivityManager>()!! }
        val notification by lazy { application.getSystemService<NotificationManager>()!! }
        val user by lazy { application.getSystemService<UserManager>()!! }
        val uiMode by lazy { application.getSystemService<UiModeManager>()!! }
        val power by lazy { application.getSystemService<PowerManager>()!! }

        fun getClipboardText(): String {
            return clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.text?.toString() ?: ""
        }

        /** The clip travels as UTF-16 in one binder transaction, whose buffer (about 1 MB) the process shares. */
        const val MAX_CLIP_CHARS = 400_000

        /** False when the text is over [MAX_CLIP_CHARS] or the clipboard refused it. */
        fun trySetPrimaryClip(clip: String): Boolean {
            if (clip.length > MAX_CLIP_CHARS) return false
            return try {
                clipboard.setPrimaryClip(ClipData.newPlainText(null, clip))
                true
            } catch (e: RuntimeException) {
                Logs.w(e)
                false
            }
        }

        fun updateNotificationChannels() {
            if (Build.VERSION.SDK_INT >= 26) @RequiresApi(26) {
                notification.createNotificationChannels(
                    listOf(
                        NotificationChannel(
                            "service-vpn",
                            application.getText(R.string.service_vpn),
                            if (Build.VERSION.SDK_INT >= 28) NotificationManager.IMPORTANCE_MIN
                            else NotificationManager.IMPORTANCE_LOW
                        ),   // #1355
                        NotificationChannel(
                            "service-proxy",
                            application.getText(R.string.service_proxy),
                            NotificationManager.IMPORTANCE_LOW
                        ), NotificationChannel(
                            "service-subscription",
                            application.getText(R.string.service_subscription),
                            NotificationManager.IMPORTANCE_DEFAULT
                        ), NotificationChannel(
                            "connection-test",
                            application.getText(R.string.connection_test),
                            NotificationManager.IMPORTANCE_DEFAULT
                        ), NotificationChannel(
                            PlatformNotifications.CHANNEL_WARNINGS,
                            application.getText(R.string.channel_warnings),
                            NotificationManager.IMPORTANCE_DEFAULT
                        ), NotificationChannel(
                            VpnAuthRuntime.CHANNEL,
                            application.getText(R.string.channel_vpn_sign_in),
                            NotificationManager.IMPORTANCE_HIGH
                        )
                    )
                )
            }
        }

        fun startService(origin: NetworkActions.Start = NetworkActions.Start.HAND) {
            RootExtras.syncVpnServiceComponent(application)
            val intent = Intent(application, SagerConnection.serviceClass).putExtra(Action.EXTRA_START, origin.name)
            ContextCompat.startForegroundService(application, intent)
        }

        fun reloadService() =
            application.sendBroadcast(Intent(Action.RELOAD).setPackage(application.packageName))

        fun refreshNotification() =
            application.sendBroadcast(Intent(Action.REFRESH_NOTIFICATION).setPackage(application.packageName))

        fun stopService() =
            application.sendBroadcast(Intent(Action.CLOSE).setPackage(application.packageName))

        /** Also ends a paused service, which counts as stopped. A stop stores the traffic totals last. */
        suspend fun stopServiceAndWait() {
            stopService()
            // At least this long: a process Android brought back may not have heard that the service runs.
            delay(500L)
            withTimeoutOrNull(5000L) {
                while (DataStore.serviceState.canStop || DataStore.serviceState == BaseService.State.Stopping) delay(100L)
            }
        }

        /** Tests, updates and scans end with the :bg process; whatever is bound to it gets a new one. */
        fun endBackgroundProcess() {
            for (process in activity.runningAppProcesses.orEmpty()) {
                if (process.processName.endsWith(":bg")) Process.killProcess(process.pid)
            }
        }

        fun killSwitchOff() =
            application.sendBroadcast(Intent(Action.KILL_SWITCH_OFF).setPackage(application.packageName))

        fun networkActionsChanged() =
            application.sendBroadcast(Intent(Action.NETWORK_ACTIONS_CHANGED).setPackage(application.packageName))

        var underlyingNetwork: Network? = null

        var appVersionNameForDisplay = {
            var n = BuildConfig.VERSION_NAME
            if (!isOss) {
                n += " ${BuildConfig.FLAVOR}"
            }
            if (BuildConfig.DEBUG) {
                n += " DEBUG"
            }
            n
        }()
    }

}
