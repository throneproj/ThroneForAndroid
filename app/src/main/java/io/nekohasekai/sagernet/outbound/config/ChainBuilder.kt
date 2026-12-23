package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.common.relaxXrayTcpKeepAlive
import io.nekohasekai.sagernet.outbound.common.setXrayDialerProxy
import io.nekohasekai.sagernet.outbound.common.useXraySystemCA
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.types.AutoSelector
import io.nekohasekai.sagernet.outbound.types.Custom
import io.nekohasekai.sagernet.outbound.types.Socks

/** ChainBuildRequest (generate.cpp:1413-1428). */
internal class ChainRequest(
    /** Exit first: index 0 is the hop whose address the traffic leaves from (unwrapChain, :1296-1308). */
    val hopIds: List<Long>,
    val prefix: String,
    val includeProxy: Boolean = false,
    val link: Boolean = true,
    val startSuffix: Int = 0,
    /** Pre-reserved bridge ports; anything <= 0 lets the chain reserve its own. */
    val singToXrayPort: Int = -1,
    val xrayToSingPort: Int = -1,
    val xrayFullConfigPort: Int = -1,
    /**
     * A custom Xray full config that ends the chain runs beside other Xray instances: it goes to
     * [BuildState.xrayFullConfigs] instead of the single Xray slot, without what would clash with another instance.
     */
    val sideXrayInstance: Boolean = false,
    /** Hop 0 is the WARP hop: it becomes `proxy` dialing through hop 1, which becomes `warp-bypass`. */
    val warpWrap: Boolean = false,
    val origin: HopOrigin = HopOrigin.NONE,
    /** The directly dialed hop detours here instead; an Xray one is bridged back into sing-box for it. */
    val tailDetour: String = "",
    val tailResolvesViaDns: Boolean = false,
)

/** A group whose landing / front proxy a chain carries, by name. */
internal class ChainGroup(val name: String, val landingProxyId: Long, val frontProxyId: Long)

/**
 * Where the hop ids of a chain come from, for missingHopError (generate.cpp): the profile being built (the desktop's
 * BuildContext::ent) and the groups whose landing / front proxy the chain carries.
 */
internal class HopOrigin(val profile: Outbound? = null, val groups: List<ChainGroup> = emptyList()) {
    companion object {
        val NONE = HopOrigin()
    }
}

/** hopChainOptions (generate.cpp:1310-1319) without the auxiliary-endpoint members. */
internal class HopChainOptions(
    val prefix: String,
    val includeProxy: Boolean = false,
    val link: Boolean = true,
    val startSuffix: Int = 0,
    val markIngress: Boolean = false,
    val warpWrap: Boolean = false,
    /** The last hop's detour, an outbound built outside this chain. */
    val tailDetour: String = "",
    val tailResolvesViaDns: Boolean = false,
)

/** memberBridges (generate.cpp:1563-1574): the loopback bridges one auto-selector member chain will create. */
internal class MemberBridges(val singToXray: Boolean, val xrayToSing: Boolean, val xrayFullConfig: Boolean) {
    val count: Int get() = (if (singToXray) 1 else 0) + (if (xrayToSing) 1 else 0) + (if (xrayFullConfig) 1 else 0)
}

/** The top-level keys of a side instance's config that would clash with another Xray instance, lower-cased. */
private val SIDE_INSTANCE_ISOLATED_KEYS = setOf("inbounds", "api", "metrics", "reverse", "env", "geodata")

/** The endpoint types whose switch (the key) opens a TUN device of their own, as the pinned core's options name it. */
private val SYSTEM_STACK_ENDPOINTS = mapOf(
    "wireguard" to "system", "openvpn-client" to "system", "openvpn-server" to "system", "openconnect" to "system",
    "ikev2-client" to "system", "ikev2-server" to "system", "sstp-client" to "system", "sstp-server" to "system",
    "masque" to "system", "masque-client" to "system", "masque-server" to "system", "tailscale" to "system_interface",
)

/** chainScan (generate.cpp:1204-1213). */
private class ChainScan {
    var hopCount = 0
    var extraCoreCount = 0
    var extraCoreIdx = -1
    var xrayFullConfigCount = 0
    var xrayFullConfigIdx = -1
    var xrayHopCount = 0
    var hasCustomFullConfig = false
    var coreTransitions = 0
}

/** socksBridgeInbound (generate.cpp:340-351): the sing-box side of an Xray -> sing-box bridge. */
internal fun socksBridgeInbound(tag: String, bridge: BridgeConfig): JsonObject = jsonObjectOf(
    "type" to "socks",
    "tag" to tag,
    "listen" to bridge.host,
    "listen_port" to bridge.port,
    "users" to JsonArray.of(jsonObjectOf("username" to bridge.auth, "password" to bridge.auth)),
)

/** xraySocksInbound (generate.cpp:353-368): the Xray side of a sing-box -> Xray bridge. */
internal fun xraySocksInbound(tag: String, bridge: BridgeConfig): JsonObject = jsonObjectOf(
    "tag" to tag,
    "listen" to bridge.host,
    "port" to bridge.port,
    "protocol" to "socks",
    "settings" to jsonObjectOf(
        "auth" to "password",
        "udp" to true,
        "accounts" to JsonArray.of(jsonObjectOf("user" to bridge.auth, "pass" to bridge.auth)),
    ),
)

/**
 * The hop-list machinery of generate.cpp:1204-1600: the core-transition scan, the sing-box and Xray chain builders,
 * the loopback bridges between the two cores and the built-in WARP hop ([warp], resolved for [WarpHop.PROFILE_ID]).
 * Auxiliary VPN endpoints are not generated on Android.
 */
internal class ChainBuilder(
    private val profiles: ProfileProvider,
    private val ctx: BuildContext,
    private val state: BuildState,
    private val warp: Outbound? = null,
) {
    /** usesXrayCore (generate.cpp:428-431). */
    fun usesXrayCore(outbound: Outbound): Boolean = outbound.isXray() || outbound.isXrayFullConfig()

    /**
     * proxyPathUsesXray (:434-454): a chain when any hop does (its auto-selector hop as below), an auto-selector when
     * any member of its build does ([selectorBuild], the plan's build list of the started or the hop selector),
     * otherwise the profile itself.
     */
    fun proxyPathUsesXray(outbound: Outbound, selectorBuild: List<Long> = emptyList()): Boolean {
        val ids = when (outbound.type) {
            "chain" -> TypeAccess.chainHops(outbound)
            "autoselector" -> selectorBuild
            else -> return usesXrayCore(outbound)
        }
        for (id in ids) {
            val hop = profiles.get(id) ?: continue
            if (if (hop.type == "autoselector") proxyPathUsesXray(hop, selectorBuild) else usesXrayCore(hop)) return true
        }
        return false
    }

    /** chainSelectorHop (generate.cpp): the id and selector of a chain's first auto-selector hop, null when it has none. */
    fun selectorHop(outbound: Outbound): Pair<Long, AutoSelector>? {
        for (id in TypeAccess.chainHops(outbound)) {
            val hop = profiles.get(id) as? AutoSelector ?: continue
            return id to hop
        }
        return null
    }

    /**
     * bridgesFor (:1576-1592), counted like [resolveHops] counts, so the pre-reserved ports line up with the chain;
     * [tailIntoSing] when the directly dialed hop detours into a sing-box outbound (the selector's upstream).
     */
    fun bridgesFor(hopIds: List<Long>, tailIntoSing: Boolean = false): MemberBridges {
        var singToXray = false
        var xrayToSing = false
        var xrayFullConfig = false
        var inXray = false
        for (id in hopIds) {
            val hop = profiles.get(id) ?: continue
            if (hop.isXrayFullConfig()) xrayFullConfig = true
            val xray = hop.isXray()
            if (xray && !inXray) singToXray = true
            if (!xray && inXray) xrayToSing = true
            inXray = xray
        }
        if (tailIntoSing && inXray) xrayToSing = true
        return MemberBridges(singToXray, xrayToSing, xrayFullConfig)
    }

    /** fitsBeforeUpstream (generate.cpp): [resolveHops]' budget with the shared upstream counted as one more sing-box hop. */
    fun fitsBeforeUpstream(hopIds: List<Long>): Boolean {
        var transitions = 0
        var inXray = false
        for (id in hopIds) {
            val hop = profiles.get(id) ?: return false
            if (hop.isXrayFullConfig() || hop.isExtraCore()) return false
            val xray = hop.isXray()
            if (xray != inXray) transitions++
            inXray = xray
        }
        if (inXray) transitions++
        return transitions <= 2
    }

    /** unwrapChain (:1296-1308): the hop ids exit first, i.e. the stored in -> out list reversed. */
    fun unwrapChain(id: Long): List<Long> {
        val outbound = profiles.get(id) ?: return emptyList()
        if (outbound.type == "chain") return TypeAccess.chainHops(outbound).asReversed()
        return listOf(id)
    }

    // chainScanError (:1215-1235)
    private fun chainScanError(scan: ChainScan): String {
        if (scan.hasCustomFullConfig)
            return "Custom full config profiles cannot be used in a chain; only custom outbound profiles are chainable"
        if (scan.extraCoreCount > 1)
            return "Only one extra-core profile is allowed in a chain"
        if (scan.xrayFullConfigCount > 1)
            return "Only one custom Xray full config profile is allowed in a chain"
        if (scan.extraCoreCount > 0 && scan.xrayFullConfigCount > 0)
            return "Extra-core and custom Xray full config profiles cannot be combined in a chain"
        if (scan.xrayFullConfigCount > 0 && scan.xrayHopCount > 0)
            return "Custom Xray full config cannot be combined with other Xray hops in a chain (only one Xray instance is supported at a time)"
        // The last hop is the entry side: an extra core's socks server must be dialed directly, nothing runs after it.
        if (scan.extraCoreCount == 1 && scan.hopCount > 1 && scan.extraCoreIdx != scan.hopCount - 1)
            return "Extra-core profiles can only be the final hop in a chain (top of the chain editor)"
        // Same for a custom Xray full config: traffic exits through its socks bridge into the user's Xray.
        if (scan.xrayFullConfigCount == 1 && scan.hopCount > 1 && scan.xrayFullConfigIdx != scan.hopCount - 1)
            return "Custom Xray full config can only be the final hop in a chain (top of the chain editor)"
        if (scan.coreTransitions > 2)
            return "Too many core transitions, the valid sequence is: (optional sing-box chain)->(optional xray chain)->(optional sing-box chain)"
        return ""
    }

    // missingHopError: names the setting that still points at a deleted profile, so the user knows what to amend.
    fun missingHopError(id: Long, origin: HopOrigin): String {
        val profile = origin.profile
        if (profile != null && profile.type == "chain" && id in TypeAccess.chainHops(profile)) {
            return "Chain \"${profile.name}\" has a hop (profile id $id) that no longer exists, edit the chain to remove it"
        }
        for (group in origin.groups) {
            if (group.frontProxyId == id) return "Group \"${group.name}\" has a front proxy that has been deleted."
            if (group.landingProxyId == id) return "Group \"${group.name}\" has a landing proxy that has been deleted."
        }
        return "A proxy in the chain can no longer be found."
    }

    /**
     * entIDListtoEntList (:1237-1294): resolves the hops exit-first and records where the walk enters and leaves
     * the Xray core, so the caller knows which loopback bridges it must create.
     */
    private fun resolveHops(hopIds: List<Long>, hops: MutableList<Hop>, origin: HopOrigin): String {
        val scan = ChainScan()
        var inXray = false
        for (id in hopIds) {
            if (id == WarpHop.PROFILE_ID) {
                val warpHop = warp ?: return missingHopError(id, origin)
                if (inXray) {
                    state.xrayToSingTransitioned = true
                    scan.coreTransitions++
                }
                inXray = false
                hops.add(Hop(id, warpHop))
                continue
            }
            val outbound = profiles.get(id) ?: return missingHopError(id, origin)
            if (outbound.invalid) return "Profile $id has a type this build cannot use: ${outbound.type}"
            if (!inXray && outbound.isXray()) {
                state.singToXrayTransitioned = true
                scan.coreTransitions++
            }
            if (inXray && !outbound.isXray()) {
                state.xrayToSingTransitioned = true
                scan.coreTransitions++
            }
            inXray = outbound.isXray()
            if (outbound.type == "chain") return "Chain in Chain is not allowed"
            // A selector resolves to a different member over time; a chain hop has to stay put.
            if (outbound.type == "autoselector") return "An auto selector cannot be used as a hop; it is not a fixed server"
            if (outbound.isExtraCore()) {
                scan.extraCoreCount++
                scan.extraCoreIdx = hops.size
            }
            if (outbound.isXrayFullConfig()) {
                scan.xrayFullConfigCount++
                scan.xrayFullConfigIdx = hops.size
            }
            if (outbound.isXray()) scan.xrayHopCount++
            if (TypeAccess.isCustomFullConfig(outbound)) scan.hasCustomFullConfig = true
            hops.add(Hop(id, outbound))
        }
        scan.hopCount = hops.size
        return chainScanError(scan)
    }

    /**
     * Stands in for the desktop's IsValid (generate.cpp:2408-2525) before a test candidate is built: the hop walk
     * and every hop's Build() / BuildXray() run once, and the first error is the reason to skip the candidate.
     */
    fun candidateError(hopIds: List<Long>, origin: HopOrigin = HopOrigin.NONE): String {
        val hops = ArrayList<Hop>()
        val scanError = resolveHops(hopIds, hops, origin)
        if (scanError.isNotEmpty()) return scanError
        if (hops.isEmpty()) return "The profile has no hops"
        for (hop in hops) {
            val outbound = hop.outbound
            if (outbound.isXrayFullConfig()) {
                val custom = TypeAccess.asCustom(outbound) ?: return "Failed to cast to Custom for Xray full config hop"
                if (custom.configObject().isEmpty()) return "Custom Xray full config is not valid JSON"
            } else {
                val result = if (outbound.isXray()) outbound.buildXray(ctx) else outbound.buildChecked(ctx)
                if (!result.ok) return result.error
            }
        }
        return ""
    }

    /**
     * buildOutboundChain (:1430-1560). Returns the ingress tag (the hop the rules name) and reports failures through
     * [BuildState.error].
     *
     * Bridge topology: the hop list is split at the first Xray hop into leading sing-box hops (exit side), the Xray
     * hops, and tailing sing-box hops (entry side). The last leading sing-box hop detours into a synthetic socks hop
     * that dials the Xray socks inbound (sing-box -> Xray); the last Xray hop dials a socks outbound that lands on the
     * sing-box `bridge-<tag>` inbound, whose route rule sends it into the first tailing hop (Xray -> sing-box).
     */
    fun buildOutboundChain(req: ChainRequest): String {
        val ingressTag = if (req.includeProxy) Tags.PROXY else hopTag(req.prefix, req.startSuffix)

        state.singToXrayTransitioned = false
        state.xrayToSingTransitioned = false
        val hops = ArrayList<Hop>()
        val scanError = resolveHops(req.hopIds, hops, req.origin)
        if (scanError.isNotEmpty()) {
            state.error = scanError
            return ingressTag
        }

        val last = hops.lastOrNull()
        if (last != null && last.outbound.isXrayFullConfig()) {
            val custom = TypeAccess.asCustom(last.outbound)
            if (custom == null) {
                state.error = "Failed to cast to Custom for Xray full config hop"
                return ingressTag
            }
            val userXrayConfig = custom.configObject()
            if (userXrayConfig.isEmpty()) {
                state.error = "Custom Xray full config is not valid JSON"
                return ingressTag
            }
            io.nekohasekai.sagernet.outbound.common.upgradeXrayConfig(userXrayConfig)
            // A pre-reserved 0 means the caller's reservation failed; reserve again rather than bake in a dead port.
            var port = req.xrayFullConfigPort
            if (port <= 0) port = state.ports.reserve(1, custom.bridgeHost)[0]
            if (port <= 0) {
                state.error = "Could not reserve a local port for the custom Xray full config bridge"
                return ingressTag
            }
            // Custom.build() emits the socks outbound to this bridge when the hop is built (custom.h:127-135).
            custom.bridgePort = port
            custom.bridgeAuth = LocalPorts.randomAuth(32)
            val bridgeInbound = xraySocksInbound(
                Tags.XRAY_FULL_CONFIG_IN, BridgeConfig(true, custom.bridgePort, custom.bridgeAuth, custom.bridgeHost),
            )
            bridgeInbound["sniffing"] = jsonObjectOf(
                "enabled" to true,
                "destOverride" to JsonArray.of("http", "tls", "quic"),
                "routeOnly" to false,
            )
            // The bridge takes the place of the listener other clients feed, so the config's routing applies to it unchanged.
            // Reads the inbounds, so it must run before they are dropped.
            val listenerAt = Custom.xrayClientListenerIndex(userXrayConfig.array("inbounds"))
            if (listenerAt >= 0) Custom.takeOverXrayListener(bridgeInbound, userXrayConfig.array("inbounds")[listenerAt] as JsonObject)
            if (req.sideXrayInstance) {
                // Only what clashes with another instance goes; routing, balancers and observatories stay.
                for (key in userXrayConfig.keys()) if (key.lowercase() in SIDE_INSTANCE_ISOLATED_KEYS) userXrayConfig.remove(key)
            }
            val inbounds = JsonArray()
            inbounds.add(bridgeInbound)
            if (!state.forTest) {
                for ((i, item) in userXrayConfig.array("inbounds").withIndex()) if (i != listenerAt) inbounds.add(item)
            }
            userXrayConfig["inbounds"] = inbounds
            if (ctx.xrayUseSystemCA) {
                for (outbound in userXrayConfig.array("outbounds")) if (outbound is JsonObject) useXraySystemCA(outbound)
            }
            if (req.sideXrayInstance) {
                state.xrayFullConfigs.add(userXrayConfig.toCompact())
            } else {
                state.xrayConfig = userXrayConfig
                state.isXrayNeeded = true
            }
        }

        val initialSingHops = ArrayList<Hop>()
        val xrayHops = ArrayList<Hop>()
        val tailingSingHops = ArrayList<Hop>()
        for (hop in hops) {
            if (hop.outbound.isXray()) xrayHops.add(hop)
            else if (xrayHops.isEmpty()) initialSingHops.add(hop)
            else tailingSingHops.add(hop)
        }
        val xrayTail = req.tailDetour.isNotEmpty() && xrayHops.isNotEmpty() && tailingSingHops.isEmpty()
        if (xrayTail) state.xrayToSingTransitioned = true
        val ports = ArrayList<Int>()
        fun bridgePort(given: Int): Int {
            if (given > 0) return given
            if (ports.isEmpty()) ports.addAll(state.ports.reserve(2))
            return ports.removeAt(0)
        }
        if (state.singToXrayTransitioned) {
            val port = bridgePort(req.singToXrayPort)
            if (port <= 0) {
                state.error = "Could not reserve a local port for the sing-box -> Xray bridge"
                return ingressTag
            }
            val bridge = BridgeConfig(true, port, LocalPorts.randomAuth(32))
            state.singToXrayBridges.add(bridge)
            val socks = Socks()
            socks.username = bridge.auth
            socks.password = bridge.auth
            socks.server = bridge.host
            socks.serverPort = bridge.port
            initialSingHops.add(Hop(-1, socks))
        }
        var xrayToSingBridge = BridgeConfig()
        if (state.xrayToSingTransitioned) {
            val port = bridgePort(req.xrayToSingPort)
            if (port <= 0) {
                state.error = "Could not reserve a local port for the Xray -> sing-box bridge"
                return ingressTag
            }
            xrayToSingBridge = BridgeConfig(true, port, LocalPorts.randomAuth(32))
            state.xrayToSingBridges.add(xrayToSingBridge)
        }

        val leadingOpts = HopChainOptions(
            req.prefix, req.includeProxy, req.link, req.startSuffix, markIngress = false, warpWrap = req.warpWrap,
            tailDetour = if (xrayHops.isEmpty()) req.tailDetour else "", tailResolvesViaDns = req.tailResolvesViaDns,
        )
        // The synthetic bridge socks hop counts, so the tailing numbering continues after it (D.8: proxy, config-1, config-2).
        val tailingStartSuffix = req.startSuffix + initialSingHops.size
        if (initialSingHops.isNotEmpty()) {
            buildSingboxChain(initialSingHops, leadingOpts)
            if (state.failed) return ingressTag
        }
        if (xrayHops.isNotEmpty()) {
            buildXrayChain(xrayHops, leadingOpts, xrayToSingBridge)
            if (state.failed) return ingressTag
            if (xrayTail) state.singIngressTags.add(req.tailDetour)
        }
        if (tailingSingHops.isNotEmpty()) {
            buildSingboxChain(
                tailingSingHops,
                HopChainOptions(
                    req.prefix, false, req.link, tailingStartSuffix, markIngress = true,
                    tailDetour = req.tailDetour, tailResolvesViaDns = req.tailResolvesViaDns,
                ),
            )
        }
        return ingressTag
    }

    /** resolvesHostnamesViaDnsRules (generate.cpp): endpoints and plain SOCKS4, whose server cannot resolve names (SOCKS4a can). */
    fun resolvesHostnamesViaDnsRules(outbound: Outbound): Boolean =
        outbound.isEndpoint() || TypeAccess.asSocks(outbound)?.let { it.version == 4 && !it.socks4a } == true

    /**
     * buildSingboxChain (:1321-1369). Hop idx gets `<prefix>-<startSuffix+idx>` (idx 0 is `proxy` for the main
     * chain) and, when linked, `detour` to the next tag: the exit is dialed through the next hop, and so on until the
     * entry hop, which is dialed directly. Under [HopChainOptions.warpWrap] idx 0 is WARP as `proxy` and idx 1 takes
     * `warp-bypass`, the tag rules name to skip WARP.
     */
    private fun buildSingboxChain(hops: List<Hop>, opts: HopChainOptions) {
        // Off while a custom DNS object leaves out the dns-ech servers.
        val echResolverServers = !customDnsObject(ctx, state)
        for (idx in hops.indices) {
            var tag = hopTag(opts.prefix, opts.startSuffix + idx)
            val nextTag = if (idx < hops.size - 1) hopTag(opts.prefix, opts.startSuffix + idx + 1) else ""
            if (opts.includeProxy && idx == 0) tag = Tags.PROXY
            if (opts.warpWrap && idx == 1) tag = Tags.WARP_BYPASS
            if (opts.markIngress && idx == 0) state.singIngressTags.add(tag)
            val hop = hops[idx]
            // Only the head hop (and the exit's wrapped outbound) gets a tag rules can name.
            if (idx == 0 || (opts.warpWrap && idx == 1)) state.collectVpnEndpoint(tag, hop.outbound)
            val result = hop.outbound.buildChecked(ctx)
            if (!result.ok) {
                state.error += result.error
                return
            }
            val obj = result.json
            // A system interface needs a TUN only the VpnService may open; the userspace stack runs the same endpoint.
            if (TypeAccess.asCustom(hop.outbound) != null) SYSTEM_STACK_ENDPOINTS[obj.string("type")]?.let { obj.remove(it) }
            obj["tag"] = tag
            state.collectDnsTunnelDomains(hop.outbound)
            // ECH fetches its config list through this key alone; the dns-ech server is direct and rule-free, so it also serves the realm and detour cases below.
            val echResolver = if (echResolverServers) hopEchResolver(hop.outbound) else ""
            if (echResolver.isNotEmpty()) {
                val echTag = echResolverTag(echResolver)
                state.echResolvers[echTag] = echResolver
                obj["domain_resolver"] = directDomainResolver(ctx).also { it["server"] = echTag }
            }
            // Realm reads its STUN resolver off this key only; without it the hosts go through DNS rules (:1356-1358).
            if (TypeAccess.realmActive(hop.outbound) && !obj.contains("domain_resolver")) {
                obj["domain_resolver"] = jsonObjectOf("server" to Tags.DNS_DIRECT)
            }
            val tail = nextTag.isEmpty() && opts.tailDetour.isNotEmpty()
            if (nextTag.isNotEmpty() && opts.link) obj["detour"] = nextTag
            if (tail) obj["detour"] = opts.tailDetour
            if (opts.warpWrap && idx == 0) obj["detour"] = Tags.WARP_BYPASS
            // A detour gets the server hostname unresolved; endpoints look it up via DNS rules, which end at dns-remote over the proxy.
            val detourResolvesViaDns = if (tail) opts.tailResolvesViaDns
            else nextTag.isNotEmpty() && opts.link && resolvesHostnamesViaDnsRules(hops[idx + 1].outbound)
            if (detourResolvesViaDns && !hop.outbound.isEndpoint() && !obj.contains("domain_resolver")) {
                obj["domain_resolver"] = directDomainResolver(ctx)
            }
            if (hop.outbound.isEndpoint()) state.endpoints.add(obj) else state.outbounds.add(obj)
        }
    }

    /**
     * buildXrayChain (:1371-1411). Numbering restarts at startSuffix inside the Xray namespace (not offset by the
     * leading sing-box hops); hops link with `streamSettings.sockopt.dialerProxy`, and the last one dials the socks
     * outbound of the Xray -> sing-box bridge when there is one.
     */
    private fun buildXrayChain(hops: List<Hop>, opts: HopChainOptions, bridge: BridgeConfig) {
        for (idx in hops.indices) {
            var tag = hopTag(opts.prefix, opts.startSuffix + idx)
            val nextTag = if (idx < hops.size - 1 || bridge.needed) hopTag(opts.prefix, opts.startSuffix + idx + 1) else ""
            if (opts.includeProxy && idx == 0) tag = Tags.PROXY
            if (idx == 0) state.xrayIngressTags.add(tag)
            val result = hops[idx].outbound.buildXray(ctx)
            if (!result.ok) {
                state.error += result.error
                return
            }
            val obj = result.json
            obj["tag"] = tag
            // Xray removed outbound-level proxySettings; sockopt.dialerProxy is its 1:1 replacement, the XHTTP download leg included.
            if (nextTag.isNotEmpty() && (opts.link || bridge.needed)) setXrayDialerProxy(obj, nextTag)
            if (ctx.xrayUseSystemCA) useXraySystemCA(obj)
            relaxXrayTcpKeepAlive(obj)
            state.xrayOutbounds.add(obj)
        }
        if (bridge.needed) {
            state.xrayOutbounds.add(
                jsonObjectOf(
                    "tag" to hopTag(opts.prefix, opts.startSuffix + hops.size),
                    "protocol" to "socks",
                    "settings" to jsonObjectOf(
                        "address" to bridge.host,
                        "port" to bridge.port,
                        "user" to bridge.auth,
                        "pass" to bridge.auth,
                    ),
                ),
            )
        }
    }
}
