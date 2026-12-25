package io.nekohasekai.sagernet.bg

import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.config.Cidrs
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import java.net.InetAddress
import android.net.VpnService as BaseVpnService

/**
 * The kill switch (desktop kill_switch, sys/KillSwitch). From a VPN start until it is turned off, whenever the core's
 * tunnel is down (a start, a failed start, a stop) VpnService holds one that nothing reads, so what the VPN would carry
 * is dropped instead of leaving outside it. Throne stays outside it, as the desktop guard admits the core; its own
 * requests need a running profile instead (ktx/Nets.kt). From one core to the next (a reload, a switch) the old core's
 * tunnel holds instead while the same [scope] applies: Android swaps two tunnels in place only for the same apps, else
 * traffic goes around both for a moment. It lasts as long as the :bg process: Android's always-on lockdown covers the rest.
 */
object KillSwitch {

    val enabled: Boolean get() = DataStore.killSwitch

    /** The service holding the tunnel while it does; a ProxyService start ends that hold. */
    @Volatile
    var holder: VpnService? = null

    /** The guard's lanPrefixes4 (core/internal/guard/guard.go), left out with the private range bypass on. */
    private val LAN4 = listOf(
        "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "224.0.0.0/4", "255.255.255.255/32",
    )

    /**
     * Every setting that decides what a tunnel carries, the listed apps with their uids, which a new installation
     * changes; null while the switch is off.
     */
    fun scope(): List<Any?>? {
        if (!enabled) return null
        return listOf(
            DataStore.meteredNetwork, DataStore.allowBypass, DataStore.disablePrivateRangeBypass, DataStore.vpnPrivateRanges,
            DataStore.bypass, listedApps().map { it to uidOf(it) },
        )
    }

    private fun uidOf(packageName: String): Int? = try {
        app.packageManager.getPackageUid(packageName, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun listedApps(): List<String> =
        if (DataStore.proxyApps) GeneratorSettings.splitLines(DataStore.individual) else emptyList()

    /**
     * Every route into the tunnel and DNS to an address inside it. With the private range bypass on, as the guard's
     * allow_lan, the LAN stays outside: IPv4 by routing all but [LAN4], IPv6 by routing global unicast only.
     */
    fun establish(service: VpnService): ParcelFileDescriptor? {
        val allowLan = !DataStore.disablePrivateRangeBypass
        val builder = service.Builder()
            .setConfigureIntent(SagerNet.configureIntent(service))
            .setSession(service.getString(R.string.kill_switch))
            .setMtu(1500)
            .addAddress(VpnService.PRIVATE_VLAN4_CLIENT, 30)
            .addAddress(VpnService.PRIVATE_VLAN6_CLIENT, 126)
            .addDnsServer(VpnService.PRIVATE_VLAN4_ROUTER)
        var routes = listOf("0.0.0.0/0")
        if (allowLan) {
            for (lan in LAN4) routes = Cidrs.subtract(routes, lan)
            routes = routes + "${VpnService.PRIVATE_VLAN4_CLIENT}/30"
        }
        for (route in routes) {
            val prefix = Cidrs.parse(route) ?: continue
            builder.addRoute(InetAddress.getByAddress(prefix.addr), prefix.bits)
        }
        if (allowLan) builder.addRoute("2000::", 3) else builder.addRoute("::", 0)
        selectApps(service, builder)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(DataStore.meteredNetwork)
        return builder.establish()
    }

    /** The apps the core's tunnel would leave out stay out of this one too, and Throne always does. */
    private fun selectApps(service: VpnService, builder: BaseVpnService.Builder) {
        val own = service.packageName
        val packages = listedApps().filter { it != own }
        if (!DataStore.bypass && builder.carryOnly(packages)) return
        builder.leaveOut(listOf(own) + if (DataStore.bypass) packages else emptyList())
    }
}

/** Only the installed ones of [packages]; false when there are none, as an empty list would carry every app. */
fun BaseVpnService.Builder.carryOnly(packages: List<String>): Boolean =
    named(packages).count { ifInstalled { addAllowedApplication(it) } } > 0

fun BaseVpnService.Builder.leaveOut(packages: List<String>) =
    named(packages).forEach { ifInstalled { addDisallowedApplication(it) } }

/** Another tunnel of the same apps would inherit whether this one is metered, so that shows in the list. */
private fun named(packages: List<String>) = if (DataStore.meteredNetwork) packages + packages else packages

private inline fun ifInstalled(add: () -> Unit): Boolean = try {
    add()
    true
} catch (_: PackageManager.NameNotFoundException) {
    false
}
