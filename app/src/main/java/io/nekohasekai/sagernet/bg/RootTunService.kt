package io.nekohasekai.sagernet.bg

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.core.content.ContextCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.root.RootClient
import io.nekohasekai.sagernet.bg.root.RootServiceSupport
import io.nekohasekai.sagernet.bg.root.RootTunOptions
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.broadcastReceiver
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ktx.runOnIoDispatcher
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import io.nekohasekai.sagernet.utils.PackageCache
import io.throneproj.mobile.TunOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Root mode: the core's tun comes from the root helper ([RootClient]), which routes the apps into it with its own uid
 * rules, instead of from a VpnService. Without an interface (TPROXY) the helper routes them to the core's `root_tproxy`
 * listener instead. Behind the kill switch a stop keeps those rules, and the service stays in the foreground to say so
 * until they are removed.
 */
class RootTunService : Service(), BaseService.Interface {

    companion object {
        private const val ACTION_TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
        private const val EXTRA_ACTIVE_TETHER = "tetherArray"

        @Volatile
        private var instance: RootTunService? = null

        /** A cleanup that the next start waits for, so it never removes the rules of that start. */
        @Volatile
        private var pendingCleanup: Job? = null

        /** RootClient.cleanup removed the root rules; main thread. */
        fun rulesCleared() {
            val service = instance ?: return
            service.cleanups++
            service.endHold()
        }
    }

    override val data = BaseService.Data(this)
    override val tag = "SagerNetRootTunService"
    override fun createNotification(profileName: String) =
        ServiceNotification(this, profileName, "service-proxy", true)

    override var upstreamInterfaceName: String? = null

    private val tunLock = Any()
    private var tunFd: ParcelFileDescriptor? = null
    private var tunOptions: RootTunOptions? = null
    private var appliedJson: String? = null
    private var users = emptyList<Int>()
    private val rootSupport = RootServiceSupport(this)

    /** A session of this start is open in the root helper. */
    @Volatile
    private var sessionOpen = false

    /** This start's session is TPROXY mode's. */
    @Volatile
    private var tproxySession = false

    /**
     * No fib-rule port matching on this kernel: root DNATs DNS, in TPROXY mode to the DNS inbound, which the port lock
     * then exempts only through the conntrack match.
     */
    private var dnsNat = false
    private var conntrack = false

    /** Rules that a stop behind the kill switch kept may be in place. */
    @Volatile
    private var rulesKept = false

    /** Successful cleanups, main thread: rules kept by a stop that one of them followed are gone. */
    private var cleanups = 0

    private val networkKey = Any()
    private var linkCallback: ConnectivityManager.NetworkCallback? = null
    private var tetherReceiver: BroadcastReceiver? = null

    @Volatile
    private var tetherInterfaces = emptyList<String>()
    private val updatePending = AtomicBoolean()
    private val updateLock = Mutex()

    override val trafficBlocked: Boolean get() = rulesKept

    override fun keepsBlock(): Boolean = DataStore.killSwitch && DataStore.rootMode

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onBind(intent: Intent) = super.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        super<BaseService.Interface>.onStartCommand(intent, flags, startId)

    override fun onUnbind(intent: Intent): Boolean {
        // The UI moved to another service mode while a stop held the kill switch's rules: they must not stay.
        if (rulesKept && data.state == BaseService.State.Stopped && !DataStore.rootMode) clearKeptRules()
        // Without a rebind Android calls onUnbind once per service lifetime, and the mode change may be a later unbind.
        return true
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
        data.binder.close()
    }

    override fun killSwitchOff() {
        super.killSwitchOff()
        when {
            data.state == BaseService.State.Stopped -> clearKeptRules()
            // The helper stops keeping the rules should :bg die.
            data.state.canStop -> scheduleUpdate()
        }
    }

    override suspend fun preInit() {
        pendingCleanup?.join()
        if (otherVpnActive()) rootSupport.abort(getString(R.string.root_vpn_active))
        val probe = rootSupport.requireRoot()
        Logs.i("root: $probe")
        if (DataStore.rootTproxy && !probe.optBoolean("tproxy")) {
            rootSupport.abort(getString(R.string.root_tproxy_unavailable))
        }
        dnsNat = !probe.optBoolean("rule_dport", true)
        conntrack = probe.optBoolean("conntrack")
        users = rootUsers()
        RootClient.onServiceDied = {
            if (data.state.canStop) failRunner(getString(R.string.root_service_died))
        }
        super.preInit()
        DefaultNetworkListener.start(networkKey) { scheduleUpdate() }
        watchLinks()
        watchTethering()
    }

    // TPROXY mode opens its session before the core starts: captured traffic waits for the listener instead of leaking.
    override suspend fun startProcesses() {
        openTproxy()
        super.startProcesses()
    }

    private fun openTproxy() {
        val proxy = data.proxy ?: return
        val root = RootTunOptions.tproxy(proxy.config, users) ?: return
        val json = root.json(currentNetwork(), tetherInterfaces)
        val fd = RootClient.openTunBlocking(json)
        sessionOpen = true
        tproxySession = true
        if (fd >= 0) runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
        sessionOpened(root, json)
    }

    /** NativeInterface.openTun in Root mode, on a core thread. */
    fun openTun(options: TunOptions): Int {
        val root = RootTunOptions.from(options, users)
        val json = root.json(currentNetwork(), tetherInterfaces)
        val fd = RootClient.openTunBlocking(json)
        sessionOpen = true
        if (fd < 0) throw IOException("root: no tun descriptor")
        synchronized(tunLock) {
            runCatching { tunFd?.close() }
            // The core works on a dup; this one keeps the device until the stop.
            tunFd = ParcelFileDescriptor.adoptFd(fd)
        }
        sessionOpened(root, json)
        return fd
    }

    private fun sessionOpened(options: RootTunOptions, json: String) {
        synchronized(tunLock) {
            tunOptions = options
            appliedJson = json
        }
        rulesKept = false
        // The network or the tethering may have changed while the session opened.
        scheduleUpdate()
    }

    override suspend fun lateInit() {
        super.lateInit()
        rootSupport.lockPorts(users, lockDns = !(tproxySession && dnsNat && !conntrack))
    }

    override suspend fun killProcesses(): Throwable? {
        var cleanupError = super.killProcesses()
        stopWatching()
        synchronized(tunLock) {
            tunOptions = null
            appliedJson = null
        }
        // An update on its way must reach neither the stopped tun nor the next start's.
        updateLock.withLock {}
        // A service mode change or kill switch off keeps nothing, also one during the stop.
        val keep = keepsBlock()
        val cleanupsBefore = cleanups
        try {
            withContext(Dispatchers.IO) {
                rootSupport.unlockPorts()
                RootClient.stopTun(keep)
                // The UI's cleanup for it may have come while the tun was open, and was refused then.
                if (keep && !keepsBlock()) RootClient.cleanup()
            }
            if (!keep) rulesKept = false
        } catch (e: Throwable) {
            val first = cleanupError
            if (first == null) cleanupError = e else first.addSuppressed(e)
        }
        if (keep && sessionOpen && cleanups == cleanupsBefore) rulesKept = true
        sessionOpen = false
        tproxySession = false
        synchronized(tunLock) {
            runCatching { tunFd?.close() }
            tunFd = null
        }
        return cleanupError
    }

    private suspend fun stopWatching() {
        RootClient.onServiceDied = null
        DefaultNetworkListener.stop(networkKey)
        linkCallback?.let { runCatching { SagerNet.connectivity.unregisterNetworkCallback(it) } }
        linkCallback = null
        tetherReceiver?.let { runCatching { unregisterReceiver(it) } }
        tetherReceiver = null
        tetherInterfaces = emptyList()
    }

    /** No rules are kept any more: a stop behind the kill switch ends its hold. Main thread. */
    private fun endHold() {
        rulesKept = false
        if (data.state != BaseService.State.Stopped) return
        data.notification?.destroy()
        data.notification = null
        if (data.closeReceiverRegistered) {
            runCatching { unregisterReceiver(data.receiver) }
            data.closeReceiverRegistered = false
        }
        stopSelf()
    }

    /** Removes the kept rules; the hold ends through [rulesCleared], and stays while they could not be removed. */
    private fun clearKeptRules() {
        if (pendingCleanup?.isActive == true) return
        pendingCleanup = runOnDefaultDispatcher {
            try {
                RootClient.cleanup()
            } catch (e: Exception) {
                Logs.w("root cleanup: ${e.readableMessage}")
            }
        }
    }

    private suspend fun otherVpnActive(): Boolean {
        // Below API 29 a VPN that the kill switch held a moment ago looks like another app's: it gets time to go.
        val attempts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) 1 else 15
        repeat(attempts) { attempt ->
            if (attempt > 0) delay(100)
            if (!vpnNetworkPresent()) return false
        }
        return true
    }

    private fun vpnNetworkPresent(): Boolean {
        val connectivity = SagerNet.connectivity
        @Suppress("DEPRECATION")
        return connectivity.allNetworks.any { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@any false
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && capabilities.ownerUid == Process.myUid())
        }
    }

    private suspend fun rootUsers(): List<Int> {
        val own = Process.myUid() / PackageCache.PER_USER_RANGE
        val others = if (DataStore.rootOtherUsers) {
            try {
                RootClient.listUsers()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w("root users: ${e.readableMessage}")
                emptyList()
            }
        } else {
            emptyList()
        }
        return (others + own).distinct().sorted()
    }

    private fun currentNetwork(): Network? = SagerNet.underlyingNetwork ?: SagerNet.connectivity.activeNetwork

    // Source addresses follow the default network's addresses, which change without a capability change.
    private fun watchLinks() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (network == SagerNet.underlyingNetwork) scheduleUpdate()
            }
        }
        try {
            SagerNet.connectivity.registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback,
            )
            linkCallback = callback
        } catch (e: Exception) {
            Logs.w(e)
        }
    }

    // The root helper reads TetheringManager on API 30+; this sticky broadcast is what the app can read on every API.
    private fun watchTethering() {
        if (!DataStore.rootTether) return
        val receiver = broadcastReceiver { _, intent ->
            val active = activeTethers(intent)
            if (active != tetherInterfaces) {
                tetherInterfaces = active
                scheduleUpdate()
            }
        }
        val sticky = ContextCompat.registerReceiver(
            this, receiver, IntentFilter(ACTION_TETHER_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
        )
        tetherReceiver = receiver
        if (sticky != null) tetherInterfaces = activeTethers(sticky)
    }

    private fun activeTethers(intent: Intent): List<String> =
        intent.getStringArrayListExtra(EXTRA_ACTIVE_TETHER).orEmpty().filter { it.isNotEmpty() }.distinct().sorted()

    private fun scheduleUpdate() {
        if (!updatePending.compareAndSet(false, true)) return
        runOnIoDispatcher {
            updateLock.withLock {
                updatePending.set(false)
                pushUpdate()
            }
        }
    }

    private fun pushUpdate() {
        val options = synchronized(tunLock) { tunOptions } ?: return
        val json = options.json(currentNetwork(), tetherInterfaces)
        if (synchronized(tunLock) { tunOptions !== options || json == appliedJson }) return
        try {
            RootClient.updateTun(json)
            synchronized(tunLock) { if (tunOptions === options) appliedJson = json }
        } catch (e: Exception) {
            Logs.w("root tun update: ${e.readableMessage}")
        }
    }
}
