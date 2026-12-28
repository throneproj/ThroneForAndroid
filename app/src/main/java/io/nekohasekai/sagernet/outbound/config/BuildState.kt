package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.types.Custom
import io.nekohasekai.sagernet.outbound.types.Dnstt
import io.nekohasekai.sagernet.outbound.types.Ikev2
import io.nekohasekai.sagernet.outbound.types.MasterDns
import io.nekohasekai.sagernet.outbound.types.NetBird
import io.nekohasekai.sagernet.outbound.types.OpenConnect
import io.nekohasekai.sagernet.outbound.types.OpenVpn
import io.nekohasekai.sagernet.outbound.types.Sstp
import io.nekohasekai.sagernet.outbound.types.TUNNEL_DNS_NONE
import io.nekohasekai.sagernet.outbound.types.TUNNEL_DNS_PREFER
import io.nekohasekai.sagernet.outbound.types.TUNNEL_DNS_STRICT
import io.nekohasekai.sagernet.outbound.types.Tailscale
import java.util.TreeMap

/** The tag vocabulary of generate.cpp:43-74. */
internal object Tags {
    const val PROXY = "proxy"
    const val DIRECT = "direct"
    const val WARP_BYPASS = "warp-bypass"
    const val HTTP_DEFAULT = "http-default"

    const val DNS_REMOTE = "dns-remote"
    const val DNS_DIRECT = "dns-direct"
    const val DNS_LOCAL = "dns-local"
    const val DNS_FAKE = "dns-fake"
    const val DNS_HOSTS = "dns-hosts"
    const val DNS_TAILSCALE = "dns-tailscale"
    const val DNS_VPN_PREFIX = "dns-vpn"
    const val DNS_ECH_PREFIX = "dns-ech"

    const val DNS_IN = "dns-in"
    const val MIXED_IN = "mixed-in"
    const val TUN_IN = "tun-in"
    const val TPROXY_IN = "tproxy-in"
    const val XRAY_FULL_CONFIG_IN = Custom.XRAY_FULL_CONFIG_BRIDGE_TAG

    const val MAIN_CHAIN_PREFIX = "config"
    const val ROUTE_CHAIN_PREFIX = "route"
    const val POOL_CHAIN_PREFIX = "pool"
    const val SELECTOR_UPSTREAM_PREFIX = "upstream"
    const val HANDSHAKE_PREFIX = "handshake"
    const val ENDPOINT_PREFIX = "aux"
    const val CHAIN_SELECTOR = "auto-selector"
    const val TEST_CHAIN_PREFIX = "proxy"
    const val BRIDGE_PREFIX = "bridge"
}

/** hopTag (generate.cpp:76). */
internal fun hopTag(prefix: String, index: Int): String = "$prefix-$index"

/** dnsRoleTags (generate.cpp): the server tags of a DNS role, the lead keeping the plain tag that resolvers pin. */
internal fun dnsRoleTags(lead: String, count: Int): List<String> = List(count) { if (it == 0) lead else hopTag(lead, it) }

/** DnsRace (generate.cpp): a role tag (dns-remote, dns-direct) -> its servers, lead first, and the race groups emitted. */
internal class DnsRace {
    val members = HashMap<String, List<String>>()
    var groups = 0
}

/**
 * bridgeTagFor (generate.cpp): the sing-box inbound the Xray -> sing-box bridge [idx] lands on. Pool members bridging
 * into one shared upstream repeat its ingress tag, so a repeat takes the count of the ones before it as a suffix.
 */
internal fun bridgeTagFor(singIngressTags: List<String>, idx: Int): String {
    val ingress = singIngressTags[idx]
    val repeats = (0 until idx).count { singIngressTags[it] == ingress }
    val tag = "${Tags.BRIDGE_PREFIX}-$ingress"
    return if (repeats == 0) tag else "$tag-$repeats"
}

/** coreBridgeConfig (generate.cpp:173-178). */
internal class BridgeConfig(
    val needed: Boolean = false,
    val port: Int = -1,
    val auth: String = "",
    val host: String = "127.0.0.1",
)

/**
 * One resolved hop of a chain: the stored profile's outbound, or a synthetic one the generator created (the socks
 * hop into the Xray inbound, generate.cpp:1502-1508, with id -1).
 */
internal class Hop(val id: Long, val outbound: Outbound)

/** DomainSelectors (generate.cpp:85-95): the prefixed selector lists of one DNS routing target. */
internal class DomainSelectors {
    val ruleSets = JsonArray()
    val domains = JsonArray()
    val suffixes = JsonArray()
    val keywords = JsonArray()
    val regexes = JsonArray()

    fun hasInlineConditions(): Boolean =
        domains.isNotEmpty() || suffixes.isNotEmpty() || keywords.isNotEmpty() || regexes.isNotEmpty()
}

/** DNSDeps::Sites: what [direct] or the remote DNS answers, only on the networks [conditions] name if there are any. */
internal class DnsSites(val direct: Boolean, val conditions: JsonObject) {
    val selectors = DomainSelectors()
}

/**
 * BuildPrerequisites (generate.cpp:137-171) as far as Android generates them: no DNS-server hijack selectors and no
 * address sets. Test builds leave it empty.
 */
internal class Prerequisites {
    /** The sites of the route rules in rule order, neighbours with the same server and network conditions merged. */
    val dnsSites = ArrayList<DnsSites>()

    /** What "auto" makes of the final DNS server ([RouteProfile.proxiesOnlyListedSites]). */
    var dnsAutoDirect = false

    /** [RouteProfile.directIps] while enable_tun_routing keeps them out of the tun. */
    val directIpCidrs = ArrayList<String>()

    /** vpn_private_ranges minus every range a non-direct rule takes away from direct (#1741). */
    val bypassedPrivateRanges = ArrayList<String>()

    /** -1 proxy, -2 direct, -5 warp-bypass (proxy without WARP) and, once built, every route outbound and endpoint by profile id -> its tag. */
    val outboundMap = HashMap<Long, String>()

    /** Route outbound profile id -> its hops, exit first, wrapped in the landing / front proxy of its own group. */
    val routeChains = LinkedHashMap<Long, StartPath>()

    /** route.rule_set: tag -> download URL, first-seen order. */
    val ruleSets = LinkedHashMap<String, String>()
}

/**
 * hopEchResolver (generate_chain.cpp): the resolver a hop's ECH fetches its config list through, "" without one; one
 * [DnsServers.parseDnsAddress] refuses, or a dhcp one, counts as unset.
 */
internal fun hopEchResolver(hop: Outbound): String {
    if (!hop.hasTls()) return ""
    val tls = hop.getTls()
    if (!tls.enabled || !tls.ech.enabled) return ""
    if (tls.ech.config.isNotEmpty() || tls.ech.config_path.isNotEmpty()) return ""
    val resolver = QtStrings.trimmed(tls.ech.resolver)
    val parsed = DnsServers.parseDnsAddress(resolver).address ?: return ""
    return if (parsed.type == "dhcp") "" else resolver
}

/** An endpoint of the routing profile: the tags that rules can name, its own first, each with the hops from there on, exit first. */
internal class RouteEndpoint(val profileId: Long, val tags: Map<String, List<Long>>)

/** The auto selector of a routing rule: its hops from the landing proxy of its group to the front one, exit first. */
internal class RuleSelector(val path: StartPath, val plan: AutoSelectorPlan, val build: AutoSelectorBuild)

/** The per-build state of generate.cpp:180-207 that the sections share; [ports] takes every bridge port reserved. */
internal class BuildState(val forTest: Boolean, val ports: PortLease) {
    var proxyUsesXray = false
    val prerequisites = Prerequisites()

    var error = ""
    val outbounds = JsonArray()
    val endpoints = JsonArray()
    val xrayOutbounds = JsonArray()
    val xrayIngressTags = ArrayList<String>()
    val singIngressTags = ArrayList<String>()
    val singToXrayBridges = ArrayList<BridgeConfig>()
    val xrayToSingBridges = ArrayList<BridgeConfig>()

    /** The hops of a built path from a VPN tunnel on, exit first -> the tag of that tunnel. */
    val tunnels = HashMap<List<Long>, String>()

    /** Profile id -> the tag its path was built under to carry handshakes. */
    val handshakeTags = HashMap<Long, String>()

    /** The Tailscale and NetBird profiles built so far. */
    val nodes = HashSet<Long>()

    val routeEndpoints = ArrayList<RouteEndpoint>()

    /** The tags of [routeEndpoints] by priority: two of them may claim the same address or name. */
    var endpointTags: List<String> = emptyList()

    /** The DNS server of the Tailscale network that the started profile exits through. */
    var tailscaleDns: JsonObject? = null

    /** DNS tunnel domains; a loopback stub resolver forwarding them back through the Tun must not reach dns-remote. */
    val dnsTunnelDomains = ArrayList<String>()

    /** dns-ech server tag -> the resolver a hop's ECH fetches its config list through, key-sorted like the desktop's QMap. */
    val echResolvers = TreeMap<String, String>()

    /**
     * VPN endpoint hop tag -> its type ("openvpn", "tailscale", ...), which is also its DNS server type, while its tunnel
     * DNS is on; key-sorted like the desktop's QMap.
     */
    val vpnEndpointTags = TreeMap<String, String>()

    /** The tunnel whose DNS takes every query that would go to dns-remote; the last strict main hop wins. */
    var vpnStrictTag = ""

    /** The tunnels that carry only their advertised routes: as route.final they get the gate rules. */
    val vpnGateTags = ArrayList<String>()

    // BuildConfigResult (generate.h:35-51)
    val coreConfig = JsonObject()
    var xrayConfig = JsonObject()
    var isXrayNeeded = false
    var tunIPv4Cidr: String? = null
    val xrayFullConfigs = ArrayList<String>()
    var autoSelector: AutoSelectorBuild? = null

    /** Those that only routing rules use, with what they were planned from. */
    val ruleSelectors = ArrayList<RuleSelector>()
    val routeRuleOrigins = ArrayList<RouteRuleOrigin>()

    val failed: Boolean get() = error.isNotEmpty()

    /** collectDnsTunnelDomains (generate.cpp). */
    fun collectDnsTunnelDomains(hop: Outbound) {
        val domains = when (hop) {
            is Dnstt -> listOf(hop.domain)
            is MasterDns -> hop.domains
            else -> return
        }
        for (domain in domains) {
            // sing-box lower-cases the query name but matches domain_suffix entries verbatim.
            val name = Hosts.toAceHost(domain.trim()).lowercase().removeSuffix(".")
            if (name.isNotEmpty() && !dnsTunnelDomains.contains(name)) dnsTunnelDomains.add(name)
        }
    }

    /** noteNamedVpn (generate_chain.cpp): what DNS and route have to know about a VPN whose tag a rule can name. */
    fun collectVpnEndpoint(tag: String, hop: Outbound) {
        val (tunnelDns, gated) = when (hop) {
            is OpenVpn -> hop.tunnel_dns to hop.only_advertised_routes
            is OpenConnect -> hop.tunnel_dns to hop.only_advertised_routes
            is Ikev2 -> hop.tunnel_dns to hop.only_advertised_routes
            is Sstp -> hop.tunnel_dns to hop.only_advertised_routes
            is NetBird -> hop.tunnel_dns to false
            is Tailscale -> TUNNEL_DNS_PREFER to false
            else -> return
        }
        if (tunnelDns != TUNNEL_DNS_NONE) vpnEndpointTags[tag] = hop.type
        // Only the main profile owns the remote queries; a routing-rule tunnel keeps to the names it claims.
        if (tunnelDns == TUNNEL_DNS_STRICT && (tag == Tags.PROXY || tag == Tags.WARP_BYPASS)) vpnStrictTag = tag
        if (gated && tag !in vpnGateTags) vpnGateTags.add(tag)
    }

    /** bridgeIngressMismatch (generate.cpp:209-213). */
    fun bridgeIngressMismatch(): String =
        if (xrayToSingBridges.size != singIngressTags.size) "xray to sing-box bridges count does not match ingress tags count" else ""
}
