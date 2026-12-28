package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.OutboundChecks
import io.nekohasekai.sagernet.outbound.common.relaxXrayTcpKeepAlive
import io.nekohasekai.sagernet.outbound.common.setXrayDialerProxy
import io.nekohasekai.sagernet.outbound.common.useXraySystemCA
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.types.Custom
import io.nekohasekai.sagernet.outbound.types.NetBird
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.outbound.types.Tailscale
import io.nekohasekai.sagernet.validation.vtr

/** ChainBuildRequest (generate.cpp:1413-1428). */
internal data class ChainRequest(
    /** Exit first: index 0 is the hop whose address the traffic leaves from (unwrapChain, :1296-1308). */
    val hopIds: List<Long>,
    val prefix: String,
    val includeProxy: Boolean = false,
    val link: Boolean = true,
    val startSuffix: Int = 0,
    /** Hop 0 is the WARP hop: it becomes `proxy` dialing through hop 1, which becomes `warp-bypass`. */
    val warpWrap: Boolean = false,
    /** The directly dialed hop detours here instead; an Xray one is bridged back into sing-box for it. */
    val tailDetour: String = "",
    /** The hops from [tailDetour] on, exit first. */
    val tailIds: List<Long> = emptyList(),
    val tailResolvesViaDns: Boolean = false,
    /** The tags that stand for another profile already. */
    val taken: Set<String> = emptySet(),
) {
    val path: List<Long> get() = hopIds + tailIds
}

/** hopChainOptions (generate.cpp:1310-1319). */
internal class HopChainOptions(
    val prefix: String,
    /** The hops of the path from the first of these on. */
    val path: List<Long>,
    val includeProxy: Boolean = false,
    val link: Boolean = true,
    val startSuffix: Int = 0,
    val markIngress: Boolean = false,
    val warpWrap: Boolean = false,
    /** The last hop's detour, an outbound built outside this chain. */
    val tailDetour: String = "",
    val tailResolvesViaDns: Boolean = false,
    /** The outbound that carries the handshakes of the last hop. */
    val handshakeTag: String = "",
)

/** The top-level keys of a side instance's config that would clash with another Xray instance, lower-cased. */
private val SIDE_INSTANCE_ISOLATED_KEYS = setOf("inbounds", "api", "metrics", "reverse", "env", "geodata")

/** Only what clashes with another instance in this process goes; routing, balancers and observatories stay. */
internal fun isolateXrayConfig(config: JsonObject) {
    for (key in config.keys()) if (key.lowercase() in SIDE_INSTANCE_ISOLATED_KEYS) config.remove(key)
}

/** The endpoint types whose switch (the key) opens a TUN device of their own, as the pinned core's options name it. */
private val SYSTEM_STACK_ENDPOINTS = mapOf(
    "wireguard" to "system", "openvpn-client" to "system", "openvpn-server" to "system", "openconnect" to "system",
    "ikev2-client" to "system", "ikev2-server" to "system", "sstp-client" to "system", "sstp-server" to "system",
    "masque" to "system", "masque-client" to "system", "masque-server" to "system", "tailscale" to "system_interface",
)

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
 * The hop-list machinery of generate_chain.cpp: the sing-box and Xray chain builders, the loopback bridges between the
 * two cores and the built-in WARP hop ([warp], resolved for [WarpHop.PROFILE_ID]).
 */
internal class ChainBuilder(
    private val profiles: ProfileProvider,
    private val ctx: BuildContext,
    private val state: BuildState,
    private val warp: Outbound? = null,
) {
    /** What a bad global fragment setting makes of every TLS hop: no fault of the profile, and the start names it. */
    val fragmentError: String by lazy { OutboundChecks.fragmentSettingsError(ctx) }

    private val buildErrors = HashMap<Long, String>()

    /**
     * Stands in for the desktop's IsValid (generate.cpp:2408-2525): the first error of the Build() / BuildXray() of
     * [hopIds], "" when all of them build.
     */
    fun buildError(hopIds: List<Long>): String =
        hopIds.firstNotNullOfOrNull { id -> buildErrors.getOrPut(id) { buildError(id) }.ifEmpty { null } }.orEmpty()

    private fun buildError(id: Long): String {
        val outbound = profiles.get(id) ?: return ""
        if (outbound.isXrayFullConfig()) {
            val custom = TypeAccess.asCustom(outbound) ?: return "Failed to cast to Custom for Xray full config hop"
            return if (custom.configObject().isEmpty()) "Custom Xray full config is not valid JSON" else ""
        }
        val result = if (outbound.isXray()) outbound.buildXray(ctx) else outbound.buildChecked(ctx)
        return if (result.ok) "" else result.error
    }

    /** Why the profiles that carry the handshakes of [dialedId] stop it from being dialed directly, "" when they do not. */
    fun handshakeError(dialedId: Long): String =
        profiles.handshakeProblem(dialedId) ?: buildError(profiles.handshakeHops(dialedId).orEmpty())

    /** [buildError] of the front and landing proxy of [group], which every profile in it shares. */
    fun groupError(group: ProfileGroup?): String {
        val error = group?.let { buildError(it.wrap(emptyList())) }.orEmpty()
        return if (group == null || error.isEmpty()) "" else vtr(R.string.validation_group_proxy, group.name, error)
    }

    /**
     * [buildChain] with the VPN tunnels that earlier paths go through: copies of a tunnel share its key and shut each
     * other out, so a path that goes on like an earlier one from a tunnel on uses that one.
     */
    fun buildOutboundChain(req: ChainRequest): String {
        val path = req.path
        for (at in req.hopIds.indices) {
            val tunnel = state.tunnels[path.drop(at)] ?: continue
            if (at > 0) return buildChain(req.copy(hopIds = path.take(at), tailDetour = tunnel, tailIds = path.drop(at), tailResolvesViaDns = true))
            if (tunnel in req.taken) continue
            profiles.get(path.first())?.let { state.collectVpnEndpoint(tunnel, it) }
            return tunnel
        }
        return buildChain(req)
    }

    /** buildHandshakeCarrier (generate_chain.cpp): the tag of what carries the handshakes of [dialedId], "" when it sends them itself. */
    private fun buildHandshakeCarrier(dialedId: Long): String {
        val carrier = profiles.handshakeCarrier(dialedId)
        if (carrier <= 0) return ""
        profiles.handshakeProblem(dialedId)?.let {
            state.error = it
            return ""
        }
        return state.handshakeTags.getOrPut(carrier) {
            buildOutboundChain(ChainRequest(profiles.pathOf(carrier), "${Tags.HANDSHAKE_PREFIX}-$carrier"))
        }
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
    private fun buildChain(req: ChainRequest): String {
        val ingressTag = if (req.includeProxy) Tags.PROXY else hopTag(req.prefix, req.startSuffix)

        val outbounds = req.hopIds.map { it to if (it == WarpHop.PROFILE_ID) warp else profiles.get(it) }
        val scan = scanHops(outbounds.map { HopKind.of(it.second) }, tailIntoSing = req.tailDetour.isNotEmpty())
        if (scan.problem != null) {
            state.error = scan.problem.text
            return ingressTag
        }
        val hops = outbounds.mapNotNull { (id, outbound) -> outbound?.let { Hop(id, it) } }

        val last = hops.lastOrNull()
        // Whole, before this chain takes its first bridge: bridges and ingress tags pair up by position.
        val handshakeTag = if (last == null || req.tailDetour.isNotEmpty()) "" else buildHandshakeCarrier(last.id)
        if (state.failed) return ingressTag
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
            val port = state.ports.reserve(1, custom.bridgeHost)[0]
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
            // The main chain's config takes the single Xray slot; any other runs beside it in an instance of its own.
            if (!req.includeProxy) isolateXrayConfig(userXrayConfig)
            val inbounds = JsonArray()
            inbounds.add(bridgeInbound)
            for ((i, item) in userXrayConfig.array("inbounds").withIndex()) if (i != listenerAt) inbounds.add(item)
            userXrayConfig["inbounds"] = inbounds
            if (ctx.xrayUseSystemCA) {
                for (outbound in userXrayConfig.array("outbounds")) if (outbound is JsonObject) useXraySystemCA(outbound)
            }
            if (!req.includeProxy) {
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
        if (scan.singToXray) {
            val port = state.ports.reserve(1)[0]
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
        if (scan.xrayToSing) {
            val port = state.ports.reserve(1)[0]
            if (port <= 0) {
                state.error = "Could not reserve a local port for the Xray -> sing-box bridge"
                return ingressTag
            }
            xrayToSingBridge = BridgeConfig(true, port, LocalPorts.randomAuth(32))
            state.xrayToSingBridges.add(xrayToSingBridge)
        }

        val leadingOpts = HopChainOptions(
            req.prefix, req.path, req.includeProxy, req.link, req.startSuffix, markIngress = false, warpWrap = req.warpWrap,
            tailDetour = if (xrayHops.isEmpty()) req.tailDetour else "", tailResolvesViaDns = req.tailResolvesViaDns,
            handshakeTag = if (xrayHops.isEmpty()) handshakeTag else "",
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
            if (xrayTail) {
                state.singIngressTags.add(req.tailDetour)
                req.tailIds.firstOrNull()?.let(profiles::get)?.let { state.collectVpnEndpoint(req.tailDetour, it) }
            }
        }
        if (tailingSingHops.isNotEmpty()) {
            buildSingboxChain(
                tailingSingHops,
                HopChainOptions(
                    req.prefix, req.path.drop(hops.size - tailingSingHops.size), false, req.link, tailingStartSuffix,
                    markIngress = true, tailDetour = req.tailDetour, tailResolvesViaDns = req.tailResolvesViaDns,
                    handshakeTag = handshakeTag,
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
            if (obj.string("type") in NODE_ENDPOINT_TYPES) {
                if (!state.nodes.add(hop.id)) {
                    state.error = vtr(R.string.validation_node_twice, hop.outbound.displayTypeAndName())
                    return
                }
                addNodeIdentity(obj, hop.id)
            }
            // The core refuses to dial through a direct outbound whose settings are all defaults; naming this one is enough.
            if (obj.string("type") == "direct" && !obj.contains("udp_fragment")) obj["udp_fragment"] = true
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
            if (nextTag.isEmpty() && opts.handshakeTag.isNotEmpty()) obj["handshake_detour"] = opts.handshakeTag
            if (obj.contains("detour")) {
                (hop.outbound as? Tailscale)?.detourTraffic(obj)
                (hop.outbound as? NetBird)?.detourTraffic(obj)
            }
            // A detour gets the server hostname unresolved; endpoints look it up via DNS rules, which end at dns-remote over the proxy.
            val detourResolvesViaDns = if (tail) opts.tailResolvesViaDns
            else nextTag.isNotEmpty() && opts.link && resolvesHostnamesViaDnsRules(hops[idx + 1].outbound)
            if (detourResolvesViaDns && !hop.outbound.isEndpoint() && !obj.contains("domain_resolver")) {
                obj["domain_resolver"] = directDomainResolver(ctx)
            }
            if (hop.outbound.isEndpoint()) {
                state.endpoints.add(obj)
                state.tunnels.putIfAbsent(opts.path.drop(idx), tag)
            } else {
                state.outbounds.add(obj)
            }
        }
    }

    /**
     * One state folder per profile ([NodeState]): it holds the sign-in, and the core refuses a second node on it. The core
     * would name the device after the system, which on Android is always "localhost".
     */
    private fun addNodeIdentity(obj: JsonObject, profileId: Long) {
        obj["state_directory"] = NodeState.folder(obj.string("type"), profileId)
        // Of a custom outbound: other devices of its network could write to any folder of the app.
        obj.remove("taildrop_directory")
        if (obj.string("hostname").isBlank() && ctx.deviceName.isNotEmpty()) obj["hostname"] = ctx.deviceName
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
