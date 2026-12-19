package io.nekohasekai.sagernet.bg.root

import android.net.Network
import android.os.Process
import android.system.OsConstants
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import io.nekohasekai.sagernet.outbound.config.GeneratedConfig
import io.nekohasekai.sagernet.outbound.config.Tags
import io.nekohasekai.sagernet.utils.PackageCache
import io.throneproj.mobile.RoutePrefixIterator
import io.throneproj.mobile.StringIterator
import io.throneproj.mobile.TunOptions
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

/**
 * The root helper's tun options (Mobile.newRootTun) for one start: the core's tun as the platform got it, or TPROXY
 * mode's listener without a tun, Root mode's settings, the apps as uid ranges in [users], and the default network for
 * DNS marks and source addresses.
 */
class RootTunOptions private constructor(
    private val mtu: Int,
    private val inet4Address: List<String>,
    private val inet6Address: List<String>,
    private val ipv6: Boolean,
    private val bypass4: List<String>,
    private val bypass6: List<String>,
    private val includePackages: List<String>,
    private val excludePackages: List<String>,
    private val users: List<Int>,
    private val tproxyPort: Int = 0,
    private val dnsPort: Int = 0,
) {

    fun json(network: Network?, tetherInterfaces: List<String>): String {
        val tether = DataStore.rootTether
        val hotspotOnly = tether && DataStore.rootHotspotOnly
        val capture = when {
            hotspotOnly -> emptyList()
            includePackages.isNotEmpty() -> ranges(uidsOf(includePackages, users))
            else -> users.map { base(it) + FIRST_APP_UID..base(it) + LAST_APP_UID }
        }
        val exclude = when {
            hotspotOnly || includePackages.isNotEmpty() -> emptyList()
            else -> ranges(uidsOf(excludePackages, users))
        }
        val json = JSONObject()
        if (tproxyPort > 0) {
            json.put("tproxy_port", tproxyPort).put("dns_port", dnsPort)
        } else {
            val hidden = DataStore.rootHideInterface
            json.put("name", interfaceName())
                .put("mtu", mtu)
                .put("inet4_address", JSONArray(if (hidden) emptyList() else inet4Address))
                .put("inet6_address", JSONArray(if (hidden) emptyList() else inet6Address))
        }
        json.put("ipv6", ipv6)
            .put("capture_uids", rangesJson(capture))
            .put("exclude_uids", rangesJson(exclude))
            .put("self_uids", rangesJson(selfRanges(users)))
            .put("dns_all_apps", !hotspotOnly && DataStore.rootDnsAllApps)
            .put("tether", tether)
            .put("tether_interfaces", JSONArray(if (tether) tetherInterfaces else emptyList()))
            .put("bypass_inet4", JSONArray(bypass4))
            .put("bypass_inet6", JSONArray(bypass6))
        putDefaultNetwork(json, network)
        return json.put("kill_switch", DataStore.killSwitch).toString()
    }

    companion object {
        private const val DEFAULT_NAME = "ifb9"
        private const val FIRST_APP_UID = 10000

        // Apps and, from Android 13, their SDK sandboxes (app uid + 10000).
        private const val LAST_APP_UID = 29999
        private val NAME = Regex("[A-Za-z0-9_.-]{1,15}")

        fun interfaceName(): String =
            DataStore.rootInterfaceName.trim().takeIf { NAME.matches(it) && it != "." && it != ".." } ?: DEFAULT_NAME

        fun from(options: TunOptions, users: List<Int>): RootTunOptions {
            val inet6Address = options.getInet6Address().prefixes()
            return RootTunOptions(
                mtu = options.getMTU(),
                inet4Address = options.getInet4Address().prefixes(),
                inet6Address = inet6Address,
                ipv6 = inet6Address.isNotEmpty(),
                bypass4 = options.getInet4RouteExcludeAddress().prefixes(),
                bypass6 = options.getInet6RouteExcludeAddress().prefixes(),
                includePackages = options.getIncludePackage().strings(),
                excludePackages = options.getExcludePackage().strings(),
                users = users,
            )
        }

        /** TPROXY mode for [config]: its `root_tproxy` listener and the build's capture; null for any other config. */
        fun tproxy(config: GeneratedConfig, users: List<Int>): RootTunOptions? {
            val capture = config.rootTproxy ?: return null
            var port = 0
            var dnsPort = 0
            JSONObject(config.coreConfig).optJSONArray("inbounds").forEachObject { inbound ->
                when {
                    inbound.optString("type") == ConfigGenerator.ROOT_TPROXY_TYPE ->
                        if (port == 0) port = inbound.optInt("listen_port")
                    inbound.optString("tag") == Tags.DNS_IN -> dnsPort = inbound.optInt("listen_port")
                }
            }
            if (port !in 1..65535) return null
            val (bypass6, bypass4) = capture.bypass.partition { it.contains(':') }
            return RootTunOptions(
                mtu = 0,
                inet4Address = emptyList(),
                inet6Address = emptyList(),
                ipv6 = capture.ipv6,
                bypass4 = bypass4,
                bypass6 = bypass6,
                includePackages = capture.includePackages,
                excludePackages = capture.excludePackages,
                users = users,
                tproxyPort = port,
                dnsPort = dnsPort,
            )
        }

        /**
         * The port lock (Mobile.rootSetPortLock) for [config]'s local listeners: only Throne reaches them. Without
         * [lockDns] the DNS inbound stays open, for root's DNAT that sends other uids' queries there.
         */
        fun portLock(config: GeneratedConfig, users: List<Int>, lockDns: Boolean = true): String {
            val ports = sortedSetOf<Int>()
            try {
                val core = JSONObject(config.coreConfig)
                core.optJSONArray("inbounds").forEachObject { inbound ->
                    val tag = inbound.optString("tag")
                    val locked = tag == Tags.MIXED_IN || tag.startsWith("${Tags.BRIDGE_PREFIX}-") ||
                        (lockDns && tag == Tags.DNS_IN) || inbound.optString("type") == ConfigGenerator.ROOT_TPROXY_TYPE
                    if (locked) ports.addPort(inbound.optInt("listen_port"))
                }
                core.optJSONArray("services").forEachObject { service ->
                    if (service.optString("type") == "api") ports.addPort(service.optInt("listen_port"))
                }
                core.optJSONObject("experimental")?.optJSONObject("clash_api")?.optString("external_controller")
                    ?.substringAfterLast(':')?.toIntOrNull()?.let { ports.addPort(it) }
            } catch (e: Exception) {
                Logs.w("root port lock: ${e.readableMessage}")
            }
            for (xray in listOfNotNull(config.xrayConfig) + config.xrayFullConfigs) {
                try {
                    JSONObject(xray).optJSONArray("inbounds").forEachObject { inbound ->
                        if (inbound.isXrayBridge()) ports.addPort(inbound.optInt("port"))
                    }
                } catch (e: Exception) {
                    Logs.w("root port lock: ${e.readableMessage}")
                }
            }
            return JSONObject()
                .put("tcp_ports", JSONArray(ports))
                .put("udp_ports", JSONArray(ports))
                .put("allow_uids", rangesJson(selfRanges(users)))
                .toString()
        }

        private fun base(user: Int) = user * PackageCache.PER_USER_RANGE

        private fun selfRanges(users: List<Int>): List<IntRange> {
            val appId = Process.myUid() % PackageCache.PER_USER_RANGE
            return ranges(users.map { base(it) + appId })
        }

        /** The packages' uids in every user: an app id is the same in each, and the listing has other users' too. */
        private fun uidsOf(packages: List<String>, users: List<Int>): List<Int> {
            val snapshot = PackageCache.snapshot()
            val appIds = packages.mapNotNullTo(sortedSetOf()) { name ->
                (snapshot.packageMap[name] ?: snapshot.installedPackages[name]?.applicationInfo?.uid)
                    ?.rem(PackageCache.PER_USER_RANGE)
            }
            return users.flatMap { user -> appIds.map { base(user) + it } }
        }

        private fun ranges(uids: Collection<Int>): List<IntRange> {
            val ranges = ArrayList<IntRange>()
            for (uid in uids.toSortedSet()) {
                val last = ranges.lastOrNull()
                if (last != null && last.last + 1 == uid) {
                    ranges[ranges.size - 1] = last.first..uid
                } else {
                    ranges.add(uid..uid)
                }
            }
            return ranges
        }

        private fun rangesJson(ranges: List<IntRange>) = JSONArray().apply {
            for (range in ranges) put(JSONObject().put("start", range.first).put("end", range.last))
        }

        private fun putDefaultNetwork(json: JSONObject, network: Network?) {
            val link = network?.let { SagerNet.connectivity.getLinkProperties(it) }
            var inet4 = ""
            var inet6 = ""
            link?.linkAddresses?.forEach { linkAddress ->
                val unusable = OsConstants.IFA_F_DEPRECATED or OsConstants.IFA_F_TENTATIVE
                if (linkAddress.flags and unusable != 0) return@forEach
                when (val address = linkAddress.address) {
                    is Inet4Address -> if (inet4.isEmpty()) inet4 = address.hostAddress.orEmpty()
                    is Inet6Address -> if (inet6.isEmpty() && (address.address[0].toInt() and 0xe0) == 0x20) {
                        inet6 = address.hostAddress.orEmpty().substringBefore('%')
                    }
                }
            }
            // 464XLAT: an IPv6-only network's IPv4 address is on its clat interface, a stacked link apps cannot read.
            if (inet4.isEmpty()) link?.interfaceName?.let { inet4 = clatAddress(it) }
            val netId = if (network != null && link != null) (network.networkHandle ushr 32).toInt() else 0
            json.put("default_net_id", netId).put("src_inet4", inet4).put("src_inet6", inet6)
        }

        private fun clatAddress(name: String): String = try {
            NetworkInterface.getByName("v4-$name")?.inetAddresses?.toList()
                ?.firstOrNull { it is Inet4Address }?.hostAddress.orEmpty()
        } catch (_: Exception) {
            ""
        }

        private fun RoutePrefixIterator.prefixes(): List<String> {
            val values = ArrayList<String>()
            while (hasNext()) next().let { values.add("${it.address()}/${it.prefix()}") }
            return values
        }

        private fun StringIterator.strings(): List<String> {
            val values = ArrayList<String>()
            while (hasNext()) values.add(next())
            return values
        }

        private fun MutableSet<Int>.addPort(port: Int) {
            if (port in 1..65535) add(port)
        }

        private inline fun JSONArray?.forEachObject(action: (JSONObject) -> Unit) {
            if (this == null) return
            for (i in 0 until length()) optJSONObject(i)?.let(action)
        }

        /** Throne's Xray bridge inbounds (xraySocksInbound): socks behind one generated account, user = pass. */
        private fun JSONObject.isXrayBridge(): Boolean {
            if (optString("protocol") != "socks") return false
            val settings = optJSONObject("settings") ?: return false
            val account = settings.optJSONArray("accounts")?.optJSONObject(0) ?: return false
            val user = account.optString("user")
            return settings.optString("auth") == "password" && user.isNotEmpty() && user == account.optString("pass")
        }
    }
}
