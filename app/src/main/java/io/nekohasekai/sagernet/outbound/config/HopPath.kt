package io.nekohasekai.sagernet.outbound.config

import androidx.annotation.StringRes
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.Protocols
import io.nekohasekai.sagernet.outbound.types.AutoSelector
import io.nekohasekai.sagernet.outbound.types.Custom
import io.nekohasekai.sagernet.outbound.types.Dnstt
import io.nekohasekai.sagernet.outbound.types.Masque
import io.nekohasekai.sagernet.outbound.types.Naive
import io.nekohasekai.sagernet.outbound.types.WireGuard
import io.nekohasekai.sagernet.validation.vtr

/** What a build can make of a profile as one hop of a path (HopPath.h). */
enum class HopKind {
    Missing, Unsupported, SingBox, Direct, Xray, SingBoxFullConfig, XrayFullConfig, Chain, AutoSelector;

    companion object {
        fun of(outbound: Outbound?): HopKind = when {
            outbound == null -> Missing
            outbound.invalid -> Unsupported
            outbound.type == "chain" -> Chain
            outbound.type == "autoselector" -> AutoSelector
            outbound.type == "direct" || (outbound as? Custom)?.isDirect() == true -> Direct
            outbound.isXrayFullConfig() -> XrayFullConfig
            TypeAccess.isCustomFullConfig(outbound) -> SingBoxFullConfig
            outbound.isXray() -> Xray
            else -> SingBox
        }
    }
}

enum class HopProblem(@param:StringRes private val textId: Int) {
    Missing(R.string.chain_step_hop_missing),
    Unsupported(R.string.validation_hop_unsupported),
    Chain(R.string.validation_hop_chain),
    AutoSelector(R.string.grp_no_auto_selector),
    TwoAutoSelectors(R.string.validation_chain_selector_twice),
    CustomWithAutoSelector(R.string.validation_chain_selector_custom),
    SingBoxFullConfig(R.string.validation_chain_custom_full_config),
    TwoXrayFullConfigs(R.string.validation_chain_xray_full_configs),
    XrayFullConfigWithXray(R.string.validation_chain_xray_full_config_mixed),
    XrayFullConfigNotLast(R.string.validation_chain_xray_full_config_last),
    TooManySwitches(R.string.validation_chain_transitions),
    DirectNotLast(R.string.validation_chain_direct_last);

    val text: String get() = vtr(textId)
}

/** [switches] between the cores need a local bridge each, the first one into Xray; counted also when there is a [problem]. */
class HopScan(@JvmField val problem: HopProblem?, switches: Int) {
    @JvmField val singToXray = switches > 0
    @JvmField val xrayToSing = switches > 1
}

/** [kinds] in build order, exit first. [tailIntoSing]: the last one dials an outbound of the sing-box core built elsewhere. */
fun scanHops(kinds: List<HopKind>, tailIntoSing: Boolean = false): HopScan {
    var switches = 0
    var inXray = false
    for (kind in kinds) {
        val xray = kind == HopKind.Xray
        if (xray != inXray) switches++
        inXray = xray
    }
    if (tailIntoSing && inXray) switches++
    val fullConfigs = kinds.count { it == HopKind.XrayFullConfig }
    // A full config is reached through a local socks port, and the core refuses a direct outbound that dials through another one.
    fun notLast(kind: HopKind) = kinds.indexOf(kind).let { it >= 0 && (tailIntoSing || it < kinds.lastIndex) }
    val problem = when {
        HopKind.Missing in kinds -> HopProblem.Missing
        HopKind.Unsupported in kinds -> HopProblem.Unsupported
        HopKind.Chain in kinds -> HopProblem.Chain
        HopKind.AutoSelector in kinds -> HopProblem.AutoSelector
        HopKind.SingBoxFullConfig in kinds -> HopProblem.SingBoxFullConfig
        fullConfigs > 1 -> HopProblem.TwoXrayFullConfigs
        fullConfigs > 0 && HopKind.Xray in kinds -> HopProblem.XrayFullConfigWithXray
        notLast(HopKind.XrayFullConfig) -> HopProblem.XrayFullConfigNotLast
        switches > 2 -> HopProblem.TooManySwitches
        notLast(HopKind.Direct) -> HopProblem.DirectNotLast
        else -> null
    }
    return HopScan(problem, switches)
}

/** [scanHops] for a path that may hold one auto selector: the hops on either side of it are built as a path of their own. */
fun pathProblem(kinds: List<HopKind>): HopProblem? {
    val at = kinds.indexOf(HopKind.AutoSelector)
    if (at < 0) return scanHops(kinds).problem
    val upstream = kinds.subList(at + 1, kinds.size)
    return when {
        HopKind.AutoSelector in upstream -> HopProblem.TwoAutoSelectors
        HopKind.SingBoxFullConfig in kinds || HopKind.XrayFullConfig in kinds -> HopProblem.CustomWithAutoSelector
        else -> scanHops(kinds.subList(0, at), tailIntoSing = true).problem ?: scanHops(upstream).problem
    }
}

/** The two places a group adds to the path of its profiles. */
enum class GroupProxy(@param:StringRes private val problemId: Int) {
    Front(R.string.validation_group_front_proxy), Landing(R.string.validation_group_landing_proxy);

    /** Whether a profile of [kind] can hold this place in a group (CanBeGroupProxy). */
    fun takes(kind: HopKind): Boolean =
        scanHops(if (this == Front) listOf(HopKind.SingBox, kind) else listOf(kind, HopKind.SingBox)).problem == null

    fun problem(group: String, proxy: String): String = vtr(problemId, group, proxy)
}

/** Whose fault it is that a profile is not built. */
enum class Fault {
    /** The profile's own. */
    Profile,

    /** The proxies of its group or a global setting. */
    Around,

    /** Nobody's: this kind of profile cannot do it. */
    None,
}

/** Why a profile is not built. */
class Refusal(@JvmField val text: String, @JvmField val fault: Fault = Fault.None)

/** The hops of profile [id] itself, exit first: a stored chain list runs the other way. */
fun ProfileProvider.hopsOf(id: Long): List<Long> {
    val outbound = get(id)
    return if (outbound?.type == "chain") TypeAccess.chainHops(outbound).asReversed() else listOf(id)
}

/** [hopsOf] profile [id] with the landing and front proxy of its group around them. */
fun ProfileProvider.pathOf(id: Long): List<Long> = hopsOf(id).let { groupOf(id)?.wrap(it) ?: it }

private fun ProfileProvider.kindsOf(hopIds: List<Long>): List<HopKind> = hopIds.map { HopKind.of(get(it)) }

/** Why the front or landing proxy of [group] stops every profile in it, null when it does not. */
fun ProfileProvider.groupProxyProblem(group: ProfileGroup): String? {
    for ((proxyId, place) in listOf(group.frontProxyId to GroupProxy.Front, group.landingProxyId to GroupProxy.Landing)) {
        if (proxyId <= 0) continue
        val proxy = get(proxyId) ?: return vtr(R.string.validation_group_proxy_missing, group.name)
        if (!place.takes(HopKind.of(proxy))) return place.problem(group.name, proxy.displayName())
    }
    return null
}

/** Why the path of profile [id] through the front and landing proxy of [group] cannot be built, null when it can. */
fun ProfileProvider.pathProblem(id: Long, group: ProfileGroup? = groupOf(id)): Refusal? {
    val own = hopsOf(id)
    if (own.isEmpty()) return Refusal(vtr(R.string.chain_step_no_hops), Fault.Profile)
    val ownKinds = kindsOf(own)
    pathProblem(ownKinds)?.let { return Refusal(it.text, Fault.Profile) }
    if (group == null) return null
    groupProxyProblem(group)?.let { return Refusal(it, Fault.Around) }
    val path = group.wrap(own)
    val problem = pathProblem(kindsOf(path)) ?: return null
    val name = get(id)?.displayName().orEmpty()
    val dialedDirectly = ownKinds.last() == HopKind.XrayFullConfig || ownKinds.last() == HopKind.Direct
    return Refusal(
        if (path.last() != own.last() && dialedDirectly) vtr(R.string.validation_group_behind_front, name, group.name)
        else vtr(R.string.validation_group_path, name, group.name, problem.text),
        Fault.Around,
    )
}

/**
 * What a start of profile [profileId] dials: its hops, exit first, wrapped in the proxies of [group], one of them maybe
 * an auto [selector]. [group] has no front proxy when the selector's members carry it themselves.
 */
class StartPath(
    @JvmField val profileId: Long, @JvmField val group: ProfileGroup?, @JvmField val hopIds: List<Long>,
    @JvmField val selector: Pair<Long, AutoSelector>?,
) {
    /** What it puts around every member of [selector]. */
    val surround: SelectorSurround
        get() {
            val at = selector?.let { hopIds.indexOf(it.first) } ?: return SelectorSurround()
            return SelectorSurround(hopIds.take(at), hopIds.drop(at + 1))
        }
}

fun ProfileProvider.startPath(profileId: Long): StartPath {
    val own = hopsOf(profileId)
    val dialed = own.lastOrNull()?.let(::get)
    // The members of a selector's own group carry its front themselves, which is how their tests reach them.
    val group = groupOf(profileId)?.let {
        if (dialed is AutoSelector && dialed.drawsOnlyFrom(it.id)) ProfileGroup(it.id, it.landingProxyId, -1, it.name) else it
    }
    val selector = own.firstNotNullOfOrNull { id -> (get(id) as? AutoSelector)?.let { id to it } }
    return StartPath(profileId, group, group?.wrap(own) ?: own, selector)
}

/**
 * vpn_exit_endpoint (mainwindow_view.cpp): the exit of profile [id], maybe the landing proxy of its group, is a VPN
 * endpoint, whose tunnel can be up while a test through it fails.
 */
fun ProfileProvider.exitsThroughVpn(id: Long): Boolean =
    startPath(id).hopIds.firstOrNull()?.let(::get)?.let { Protocols.isVpnEndpoint(it.type) } == true

/**
 * Why a routing rule cannot send traffic to profile [id], null when it can (RouteOutboundProblem): a rule's path has no
 * hop with a config of its own, except an Xray full config that is all of the path, and no selector but profile [id].
 */
fun ProfileProvider.routeOutboundProblem(id: Long): Refusal? {
    fun refuse(@StringRes text: Int, vararg args: Any) = Refusal(vtr(text, *args), Fault.Profile)
    val outbound = get(id) ?: return refuse(R.string.validation_route_outbound_missing)
    val name = outbound.displayName()
    val kind = HopKind.of(outbound)
    val own = kindsOf(hopsOf(id))
    fun shared(kinds: List<HopKind>) = kinds.all { it == HopKind.SingBox || it == HopKind.Direct || it == HopKind.Xray }
    when {
        kind == HopKind.Unsupported -> return refuse(R.string.validation_hop_unsupported)
        kind == HopKind.SingBoxFullConfig -> return refuse(R.string.validation_route_outbound_unroutable, name)
        kind == HopKind.AutoSelector -> Unit
        own.isEmpty() -> return refuse(R.string.validation_route_outbound_chain_empty, name)
        HopKind.AutoSelector in own -> return refuse(R.string.validation_route_outbound_chain_selector, name)
        kind == HopKind.Chain && !shared(own) -> return refuse(R.string.validation_route_outbound_chain_hop, name)
    }
    val group = groupOf(id)
    if (group != null && (group.landingProxyId > 0 || group.frontProxyId > 0)) {
        if (kind == HopKind.XrayFullConfig) {
            return Refusal(vtr(R.string.validation_route_outbound_xray_full_config_group))
        }
        // No full config runs for a rule's proxies: it would take over the shared Xray config.
        if (!shared(kindsOf(group.wrap(emptyList())))) {
            return Refusal(vtr(R.string.validation_route_outbound_group_proxy, name, group.name), Fault.Around)
        }
    }
    return pathProblem(id, if (kind == HopKind.AutoSelector) startPath(id).group else group)
}

/** CanBeAuxEndpoint (generate_plan.cpp): a routing profile can start profile [id] as an endpoint, a VPN or a chain that ends in one. */
fun ProfileProvider.canBeRouteEndpoint(id: Long): Boolean =
    hopsOf(id).firstOrNull()?.let(::get)?.let { Protocols.isVpnEndpoint(it.type) } == true

/** AuxEndpointInnerHops (generate_plan.cpp): the VPN hops of the endpoint chain [id] besides its exit, which rules can name too. */
fun ProfileProvider.routeEndpointInnerHops(id: Long): List<Long> {
    if (!canBeRouteEndpoint(id)) return emptyList()
    return hopsOf(id).drop(1).filter { hop -> get(hop)?.let { Protocols.isVpnEndpoint(it.type) } == true }
}

/** The core's endpoints that sign in to a network as a device of it. */
internal val NODE_ENDPOINT_TYPES = setOf("tailscale", "netbird")

/** Whether one of [hopIds], or of what carries their handshakes, signs in as a device, which only a started profile may do. */
fun ProfileProvider.runsNode(hopIds: List<Long>): Boolean =
    (hopIds + hopIds.lastOrNull()?.let(::handshakeHops).orEmpty()).mapNotNull(::get).any { hop ->
        val type = if (hop is Custom && hop.subtype == Custom.CUSTOM_OUTBOUND) hop.configObject().string("type") else hop.type
        type in NODE_ENDPOINT_TYPES
    }

/** The profile that carries the handshakes of profile [id] while it is dialed directly, -1 when it sends them itself (HandshakeCarrier). */
fun ProfileProvider.handshakeCarrier(id: Long): Long {
    val carrier = handshakeVia(id)
    if (carrier <= 0) return -1L
    val outbound = get(id)
    // HTTP/2 runs over TCP, which cannot move to another path.
    val movable = outbound is WireGuard || (outbound is Masque && outbound.http_version != 2)
    return if (movable) carrier else -1L
}

/** The hops that carry the handshakes of profile [id], and those that carry theirs; null when they lead back to one of them. */
fun ProfileProvider.handshakeHops(id: Long): List<Long>? {
    val hops = ArrayList<Long>()
    val seen = HashSet<Long>()
    var dialed = id
    while (true) {
        seen.add(dialed)
        val carrier = handshakeCarrier(dialed)
        if (carrier <= 0 || get(carrier) == null) return hops
        val path = pathOf(carrier)
        if (path.any { it in seen }) return null
        hops += path
        dialed = path.lastOrNull() ?: return hops
    }
}

private fun carriesUdp(outbound: Outbound): Boolean = when (outbound) {
    is Naive -> outbound.uot
    is Dnstt -> when (outbound.backend) {
        "socks" -> outbound.socks_udp_over_tcp
        "shadowsocks" -> outbound.ss_udp_over_tcp
        else -> false
    }
    else -> outbound.type !in TCP_ONLY_TYPES
}

/** The others are bare transports: they only reach the server behind them (hopPathCarriesTcp). */
private fun carriesTcp(outbound: Outbound): Boolean =
    if (outbound is Dnstt) outbound.backend.isNotEmpty() else outbound.type != "shadowtls"

private val TCP_ONLY_TYPES = setOf("masterdns", "shadowtls", "ssh")

/** Types that cannot carry the handshakes of a [masque] or else a WireGuard profile, whatever their settings. */
fun noHandshakeCarrierTypes(masque: Boolean): Set<String> =
    if (masque) setOf("direct", "shadowtls") else TCP_ONLY_TYPES + "direct"

/** Why the handshakes of profile [id] cannot be carried, null when they can or need not be (HandshakeProblem). */
fun ProfileProvider.handshakeProblem(id: Long): String? {
    val carrierId = handshakeCarrier(id)
    if (carrierId <= 0) return null
    val name = get(id)?.displayName().orEmpty()
    val carrier = get(carrierId) ?: return vtr(R.string.validation_handshake_missing, name)
    fun refuse(@StringRes text: Int) = vtr(text, carrier.displayName(), name)
    if (handshakeHops(id) == null) return refuse(R.string.validation_handshake_loop)
    val kind = HopKind.of(carrier)
    val path = pathOf(carrierId)
    val exit = path.firstOrNull()?.let(::get)
    if (kind == HopKind.Direct || kind == HopKind.AutoSelector || routeOutboundProblem(carrierId) != null ||
        exit?.let(::carriesTcp) == false
    ) {
        return refuse(R.string.validation_handshake_unusable)
    }
    // The core takes a MASQUE handshake through TCP when UDP does not work.
    if (get(id) !is Masque && exit?.let(::carriesUdp) == false) return refuse(R.string.validation_handshake_no_udp)
    return handshakeProblem(path.last())
}
