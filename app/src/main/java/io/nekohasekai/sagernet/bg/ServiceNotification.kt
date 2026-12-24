package io.nekohasekai.sagernet.bg

import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
import android.os.Build
import android.text.format.Formatter
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileOrder
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.nekohasekai.sagernet.ui.SwitchActivity
import io.nekohasekai.sagernet.utils.Theme
import io.throneproj.mobile.Mobile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * User can customize visibility of notification since Android 8.
 * The default visibility:
 *
 * Android 8.x: always visible due to system limitations
 * VPN:         always invisible because of VPN notification/icon
 * Other:       always visible
 *
 * See also: https://github.com/aosp-mirror/platform_frameworks_base/commit/070d142993403cc2c42eca808ff3fafcee220ac4
 */
class ServiceNotification(
    private val service: BaseService.Interface, title: String,
    channel: String, visible: Boolean = false,
) : BroadcastReceiver() {
    companion object {
        const val notificationId = 1
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        // notificationActions entries; the template shows at most three buttons, in this order.
        const val MAX_ACTIONS = 3
        const val ACTION_STOP = "stop"
        const val ACTION_PREVIOUS = "previous"
        const val ACTION_NEXT = "next"
        const val ACTION_SWITCH = "switch"
        const val ACTION_RESET = "reset"
        val DEFAULT_ACTIONS = listOf(ACTION_STOP, ACTION_NEXT, ACTION_SWITCH)
        private val ACTION_ORDER = listOf(ACTION_STOP, ACTION_PREVIOUS, ACTION_NEXT, ACTION_SWITCH, ACTION_RESET)

        fun notificationActions(): List<String> {
            val stored = DataStore.configurationStore.getStringList(Key.NOTIFICATION_ACTIONS) ?: return DEFAULT_ACTIONS
            return ACTION_ORDER.filter { it in stored }.take(MAX_ACTIONS)
        }

        fun genTitle(ent: ProxyEntity): String {
            val gn = if (DataStore.showGroupInNotification)
                SagerDatabase.groupDao.getById(ent.groupId)?.displayName() else null
            return if (gn == null) ent.displayName() else "[$gn] ${ent.displayName()}"
        }
    }

    var listenPostSpeed = SagerNet.power.isInteractive

    /** Whether the screen is on; the traffic looper stops polling the core while it is off. */
    val screenOn = MutableStateFlow(SagerNet.power.isInteractive)

    /** The speed and totals last posted; an idle tunnel would otherwise re-post the same notification every second. */
    private var postedSpeed: String? = null
    private var postedTotal: String? = null

    suspend fun postNotificationSpeedUpdate(stats: SpeedDisplayData) {
        service as Context
        fun speed(bytes: Long) = service.getString(R.string.speed, Formatter.formatFileSize(service, bytes))
        val direct = showDirectSpeed
        val text = if (direct) {
            service.getString(
                R.string.speed_detail,
                speed(stats.txRateProxy), speed(stats.rxRateProxy), speed(stats.txRateDirect), speed(stats.rxRateDirect),
            )
        } else {
            service.getString(R.string.traffic, speed(stats.txRateProxy), speed(stats.rxRateProxy))
        }
        val total = service.getString(
            R.string.traffic,
            Formatter.formatFileSize(service, stats.txTotal),
            Formatter.formatFileSize(service, stats.rxTotal)
        )
        val changed = useBuilder {
            if (text == postedSpeed && total == postedTotal) return@useBuilder false
            postedSpeed = text
            postedTotal = total
            it.setStyle(if (direct) NotificationCompat.BigTextStyle().bigText(text) else null)
            it.setContentText(text)
            it.setSubText(total)
            true
        }
        if (changed) update()
    }

    suspend fun postNotificationTitle(newTitle: String) {
        useBuilder {
            title = newTitle
            it.setContentTitle(newTitle)
        }
        update()
    }

    /** A restart in place: the new profile's title and buttons, and no speed of the old one. */
    suspend fun refresh(newTitle: String) {
        hold = Hold.NONE
        updateActions()
        useBuilder {
            title = newTitle
            it.setContentTitle(newTitle)
            it.setContentText(null)
            it.setSubText(null)
            it.setStyle(null)
            postedSpeed = null
            postedTotal = null
        }
        update()
    }

    /** What a start waits for (an Xray geo asset download) under the title, [percent] -1 while unknown; null clears it. */
    suspend fun postStartProgress(text: String?, percent: Int) {
        useBuilder {
            it.setContentText(text)
            if (text == null) it.setProgress(0, 0, false) else it.setProgress(100, percent.coerceAtLeast(0), percent < 0)
            postedSpeed = null
        }
        update()
    }

    /** Stopped behind the kill switch: its title and the one button that turns it off. */
    suspend fun postBlocking() = postHold(Hold.KILL_SWITCH, (service as Context).getString(R.string.kill_switch_blocking))

    /** Paused by a network action: [newTitle] names the network, the buttons resume and stop. */
    suspend fun postPaused(newTitle: String) = postHold(Hold.PAUSE, newTitle)

    private suspend fun postHold(newHold: Hold, newTitle: String) {
        hold = newHold
        updateActions()
        useBuilder {
            title = newTitle
            it.setContentTitle(newTitle)
            it.setContentText(null)
            it.setSubText(null)
            it.setStyle(null)
            it.setProgress(0, 0, false)
            it.priority = NotificationCompat.PRIORITY_LOW
            postedSpeed = null
            postedTotal = null
        }
        update()
    }

    suspend fun postConnected() {
        updateActions()
        useBuilder { it.priority = NotificationCompat.PRIORITY_LOW }
        update()
    }

    /**
     * The notification settings changed: buttons and speed style are read again, and [newTitle] (the profile title
     * under the new group setting) replaces [oldTitle] only while that one is shown, not a switching or measuring one.
     */
    suspend fun reloadSettings(oldTitle: String?, newTitle: String?) {
        showDirectSpeed = DataStore.showDirectSpeed
        updateActions()
        useBuilder {
            if (newTitle != null && title == oldTitle) {
                title = newTitle
                it.setContentTitle(newTitle)
            }
            postedSpeed = null
        }
        update()
    }

    @Volatile
    private var showDirectSpeed = DataStore.showDirectSpeed

    /** What a stopped service still shows this notification for. */
    private enum class Hold { NONE, KILL_SWITCH, PAUSE }

    @Volatile
    private var hold = Hold.NONE

    private var title: String = title

    @Volatile
    private var closed = false

    private val builder = NotificationCompat.Builder(service as Context, channel)
        .setWhen(0)
        .setTicker(service.getString(R.string.forward_success))
        .setContentTitle(title)
        .setOnlyAlertOnce(true)
        .setContentIntent(SagerNet.configureIntent(service))
        .setSmallIcon(R.drawable.ic_throne_tile)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(if (visible) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_MIN)

    private val buildLock = Mutex()

    private suspend fun <T> useBuilder(f: (NotificationCompat.Builder) -> T): T = buildLock.withLock { f(builder) }

    init {
        service as Context

        Theme.apply(app)
        Theme.apply(service)
        builder.color = service.getColorAttr(R.attr.colorPrimary)

        service.registerReceiver(this, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
        // Auto-selectors probe less often while the screen is off.
        Mobile.setScreenOff(!screenOn.value)

        runOnMainDispatcher {
            updateActions()
            show()
        }
    }

    private suspend fun updateActions() {
        service as Context
        val actions = notificationActions()
        val profileId = service.data.proxy?.profile?.id ?: DataStore.selectedProxy
        val canCycle = (ACTION_NEXT in actions || ACTION_PREVIOUS in actions) && ProfileOrder.canCycle(profileId)
        useBuilder {
            it.clearActions()
            if (hold == Hold.KILL_SWITCH) {
                it.addAction(
                    broadcastAction(
                        R.drawable.ic_notification_stop, service.getText(R.string.kill_switch_disable),
                        Action.KILL_SWITCH_OFF, 6,
                    )
                )
                return@useBuilder
            }
            if (hold == Hold.PAUSE) {
                it.addAction(
                    broadcastAction(
                        R.drawable.ic_notification_resume, service.getText(R.string.network_actions_resume),
                        Action.RESUME, 7,
                    )
                )
                it.addAction(
                    broadcastAction(R.drawable.ic_notification_stop, service.getText(R.string.stop), Action.CLOSE, 8)
                )
                return@useBuilder
            }
            for (action in actions) when (action) {
                ACTION_STOP -> it.addAction(
                    broadcastAction(R.drawable.ic_notification_stop, service.getText(R.string.stop), Action.CLOSE, 1)
                )

                ACTION_PREVIOUS -> if (canCycle) it.addAction(
                    broadcastAction(
                        R.drawable.ic_notification_previous, service.getText(R.string.notification_previous),
                        Action.SWITCH_PREVIOUS, 2,
                    )
                )

                ACTION_NEXT -> if (canCycle) it.addAction(
                    broadcastAction(
                        R.drawable.ic_notification_next, service.getText(R.string.notification_next),
                        Action.SWITCH_NEXT, 3,
                    )
                )

                ACTION_SWITCH -> it.addAction(
                    NotificationCompat.Action.Builder(
                        R.drawable.ic_notification_switch, service.getText(R.string.notification_switch),
                        PendingIntent.getActivity(
                            service, 4,
                            Intent(service, SwitchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            flags,
                        )
                    ).setShowsUserInterface(true).build()
                )

                ACTION_RESET -> it.addAction(
                    broadcastAction(
                        R.drawable.ic_notification_reset, service.getText(R.string.reset_connections),
                        Action.RESET_UPSTREAM_CONNECTIONS, 5,
                    )
                )
            }
        }
    }

    private fun broadcastAction(icon: Int, title: CharSequence, action: String, requestCode: Int) =
        NotificationCompat.Action.Builder(
            icon, title, PendingIntent.getBroadcast(
                service as Context, requestCode, Intent(action).setPackage(service.packageName), flags
            )
        ).setShowsUserInterface(false).build()

    override fun onReceive(context: Context, intent: Intent) {
        val on = intent.action == Intent.ACTION_SCREEN_ON
        screenOn.value = on
        listenPostSpeed = on
        Mobile.setScreenOff(!on)
    }


    private suspend fun show() =
        useBuilder {
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    (service as Service).startForeground(
                        notificationId,
                        it.build(),
                        FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                    )
                } else {
                    (service as Service).startForeground(notificationId, it.build())
                }
            } catch (e: Exception) {
                Toast.makeText(
                    SagerNet.application,
                    "startForeground: $e",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    // A late update after destroy() would post the notification again with no service behind it.
    private suspend fun update() = useBuilder {
        if (!closed) NotificationManagerCompat.from(service as Service).notify(notificationId, it.build())
    }

    fun destroy() {
        closed = true
        listenPostSpeed = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            (service as Service).stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } else {
            (service as Service).stopForeground(true)
        }
        service.unregisterReceiver(this)
        Mobile.setScreenOff(false)
    }
}
