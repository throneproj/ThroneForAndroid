package io.nekohasekai.sagernet.utils

import android.net.NetworkCapabilities
import androidx.annotation.StringRes
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import java.net.Inet4Address
import java.net.NetworkInterface

/** The IPv4 addresses other devices reach this phone at: on the networks it joined and on the ones it shares. */
object LanAddresses {

    class Entry(val ip: String, @StringRes val network: Int)

    // Carrier networks an app is not shown (IMS) still have an interface.
    private val MOBILE = Regex("(rmnet|ccmni|pdp|wwan|v4-|clat).*")
    private val USB = Regex("(rndis|usb|ncm).*")
    private val BLUETOOTH = Regex("(bt-pan|bnep).*")

    /** The addresses a listener bound to [listen] answers on, joined networks first. */
    fun list(listen: String): List<Entry> {
        val joined = joinedNetworks()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull().orEmpty()
        return interfaces.filter(::isLocal).sortedBy { it.name !in joined }.flatMap { nif ->
            val network = if (nif.name in joined) joined[nif.name] else sharedNetwork(nif.name)
            if (network == null) return@flatMap emptyList()
            nif.inetAddresses.toList().filter { it is Inet4Address && !it.isLinkLocalAddress }
                .mapNotNull { it.hostAddress }
                .filter { listen == "::" || listen == "0.0.0.0" || listen == it }
                .map { Entry(it, network) }
        }
    }

    /** Interface name to label of every network the system reports; null for mobile data and VPNs. */
    private fun joinedNetworks(): Map<String, Int?> {
        val joined = HashMap<String, Int?>()
        @Suppress("DEPRECATION")
        for (network in SagerNet.connectivity.allNetworks) {
            val name = SagerNet.connectivity.getLinkProperties(network)?.interfaceName ?: continue
            val capabilities = SagerNet.connectivity.getNetworkCapabilities(network) ?: continue
            joined[name] = when {
                // A VPN also carries the transports of the network under it.
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> null
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> R.string.route_rule_network_type_wifi
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> R.string.route_rule_network_type_ethernet
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> R.string.lan_network_bluetooth
                else -> null
            }
        }
        return joined
    }

    /** Tethering is no network of the system's list, only an interface. */
    private fun sharedNetwork(name: String): Int? = when {
        MOBILE.matches(name) -> null
        USB.matches(name) -> R.string.lan_network_usb
        BLUETOOTH.matches(name) -> R.string.lan_network_bluetooth
        else -> R.string.lan_network_hotspot
    }

    private fun isLocal(nif: NetworkInterface): Boolean = try {
        nif.isUp && !nif.isLoopback && !nif.isPointToPoint && nif.supportsMulticast()
    } catch (_: Exception) {
        false
    }
}
