package io.nekohasekai.sagernet.bg

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.IpPrefix
import android.net.ProxyInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.bg.root.RootClient
import io.nekohasekai.sagernet.bg.root.RootServiceSupport
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.ui.VpnRequestActivity
import io.nekohasekai.sagernet.utils.PackageCache
import io.nekohasekai.sagernet.utils.PlatformNotifications
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.RoutePrefix
import io.throneproj.mobile.RoutePrefixIterator
import io.throneproj.mobile.StringIterator
import io.throneproj.mobile.TunOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetAddress
import android.net.VpnService as BaseVpnService

class VpnService : BaseVpnService(),
    BaseService.Interface {

    companion object {

        const val PRIVATE_VLAN4_CLIENT = "172.19.0.1"
        const val PRIVATE_VLAN4_ROUTER = "172.19.0.2"
        const val FAKEDNS_VLAN4_CLIENT = "198.18.0.0"
        const val PRIVATE_VLAN6_CLIENT = "fdfe:dcba:9876::1"
        const val PRIVATE_VLAN6_ROUTER = "fdfe:dcba:9876::2"

    }

    var conn: ParcelFileDescriptor? = null

    /** The kill switch's tunnel while it stands in for the core's (KillSwitch). */
    @Volatile
    private var blockConn: ParcelFileDescriptor? = null
    private val blockLock = Any()

    /** Another VPN took over or the user disconnected this one: the kill switch must not take the VPN back. */
    @Volatile
    private var revoked = false

    private var metered = false

    /** VPN + root: this start's tun runs sing-tun's auto-redirect through the root helper. */
    private var rootRedirect = false
    private val rootSupport = RootServiceSupport(this)

    override var upstreamInterfaceName: String? = null

    override suspend fun preInit() {
        // Before init(): the core's Xray starts in newInstance and dials (balancer probes) before launch(),
        // and a socket it opens while no service is registered is never protected (#209).
        DataStore.vpnService = this
        rootRedirect = DataStore.rootVpnRedirect
        if (rootRedirect) Logs.i("root: ${rootSupport.requireRoot()}")
        super.preInit()
    }

    override suspend fun lateInit() {
        super.lateInit()
        if (rootRedirect) rootSupport.lockPorts(listOf(Process.myUid() / PackageCache.PER_USER_RANGE))
    }

    override val trafficBlocked: Boolean get() = blockConn != null

    override fun keepsBlock(): Boolean = !revoked && KillSwitch.enabled

    // Under Android's own lockdown a pause would cut every app off.
    override val canPause: Boolean
        get() = super.canPause &&
            !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && runCatching { isLockdownEnabled }.getOrDefault(false))

    override fun killSwitchBeforeStart() {
        blockTraffic()
    }

    override fun killSwitchOff() {
        super.killSwitchOff()
        endBlock()
    }

    /** Puts the kill switch's tunnel up in place of any other; false when it is off or Android refuses it. */
    private fun blockTraffic(): Boolean {
        if (!keepsBlock()) return false
        synchronized(blockLock) {
            if (blockConn != null) return true
            val pfd = try {
                KillSwitch.establish(this)
            } catch (e: Exception) {
                Logs.w("kill switch: cannot block", e)
                null
            }
            if (pfd == null) return false
            blockConn = pfd
        }
        KillSwitch.holder = this
        Logs.i("kill switch: traffic blocked")
        return true
    }

    /** Takes the kill switch's tunnel down; a tunnel that replaced it stays. */
    private fun releaseBlock() {
        val pfd = synchronized(blockLock) { blockConn.also { blockConn = null } } ?: return
        if (KillSwitch.holder === this) KillSwitch.holder = null
        runCatching { pfd.close() }
        Logs.i("kill switch: block released")
    }

    /** Ends the kill switch's hold; when stopped behind it, the notification and the service go too. Main thread. */
    fun endBlock() {
        releaseBlock()
        if (data.state == BaseService.State.Stopped && !data.paused) standDown()
    }

    @Suppress("EXPERIMENTAL_API_USAGE")
    override suspend fun killProcesses(): Throwable? {
        // Up before the core's tunnel goes down, so nothing leaves in between.
        if (!blockTraffic()) releaseBlock()
        val currentConnection = conn
        var cleanupError: Throwable? = null
        Logs.i(
            "VpnLifecycleTrace stage=tun-close begin " +
                "hasConnection=${currentConnection != null}"
        )
        try {
            currentConnection?.close()
            Logs.i("VpnLifecycleTrace stage=tun-close success")
        } catch (error: Throwable) {
            Logs.w(
                "VpnLifecycleTrace stage=tun-close failed " +
                    "type=${error.javaClass.name} message=${error.message}"
            )
            cleanupError = error
        } finally {
            conn = null
        }
        super.killProcesses()?.let { error ->
            if (cleanupError == null) {
                cleanupError = error
            } else if (cleanupError !== error) {
                cleanupError?.addSuppressed(error)
            }
        }
        withContext(Dispatchers.IO) { rootSupport.unlockPorts() }
        Logs.i(
            "VpnLifecycleTrace stage=kill done hasCleanupError=${cleanupError != null}"
        )
        return cleanupError
    }

    override fun onBind(intent: Intent) = when (intent.action) {
        SERVICE_INTERFACE -> super<BaseVpnService>.onBind(intent)
        else -> super<BaseService.Interface>.onBind(intent)
    }

    override val data = BaseService.Data(this)
    override val tag = "SagerNetVpnService"
    override fun createNotification(profileName: String) =
        ServiceNotification(this, profileName, "service-vpn")

    private fun isAlwaysOnVpn(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && runCatching { isAlwaysOn }.getOrDefault(false)

    override fun onNoProfile() {
        if (isAlwaysOnVpn()) PlatformNotifications.alwaysOnNoProfile(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The system starts an always-on VPN whatever the service mode says; the rest of the app follows the mode.
        if (DataStore.serviceMode != Key.MODE_VPN && isAlwaysOnVpn()) {
            val fromRoot = DataStore.rootMode
            DataStore.serviceMode = Key.MODE_VPN
            // Rules a Root mode stop kept behind the kill switch would hold the apps this VPN is to carry.
            if (fromRoot && RootClient.notDenied) runOnDefaultDispatcher {
                try {
                    RootClient.cleanup()
                } catch (e: Exception) {
                    Logs.w("root cleanup: ${e.readableMessage}")
                }
            }
        }
        val vpnMode = DataStore.serviceMode == Key.MODE_VPN
        if (vpnMode && prepare(this) == null) {
            revoked = false
            return super<BaseService.Interface>.onStartCommand(intent, flags, startId)
        }
        // Started as a foreground service: stopping before startForeground crashes the process (see startProxy).
        if (data.notification == null) data.notification = createNotification("")
        if (vpnMode) {
            startActivity(Intent(this, VpnRequestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        stopRunner()
        return Service.START_NOT_STICKY
    }

    inner class NullConnectionException : NullPointerException(),
        BaseService.ExpectedException {
        override fun getLocalizedMessage() = getString(R.string.reboot_required)
    }

    // The generated tun inbound is the only source of truth for the interface layout.
    fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("android: missing VPN permission")
        val builder = Builder()
            .setConfigureIntent(SagerNet.configureIntent(this))
            .setSession(getString(R.string.app_name))
            .setMtu(options.getMTU())

        options.getInet4Address().forEach { builder.addAddress(it.address(), it.prefix()) }
        options.getInet6Address().forEach { builder.addAddress(it.address(), it.prefix()) }

        if (options.getAutoRoute()) {
            if (options.getDNSMode().value != Mobile.DNSModeDisabled) {
                options.getDNSServerAddress().toList().forEach { builder.addDnsServer(it) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // A family gets its default route only when the tun has an address of it: without any address or
                // route of a family (and no allowFamily call) Android blocks that family, so IPv6 fails fast
                // instead of vanishing into a tun that has no IPv6 address (the core does the same below API 33).
                val inet4RouteAddress = options.getInet4RouteAddress()
                if (inet4RouteAddress.hasNext()) {
                    inet4RouteAddress.forEach { builder.addRoute(it.address(), it.prefix()) }
                } else if (options.getInet4Address().hasNext()) {
                    builder.addRoute("0.0.0.0", 0)
                }
                val inet6RouteAddress = options.getInet6RouteAddress()
                if (inet6RouteAddress.hasNext()) {
                    inet6RouteAddress.forEach { builder.addRoute(it.address(), it.prefix()) }
                } else if (options.getInet6Address().hasNext()) {
                    builder.addRoute("::", 0)
                }
                // Builder.check rejects a loopback prefix ("Bad address"), and loopback never enters the tun anyway.
                options.getInet4RouteExcludeAddress().forEach {
                    val address = InetAddress.getByName(it.address())
                    if (!address.isLoopbackAddress) builder.excludeRoute(IpPrefix(address, it.prefix()))
                }
                options.getInet6RouteExcludeAddress().forEach {
                    val address = InetAddress.getByName(it.address())
                    if (!address.isLoopbackAddress) builder.excludeRoute(IpPrefix(address, it.prefix()))
                }
            } else {
                // Builder.excludeRoute only exists from API 33; below that the core pre-splits
                // "everything minus the excludes" into plain ranges that replace the default routes.
                options.getInet4RouteRange().forEach { builder.addRoute(it.address(), it.prefix()) }
                options.getInet6RouteRange().forEach { builder.addRoute(it.address(), it.prefix()) }
            }
        }

        // Without the mixed inbound the app's own proxied requests (subscriptions, downloads) count on the tun
        // carrying them, so the per-app lists never leave this app outside (HTTPRequestHelper RequestUsesMixedInbound).
        val keepSelf = DataStore.mixedInboundDisabled
        val includePackage = options.getIncludePackage()
        if (includePackage.hasNext()) {
            val added = includePackage.toList().count {
                try {
                    builder.addAllowedApplication(it)
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                }
            }
            // None of the chosen apps is installed: an empty allow list would capture every app instead of none.
            if (added == 0 || keepSelf) builder.addAllowedApplication(packageName)
        }
        val excludePackage = options.getExcludePackage()
        if (excludePackage.hasNext()) {
            excludePackage.toList().forEach {
                if (keepSelf && it == packageName) return@forEach
                try {
                    builder.addDisallowedApplication(it)
                } catch (_: PackageManager.NameNotFoundException) {
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && options.isHTTPProxyEnabled()) {
            builder.setHttpProxy(
                ProxyInfo.buildDirectProxy(
                    options.getHTTPProxyServer(),
                    options.getHTTPProxyServerPort(),
                    options.getHTTPProxyBypassDomain().toList().filter { it.isNotBlank() },
                )
            )
        }

        // Apps may then bind sockets to the underlying network themselves; FCM does this for its push channel.
        if (DataStore.allowBypass) builder.allowBypass()
        updateUnderlyingNetwork(builder)
        metered = DataStore.meteredNetwork
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(metered)
        val connection = builder.establish() ?: throw NullConnectionException()
        conn = connection
        // The core's tunnel has replaced the kill switch's: nothing went out in between.
        releaseBlock()
        return connection.fd
    }

    fun updateUnderlyingNetwork(builder: Builder? = null) {
        val networks = SagerNet.underlyingNetwork?.let { arrayOf(it) }
        if (builder != null) {
            if (networks != null) builder.setUnderlyingNetworks(networks)
        } else {
            // null once the network is lost: the VPN follows the system default instead of declaring a gone network.
            setUnderlyingNetworks(networks)
        }
    }

    override fun onRevoke() {
        revoked = true
        if (data.paused) {
            endPause()
        } else if (data.state == BaseService.State.Stopped) {
            endBlock()
        } else {
            releaseBlock()
            stopRunner()
        }
    }

    override fun onDestroy() {
        releaseBlock()
        DataStore.vpnService = null
        super.onDestroy()
        data.binder.close()
    }
}

private inline fun RoutePrefixIterator.forEach(block: (RoutePrefix) -> Unit) {
    while (hasNext()) block(next())
}

private fun StringIterator.toList(): List<String> {
    val values = ArrayList<String>()
    while (hasNext()) values.add(next())
    return values
}
