package io.nekohasekai.sagernet.bg

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteException
import android.os.*
import android.widget.Toast
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.BootReceiver
import io.nekohasekai.sagernet.PackageReplacedReceiver
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback
import io.nekohasekai.sagernet.aidl.LiveStatsBatch
import io.nekohasekai.sagernet.appwidget.Widgets
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorRuntime
import io.nekohasekai.sagernet.bg.proto.DeferredRuleSets
import io.nekohasekai.sagernet.bg.proto.LocalDnsFailedException
import io.nekohasekai.sagernet.bg.proto.ProxyInstance
import io.nekohasekai.sagernet.bg.proto.RuleSetDownloadFailedException
import io.nekohasekai.sagernet.bg.proto.urlTestCurrent
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileOrder
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.outbound.config.exitsThroughVpn
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import io.nekohasekai.sagernet.utils.PlatformNotifications
import io.nekohasekai.sagernet.utils.WifiStateAccess
import io.throneproj.mobile.Instance
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.utils.Util
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class BaseService {

    companion object {
        private const val NETWORK_RETRIES = 3
        private const val NETWORK_RETRY_STEP_MS = 5000L

        /**
         * The main core's build, start and close: blocking JNI and database work kept off the main looper, one at a
         * time, so a close never overlaps a start.
         */
        private val coreDispatcher = Executors.newSingleThreadExecutor { Thread(it, "CoreLifecycle") }.asCoroutineDispatcher()
    }

    enum class State(
        val canStop: Boolean = false,
        val started: Boolean = false,
        val connected: Boolean = false,
    ) {
        /**
         * Idle state is only used by UI and will never be returned by BaseService.
         */
        Idle, Connecting(true, true, false), Connected(true, true, true), Stopping, Stopped,
    }

    /** Why a start failed; MainActivity offers something else with the message for each. */
    enum class Failure { OTHER, DNS, GEO, RULE_SETS }

    class Data internal constructor(private val service: Interface) {
        var state = State.Stopped
        var proxy: ProxyInstance? = null
        var notification: ServiceNotification? = null
        var wifiMonitor: WifiStateAccess.Monitor? = null

        // Pause and wake are JNI calls into the core: run them in order and off the main thread.
        private val idleLock = Mutex()

        @Volatile
        private var pausedBox: Instance? = null

        /** [box] is paused for device idle. */
        fun idlePaused(box: Instance): Boolean = pausedBox === box

        val receiver = broadcastReceiver { ctx, intent ->
            // Stopped behind the kill switch, only the switch going off matters.
            if (state == State.Stopped && !paused && intent.action != Action.KILL_SWITCH_OFF) return@broadcastReceiver
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> {
                    PackageReplacedReceiver.connectionOn = false
                    runOnDefaultDispatcher { proxy?.looper?.flush() }
                }
                Action.RELOAD -> if (!paused) service.reload()
                Action.CLOSE -> if (paused) service.endPause() else service.stopRunner()
                Action.RESUME -> if (paused) service.startProxy(NetworkActions.Start.HAND)
                Action.NETWORK_ACTIONS_CHANGED -> networkWatch.recheck()
                Action.SWITCH_NEXT -> service.switchRelative(1)
                Action.SWITCH_PREVIOUS -> service.switchRelative(-1)
                Action.SWITCH_PROFILE -> service.switchProfile(intent.getLongExtra(Action.EXTRA_PROFILE_ID, 0L))
                Action.REFRESH_WIFI_STATE -> {
                    networkWatch.recheck()
                    afterStart { refreshWifiState(ctx) }
                }
                Action.REFRESH_NOTIFICATION -> refreshNotification()
                Action.AUTO_SELECTOR_AUTOMATIC -> AutoSelectorRuntime.releasePin(intent.getLongExtra(Action.EXTRA_PROFILE_ID, 0L))
                Action.KILL_SWITCH_OFF -> {
                    service.killSwitchOff()
                    networkWatch.recheck()
                }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> afterStart { applyIdleMode() }

                Action.RESET_UPSTREAM_CONNECTIONS -> afterStart {
                    runOnDefaultDispatcher {
                        proxy?.boxOrNull?.resetNetwork()
                        runOnMainDispatcher {
                            Util.collapseStatusBar(ctx)
                            Toast.makeText(ctx, R.string.reset_upstream_connections_done, Toast.LENGTH_SHORT)
                                .show()
                        }
                    }
                }
            }
        }

        private fun refreshNotification() {
            val shown = notification ?: return
            val running = proxy
            runOnMainDispatcher {
                var oldTitle: String? = null
                val newTitle = running?.let { p ->
                    oldTitle = p.displayProfileName
                    withContext(Dispatchers.IO) { ServiceNotification.genTitle(p.profile) }
                        .also { p.displayProfileName = it }
                }
                if (notification === shown) shown.reloadSettings(oldTitle, newTitle)
            }
        }

        /** Runs [block] once a start in progress is over: the box is never touched while it starts on another thread. */
        private fun afterStart(block: () -> Unit) {
            val job = connectingJob?.takeIf { it.isActive } ?: return block()
            runOnMainDispatcher {
                job.join()
                block()
            }
        }

        var closeReceiverRegistered = false

        val binder = Binder(this)
        var connectingJob: Job? = null

        /** A plain stop asked for while a restart was stopping the old core: the restart ends stopped instead. */
        var stopRequested = false

        /** A start asked for while stopping, the later of it and [stopRequested] winning: the stop ends in a start. */
        var startRequested = false
        var startOrigin = NetworkActions.Start.HAND

        /** A network action asked for this start, so nobody may be there to see it fail. */
        var startedByNetwork = false

        /** Failed starts of that kind in a row: the network may have come before it works. */
        var networkRetries = 0

        fun startsFor(network: Boolean) {
            startedByNetwork = network
            networkRetries = 0
        }

        /** The network that paused the service, as shown; [state] is Stopped then. */
        @Volatile
        var pausedOn = ""
        val paused: Boolean get() = pausedOn.isNotEmpty()

        val networkWatch = NetworkWatch(service)

        /** Another service has started since: what they share is no longer this one's to write. */
        val superseded: Boolean get() = DataStore.baseService.let { it != null && it !== service }

        fun changeState(s: State, msg: String? = null) {
            if (state == s && msg == null) return
            state = s
            if (!superseded) DataStore.serviceState = s
            binder.stateChanged(s, msg)
            Widgets.push(service as Context)
        }

        /** Reads the idle mode when the job runs, so the last of several quick events always wins. */
        private fun applyIdleMode() = runOnDefaultDispatcher {
            idleLock.withLock {
                val box = proxy?.boxOrNull ?: return@withLock
                if (SagerNet.power.isDeviceIdleMode) {
                    if (pausedBox !== box) {
                        box.pause()
                        pausedBox = box
                    }
                } else if (pausedBox === box) {
                    pausedBox = null
                    box.wake()
                    if (DataStore.wakeResetConnections) {
                        box.resetNetwork()
                    }
                }
            }
        }

        private fun refreshWifiState(ctx: Context) = runOnDefaultDispatcher {
            val box = proxy?.boxOrNull ?: return@runOnDefaultDispatcher
            if (!box.needWIFIState()) return@runOnDefaultDispatcher
            box.updateWIFIState()
            if (WifiStateAccess.status(ctx) == WifiStateAccess.Status.OK) {
                PlatformNotifications.cancelWifiRulesInactive(ctx)
            }
        }
    }

    class Binder(private var data: Data? = null) : ISagerNetService.Stub(), CoroutineScope,
        AutoCloseable {
        /** Client binder -> connection id: a remote client's callback arrives as a new proxy object on every call. */
        private val callbackIds = ConcurrentHashMap<IBinder, Int>()

        private val callbacks = object : RemoteCallbackList<ISagerNetServiceCallback>() {
            override fun onCallbackDied(callback: ISagerNetServiceCallback?, cookie: Any?) {
                callback?.let { callbackIds.remove(it.asBinder()) }
            }
        }

        override val coroutineContext = Dispatchers.Main.immediate + Job()

        override fun getState(): Int = (data?.state ?: State.Idle).ordinal
        override fun getProfileName(): String = data?.proxy?.displayProfileName ?: "Idle"
        override fun getPausedOn(): String = data?.pausedOn.orEmpty()

        override fun registerCallback(cb: ISagerNetServiceCallback, id: Int) {
            val binder = cb.asBinder()
            synchronized(callbackIds) {
                if (callbackIds.put(binder, id) == null && !callbacks.register(cb)) callbackIds.remove(binder)
            }
        }

        private val broadcastMutex = Mutex()

        suspend fun broadcast(work: (ISagerNetServiceCallback) -> Unit) {
            broadcastMutex.withLock {
                val count = callbacks.beginBroadcast()
                try {
                    repeat(count) {
                        try {
                            work(callbacks.getBroadcastItem(it))
                        } catch (_: RemoteException) {
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    callbacks.finishBroadcast()
                }
            }
        }

        /** [work] for the callbacks registered with [id] only. */
        suspend fun broadcast(id: Int, work: (ISagerNetServiceCallback) -> Unit) =
            broadcast { if (callbackIds[it.asBinder()] == id) work(it) }

        fun hasCallback(id: Int): Boolean = callbackIds.containsValue(id)

        override fun unregisterCallback(cb: ISagerNetServiceCallback) {
            synchronized(callbackIds) {
                callbackIds.remove(cb.asBinder())
                callbacks.unregister(cb)
            }
        }

        override fun resetTraffic(profileIds: LongArray) {
            launch(Dispatchers.Default) {
                data?.proxy?.looper?.resetTraffic(profileIds)
            }
        }

        override fun urlTest(): Int {
            val proxy = data?.proxy?.takeIf { it.isInitialized() } ?: error("core not started")
            try {
                return runBlocking {
                    urlTestCurrent(
                        proxy.box, proxy.core, DataStore.testUrl, DataStore.urlTestTimeoutMs,
                        StoredProfiles().exitsThroughVpn(proxy.profile.id), DataStore.urlTestCheckStall,
                    )
                }
            } catch (e: Exception) {
                error(Protocols.genFriendlyMsg(e.readableMessage))
            }
        }

        /**
         * Instance.updateRuleSets (core/internal/rulesets UpdateAll): every remote rule-set of the running instance,
         * at most 5 at a time within 60 s. Arrives on a binder thread, so blocking that long is fine.
         */
        override fun updateRuleSets(): String = try {
            val box = data?.takeIf { it.state.connected }?.proxy?.boxOrNull
            if (box == null) {
                ruleSetUpdateJson(0, "not running")
            } else {
                val update = box.updateRuleSets()
                ruleSetUpdateJson(update.updated, update.error ?: "")
            }
        } catch (e: Throwable) {
            ruleSetUpdateJson(0, e.readableMessage)
        }

        private fun ruleSetUpdateJson(updated: Int, error: String): String =
            jsonObjectOf("updated" to updated, "error" to error).toCompact()

        override fun autoSelectors() = AutoSelectorRuntime.report()

        override fun autoSelectorStatus(groupTag: String) = AutoSelectorRuntime.status(groupTag)

        override fun autoSelectorRecheck(groupTag: String) = AutoSelectorRuntime.recheck(groupTag)

        override fun autoSelectorSelect(groupTag: String, memberProfileId: Long) = AutoSelectorRuntime.select(groupTag, memberProfileId)

        override fun liveStats(session: Long, afterSerial: Long): LiveStatsBatch = LiveStatsRecorder.batch(session, afterSerial)

        override fun vpnAuthState(): VpnAuthState = VpnAuthRuntime.state()

        override fun submitVpnChallenge(tag: String?, id: String?, answerJson: String?): String =
            VpnAuthRuntime.submit(tag.orEmpty(), id.orEmpty(), answerJson.orEmpty())

        override fun cancelVpnChallenge(tag: String?, id: String?): String = VpnAuthRuntime.cancel(tag.orEmpty(), id.orEmpty())

        /** A screen of the app is in the foreground: MainActivity between onStart and onStop, or the VPN sign-in prompt. */
        fun uiForeground(): Boolean = callbackIds.values.any {
            it == SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND || it == SagerConnection.CONNECTION_ID_VPN_AUTH
        }

        fun vpnAuthChanged(state: VpnAuthState) = launch { broadcast { it.cbVpnAuthUpdate(state) } }

        fun selectionChanged(id: Long) = launch { broadcast { it.cbSelectorUpdate(id) } }

        fun stateChanged(s: State, msg: String?) = launch {
            val profileName = profileName
            broadcast { it.stateChanged(s.ordinal, profileName, msg) }
        }

        override fun close() {
            callbacks.kill()
            callbackIds.clear()
            cancel()
            data = null
        }
    }

    interface Interface {
        val data: Data
        fun createNotification(profileName: String): ServiceNotification

        fun onBind(intent: Intent): IBinder? =
            if (intent.action == Action.SERVICE) data.binder else null

        /** The kill switch's tunnel is up (VpnService). */
        val trafficBlocked: Boolean get() = false

        /** A stop now would leave the kill switch's tunnel up. */
        fun keepsBlock(): Boolean = false

        /**
         * The kill switch's own tunnel, which leaves Throne out, replaces the last core's if that still holds the traffic.
         * Before a long wait too: the next core's tunnel is a new network then, so other apps connect again.
         */
        fun settleBlock() {}

        /** A network may pause this service: nothing holds the traffic while it is stopped. */
        val canPause: Boolean get() = !KillSwitch.enabled

        /** VpnService puts the kill switch's tunnel up for the start; any other service ends a hold of it. */
        fun killSwitchBeforeStart() {
            KillSwitch.holder?.endBlock()
        }

        /** The kill switch was turned off, in the settings or from the notification. */
        fun killSwitchOff() {
            DataStore.killSwitch = false
        }

        fun reload() {
            if (DataStore.selectedProxy == 0L) {
                stopRunner(false, (this as Context).getString(R.string.profile_empty))
                return
            }
            // While stopping, a restart in flight starts whatever is selected once the old core is gone.
            if (!data.state.canStop) return
            data.startsFor(network = false)
            // Not the list's pick of another profile but a change to what runs, which a switch on its way may not end.
            val picked = DataStore.selectedProxy
            data.proxy?.takeIf { it.profile.id == picked || AutoSelectorRuntime.prepares(picked) }?.outdated = true
            AutoSelectorRuntime.restart(this) { stopRunner(true) }
        }

        /** Runs [id] instead of the current profile, staying in the foreground; the running profile is left alone. */
        fun switchProfile(id: Long) {
            if (id <= 0L) return
            DataStore.selectedProxy = id
            data.binder.selectionChanged(id)
            val s = data.state
            if (s.canStop && data.proxy?.profile?.id == id) return
            data.startsFor(network = false)
            // While stopping, a restart in flight starts whatever is selected once the old core is gone.
            if (s.canStop) AutoSelectorRuntime.restart(this) { stopRunner(true) } else Widgets.push(this as Context)
        }

        /** The neighbour [step] away in the group of the selected profile, wrapping around. */
        fun switchRelative(step: Int) {
            val current = DataStore.selectedProxy.takeIf { it > 0L } ?: data.proxy?.profile?.id ?: return
            val target = ProfileOrder.neighbour(current, step) ?: return
            switchProfile(target.id)
        }

        suspend fun startProcesses() {
            data.proxy!!.launch()
        }

        fun startRunner() {
            this as Context
            val intent = Intent(this, javaClass).putExtra(Action.EXTRA_START, NetworkActions.Start.RESTART.name)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        }

        suspend fun killProcesses() {
            stopStep("Wi-Fi monitor") { data.wifiMonitor?.stop() }
            data.wifiMonitor = null
            stopStep("core") { data.proxy?.let { withContext(coreDispatcher) { it.close() } } }
            stopStep("network listener") { DefaultNetworkListener.stop(this) }
        }

        /**
         * A restart keeps the service, its notification and the receiver: the new core starts in place, so a switch
         * from the notification or a widget never needs another foreground-service start from the background. [pausing]
         * is a restart that is to end in a pause.
         */
        fun stopRunner(restart: Boolean = false, msg: String? = null, pausing: Boolean = false) {
            if (!data.superseded) {
                DataStore.baseService = null
                DataStore.vpnService = null
            }

            Logs.i("stop: restart=$restart, ${data.state}, profile ${data.proxy?.profile?.id}")
            if (data.state == State.Stopping) {
                // the old core now closes off the main thread, so a Stop can arrive in the middle of a restart
                if (!restart) {
                    data.stopRequested = true
                    data.startRequested = false
                }
                return
            }
            this as Service

            data.stopRequested = false
            data.startRequested = false
            leavePause()
            data.changeState(State.Stopping)

            runOnMainDispatcher {
                stopStep("start") { data.connectingJob?.cancelAndJoin() } // ensure stop connecting first
                data.connectingJob = null

                // A start that already came in keeps the notification too, so it needs no second startForeground; so
                // does a stop behind the kill switch, whose service stays.
                val switching = restart || data.startRequested
                if (!switching && !keepsBlock()) {
                    dropNotification()
                } else if (switching && !pausing) stopStep("notification title") {
                    data.notification?.postNotificationTitle(getString(R.string.notification_switching))
                }

                stopStep("processes") { killProcesses() }

                // A successor that its network paused at once is not the base service any more.
                val superseded = data.superseded || NetworkActions.holder.let { it != null && it !== this@Interface }
                val finishRestart = restart && !data.stopRequested && !superseded
                val startInstead = data.startRequested
                data.stopRequested = false
                data.startRequested = false
                // A start asked for meanwhile runs in place: on the kept notification or on the one it put up itself.
                val startInPlace = startInstead || (finishRestart && data.notification != null)

                // Behind the kill switch the notification and the receiver stay until the switch goes off.
                if (!startInPlace && !trafficBlocked) {
                    dropNotification()
                    dropReceiver()
                }
                if (!startInPlace && !superseded) PlatformNotifications.cancelWifiRulesInactive(this@Interface)
                if (!startInPlace && !finishRestart) {
                    data.networkWatch.stop()
                    if (!superseded) PackageReplacedReceiver.connectionOn = false
                }
                data.proxy = null
                data.changeState(State.Stopped, msg)
                if (!finishRestart && !superseded) {
                    DeferredRuleSets.serviceStopped()
                    AutoSelectorRuntime.serviceStopped()
                }

                try {
                    when {
                        startInPlace -> startProxy(if (startInstead) data.startOrigin else NetworkActions.Start.RESTART)
                        finishRestart -> startRunner()
                        trafficBlocked -> holdBlocked()
                        else -> stopSelf() // stop the service if nothing has bound to it
                    }
                } catch (error: Throwable) {
                    Logs.w(error)
                    if (startInPlace) failRunner("${getString(R.string.service_failed)} ${error.readableMessage}")
                }
            }
        }

        private fun dropNotification() {
            stopStep("notification") { data.notification?.destroy() }
            data.notification = null
        }

        private fun dropReceiver() {
            if (data.closeReceiverRegistered) stopStep("receiver") { (this as Context).unregisterReceiver(data.receiver) }
            data.closeReceiverRegistered = false
        }

        /** Stopped behind the kill switch: the service stays in the foreground, its notification says so. */
        private suspend fun holdBlocked() {
            settleBlock()
            val notification = data.notification ?: createNotification("").also { data.notification = it }
            notification.postBlocking()
        }

        /** The network or the list changed: pauses, resumes, switches, or leaves things as they are. Main thread. */
        fun followNetwork() {
            val data = data
            val paused = data.paused
            // A start after a stop decides by itself.
            if (!paused && !data.state.canStop) return
            // Not NETWORK while running: a pick by hand whose restart is still on its way holds here too.
            val origin = if (paused) NetworkActions.Start.NETWORK else NetworkActions.Start.RESTART
            val decision = NetworkActions.decide(this, origin)
            // Without a network things stay as they are, unless the list is empty now or nothing may be paused any more.
            if (decision != null && (decision.network.isNotEmpty() || !NetworkActions.inUse || paused && !canPause)) {
                if (paused) return startProxy(NetworkActions.Start.NETWORK)
                if (decision.pause) return stopRunner(true, pausing = true)
                if (NetworkActions.commit(decision)) {
                    data.binder.selectionChanged(decision.selected)
                    if (data.proxy?.profile?.id != decision.selected) AutoSelectorRuntime.restart(this) {
                        data.startsFor(network = true)
                        stopRunner(true)
                    }
                }
            }
            data.networkWatch.sync()
        }

        /** Stopped on [network] but still in the foreground: Android lets no VPN start from the background. */
        private fun pauseOn(network: String) {
            this as Context
            val data = data
            DataStore.baseService = null
            BootReceiver.enabled = DataStore.rememberEnable
            listenForActions()
            clearServiceError()
            PlatformNotifications.cancelWifiRulesInactive(this)
            DeferredRuleSets.serviceStopped()
            AutoSelectorRuntime.serviceStopped()
            NetworkActions.holder = this
            val name = NetworkActions.nameOf(this, network)
            val title = getString(R.string.network_actions_paused, name)
            val notification = data.notification ?: createNotification(title).also { data.notification = it }
            runOnMainDispatcher { notification.postPaused(title) }
            data.networkWatch.sync()
            if (data.pausedOn == name) return
            data.pausedOn = name
            data.binder.stateChanged(State.Stopped, null)
            Widgets.push(this)
        }

        private fun leavePause() {
            data.pausedOn = ""
            if (NetworkActions.holder === this) NetworkActions.holder = null
        }

        /** The user stops a paused service, or another one starts. Main thread. */
        fun endPause() {
            if (!data.paused) return
            leavePause()
            PackageReplacedReceiver.connectionOn = false
            standDown()
            data.binder.stateChanged(State.Stopped, null)
        }

        /** What a stopped service still kept goes, and so does the service. Main thread. */
        fun standDown() {
            this as Service
            data.networkWatch.stop()
            dropNotification()
            dropReceiver()
            stopSelf()
        }

        /** A start that failed: MainActivity keeps showing [message] until the next start, also on a later visit. */
        fun failRunner(message: String, failure: Failure = Failure.OTHER) {
            // The stop on its way ends this start and knows what comes after it.
            if (data.state == State.Stopping) return Logs.w(message)
            if (data.startedByNetwork && data.networkRetries < NETWORK_RETRIES) {
                data.networkRetries++
                return stopRunner(true)
            }
            tryStore {
                DataStore.serviceError = message
                DataStore.serviceErrorKind = failure.name
            }
            if (data.startedByNetwork) PlatformNotifications.networkStartFailed(this as Context)
            stopRunner(false, message)
        }

        suspend fun preInit() {
            // Tracks the underlying network for VpnService.setUnderlyingNetworks only; the
            // "reset on network change" switch is applied by NativeInterface's monitor callback.
            DefaultNetworkListener.start(this) { network ->
                if (network != null && SagerNet.connectivity.getLinkProperties(network) == null) return@start
                SagerNet.underlyingNetwork = network
                DataStore.vpnService?.updateUnderlyingNetwork()
            }
        }

        suspend fun lateInit() {
            data.notification?.postConnected()
        }

        /** Wi-Fi rules (route, DNS or rule-set ones) need location access and a fresh Wi-Fi state on roaming. */
        fun watchWifiRules(proxy: ProxyInstance) {
            this as Context
            val box = proxy.boxOrNull ?: return
            if (!box.needWIFIState()) {
                PlatformNotifications.cancelWifiRulesInactive(this)
                return
            }
            data.wifiMonitor = WifiStateAccess.Monitor(this) { box.updateWIFIState() }.also { it.start() }
            if (WifiStateAccess.status(this) == WifiStateAccess.Status.OK) {
                PlatformNotifications.cancelWifiRulesInactive(this)
            } else {
                PlatformNotifications.wifiRulesInactive(this)
            }
        }

        /** Always-on VPN starts the service by itself; without a profile it can only explain why nothing connects. */
        fun onNoProfile() {}

        fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            // Android starts an always-on VPN whatever runs here; two cores would fight over the ports.
            DataStore.baseService?.takeIf { it !== this }?.stopRunner()
            DataStore.baseService = this

            when (data.state) {
                State.Stopped -> startProxy(NetworkActions.originOf(intent))
                // startForeground now, as this start requires; the stop then ends in a start instead of stopSelf.
                State.Stopping -> {
                    if (data.notification == null) {
                        val title = (this as Context).getString(R.string.notification_switching)
                        data.notification = createNotification(title)
                    }
                    data.stopRequested = false
                    data.startRequested = true
                    data.startOrigin = NetworkActions.originOf(intent)
                }

                else -> {}
            }
            return Service.START_NOT_STICKY
        }

        /**
         * Starts the selected profile, or what Actions by network makes of that; the notification and the receiver of a
         * restart or a pause are reused.
         */
        fun startProxy(origin: NetworkActions.Start) {
            DataStore.baseService = this
            val data = data
            this as Context
            if (origin != NetworkActions.Start.RESTART) data.startsFor(network = origin == NetworkActions.Start.NETWORK)
            PlatformNotifications.cancelNetworkStartFailed(this)
            // Before this start's notification: a paused service of another mode shares its id and removes it.
            NetworkActions.holder?.takeIf { it !== this }?.endPause()
            PackageReplacedReceiver.connectionOn = true
            val decision = NetworkActions.decide(this, origin)
            if (decision != null && NetworkActions.commit(decision)) data.binder.selectionChanged(decision.selected)
            if (decision?.pause == true) return pauseOn(decision.network)
            leavePause()
            data.networkWatch.sync()

            val profile = SagerDatabase.proxyDao.getById(DataStore.selectedProxy)
            if (profile == null) { // gracefully shutdown: https://stackoverflow.com/q/47337857/2245107
                if (data.notification == null) data.notification = createNotification("")
                onNoProfile()
                if (data.startedByNetwork) PlatformNotifications.networkStartFailed(this)
                stopRunner(false, getString(R.string.profile_empty))
                return
            }
            PlatformNotifications.cancelAlwaysOnNoProfile(this)

            val proxy = ProxyInstance(profile, this)
            proxy.deferRuleSets = DeferredRuleSets.consume()
            data.proxy = proxy
            BootReceiver.enabled = DataStore.rememberEnable
            listenForActions()
            clearServiceError()
            // Before this start's notification: a VpnService held by the kill switch shares its id and removes it.
            killSwitchBeforeStart()
            // Connecting counts as running, and no longer as what ran before; the config's build stores them again.
            tryStore {
                DataStore.currentProfile = profile.id
                DataStore.runningProfiles = emptyList()
            }
            data.changeState(State.Connecting)
            // startForeground before anything can stop the service (see the link above).
            val title = ServiceNotification.genTitle(profile)
            val notification = data.notification
            if (notification == null) {
                data.notification = createNotification(title)
            } else {
                runOnMainDispatcher { notification.refresh(title) }
            }
            data.connectingJob = CoroutineScope(Dispatchers.Main).launch {
                try {
                    delay(data.networkRetries * NETWORK_RETRY_STEP_MS)
                    preInit()
                    withContext(coreDispatcher) { proxy.init() }
                    withContext(coreDispatcher) { startProcesses() }
                    data.changeState(State.Connected)
                    data.startsFor(network = false)
                    runCatching { watchWifiRules(proxy) }.onFailure { Logs.w(it) }

                    lateInit()
                } catch (_: CancellationException) { // if the job was cancelled, it is canceller's responsibility to call stopRunner
                } catch (exc: LocalDnsFailedException) {
                    failRunner(
                        if (exc.servers.isEmpty()) getString(R.string.local_dns_failed_system)
                        else getString(R.string.local_dns_failed, exc.servers),
                        Failure.DNS,
                    )
                } catch (exc: RuleSetDownloadFailedException) {
                    failRunner(
                        getString(R.string.rule_set_deferred_failed, DeferredRuleSets.describe(exc.readableMessage)),
                        Failure.RULE_SETS,
                    )
                } catch (exc: XrayGeoAssets.DownloadException) {
                    failRunner(
                        if (exc.fetchable) getString(R.string.xray_geo_start_download_failed, exc.readableMessage)
                        else exc.readableMessage,
                        Failure.GEO,
                    )
                } catch (exc: Throwable) {
                    // gomobile surfaces Go errors as go.Universe$proxyerror: message only, no stack worth logging
                    if (exc.javaClass.name.endsWith("proxyerror")) {
                        Logs.w(exc.readableMessage)
                    } else {
                        Logs.w(exc)
                    }
                    val geoFailure = XrayGeoAssets.describeFailure(exc.readableMessage, profile.displayName())
                    if (geoFailure != null) {
                        failRunner(geoFailure, Failure.GEO)
                    } else {
                        failRunner("${getString(R.string.service_failed)} ${exc.readableMessage}")
                    }
                } finally {
                    data.connectingJob = null
                }
            }
        }

        private fun listenForActions() {
            if (data.closeReceiverRegistered) return
            this as Context
            val filter = IntentFilter().apply {
                addAction(Action.RELOAD)
                addAction(Intent.ACTION_SHUTDOWN)
                addAction(Action.CLOSE)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                addAction(Action.RESET_UPSTREAM_CONNECTIONS)
                addAction(Action.SWITCH_NEXT)
                addAction(Action.SWITCH_PREVIOUS)
                addAction(Action.SWITCH_PROFILE)
                addAction(Action.REFRESH_WIFI_STATE)
                addAction(Action.REFRESH_NOTIFICATION)
                addAction(Action.AUTO_SELECTOR_AUTOMATIC)
                addAction(Action.KILL_SWITCH_OFF)
                addAction(Action.RESUME)
                addAction(Action.NETWORK_ACTIONS_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(
                    data.receiver,
                    filter,
                    "$packageName.SERVICE",
                    null,
                    Context.RECEIVER_EXPORTED
                )
            } else {
                registerReceiver(
                    data.receiver,
                    filter,
                    "$packageName.SERVICE",
                    null
                )
            }
            data.closeReceiverRegistered = true
        }

        private fun clearServiceError() {
            if (DataStore.serviceError.isNotEmpty()) tryStore { DataStore.serviceError = "" }
        }
    }

}

/** A write the service goes on without: the app's other process may write for longer than SQLite waits. */
internal inline fun tryStore(write: () -> Unit) {
    try {
        write()
    } catch (e: SQLiteException) {
        Logs.w(e)
    }
}

/** One step of a stop: a failure is logged and never keeps the next step from running. */
internal inline fun stopStep(name: String, block: () -> Unit) {
    try {
        block()
    } catch (e: Throwable) {
        Logs.w("stop: $name failed", e)
    }
}
