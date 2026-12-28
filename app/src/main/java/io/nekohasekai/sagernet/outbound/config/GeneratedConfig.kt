package io.nekohasekai.sagernet.outbound.config

/**
 * BuildConfigResult / BuildTestConfigResult (include/configs/generate.h:35-63) as the service layer consumes them:
 * every JSON document is compact, key-sorted text.
 *
 * - [coreConfig]: the sing-box config.
 * - [xrayConfig]: the Xray config when one is needed (generated, or the wrapped custom xrayfullconfig of a started
 *   profile), else null. [needXray] is `isXrayNeeded`.
 * - [xrayDnsStrategy]: `xray_outbound_dns_strategy` ([io.nekohasekai.sagernet.outbound.BuildContext.xrayOutboundDomainStrategy])
 *   when any Xray instance runs, else "".
 * - [xrayFullConfigs]: opaque custom Xray full configs, one instance each: test candidates, or the members of a
 *   started auto-selector and the route rule outbounds.
 * - [outboundTags] / [tagToProfileId]: the ingress tag of every built test candidate and its profile id
 *   (test builds only).
 * - [fullConfigs]: custom `fullconfig` test candidates passed through with their `inbounds` emptied, by profile id.
 * - [skipped]: test candidates that were not built, with the reason.
 * - [tunIPv4Cidr]: the tun address of the started config (generated tun inbound or the custom full config's).
 * - [error]: null on success.
 * - [involvedProfileIds]: every profile a started config was built from (the started profile, chain hops, the
 *   group's landing / front proxy, auto-selector members, route outbounds and endpoints and their hops), so an edit to any of
 *   them can prompt a restart (`involvedProfiles`, generate.h:48-49); empty for test builds and failures.
 * - [autoSelector]: what a started auto-selector was built with (`autoSelectors`, generate.h:27-31, 45), else null;
 *   [ruleSelectors]: the same of those that only routing rules use, where one without members blocks their traffic.
 */
class GeneratedConfig(
    @JvmField val coreConfig: String,
    @JvmField val xrayConfig: String?,
    @JvmField val needXray: Boolean,
    @JvmField val xrayDnsStrategy: String,
    @JvmField val xrayFullConfigs: List<String>,
    @JvmField val tagToProfileId: Map<String, Long>,
    @JvmField val fullConfigs: Map<Long, String>,
    @JvmField val skipped: Map<Long, Refusal>,
    @JvmField val tunIPv4Cidr: String?,
    @JvmField val error: String?,
    @JvmField val involvedProfileIds: Set<Long> = emptySet(),
    @JvmField val autoSelector: AutoSelectorBuild? = null,
    @JvmField val ruleSelectors: List<AutoSelectorBuild> = emptyList(),
    /** One per route.rules entry of a started config (`routeRuleOrigins`, generate.h); empty for a custom full config and test builds. */
    @JvmField val routeRuleOrigins: List<RouteRuleOrigin> = emptyList(),
    /** Outbound tag -> the display name of the profile it stands for (`outboundNames`, generate.h); started configs only. */
    @JvmField val outboundNames: Map<String, String> = emptyMap(),
    /**
     * `chainGroups` (generate.h): the outbound tags the core counts a started config's proxied bytes under -> every
     * profile the bytes pass through, a chain around them and the selector of a member included.
     */
    @JvmField val trafficProfiles: Map<String, Set<Long>> = emptyMap(),
    /** Those of [trafficProfiles] whose bytes another one counts as well: a tunnel that their Xray hops dial through. */
    @JvmField val carriedTags: Set<String> = emptySet(),
    /** What the root helper captures for a started config of Root mode without an interface (TPROXY), else null. */
    @JvmField val rootTproxy: RootTproxyCapture? = null,
) {
    val ok: Boolean get() = error == null

    /** The started profile's first. */
    val allSelectors: List<AutoSelectorBuild> get() = listOfNotNull(autoSelector) + ruleSelectors

    val outboundTags: List<String> get() = tagToProfileId.keys.toList()

    companion object {
        @JvmStatic
        fun failure(error: String): GeneratedConfig = GeneratedConfig(
            coreConfig = "",
            xrayConfig = null,
            needXray = false,
            xrayDnsStrategy = "",
            xrayFullConfigs = emptyList(),
            tagToProfileId = emptyMap(),
            fullConfigs = emptyMap(),
            skipped = emptyMap(),
            tunIPv4Cidr = null,
            error = error,
        )
    }
}

/**
 * AutoSelectorBuildInfo (generate.h:27-31) of a started auto-selector, plus what the runtime needs around it: the
 * core status names members by [members] tags, and pinning maps a profile id back to its tag.
 */
class AutoSelectorBuild(
    /**
     * The core `auto-selector` outbound: `proxy`, or `warp-bypass` under WARP; as the hop of a chain with hops below
     * it, `auto-selector`; for a routing rule `route-<n>`.
     */
    @JvmField val groupTag: String,
    /** The auto-selector profile: the started one, the selector hop of the started chain, or a rule's outbound. */
    @JvmField val selectorId: Long,
    /** Member ingress tag -> member profile id, in pool order: [memberIds] without those that are the tunnel of an earlier one. */
    @JvmField val members: Map<String, Long>,
    /** The plan's build minus [rejected]. */
    @JvmField val memberIds: List<Long>,
    /** Members of the plan's build left out because the structural or the core check refused them, with the reason. */
    @JvmField val rejected: Map<Long, String>,
    /** Members left out of the plan because the others already run through them. */
    @JvmField val carriers: List<Long>,
    /** interval_sec after Normalize(), for the lazy Xray idle window. */
    @JvmField val intervalSec: Int,
    /**
     * Priority strategy only: the label of each tier as the core numbers them (a member's `priority`), the last one
     * naming the members that match no tier; taken from the selector at build time.
     */
    @JvmField val tierLabels: List<String> = emptyList(),
    /** Members dial through the chain hops in front of the selector (the group's `upstream`). */
    @JvmField val upstream: Boolean = false,
    /** Only routing rules use it: the core keeps up with a part of the members at a time and rests while it is unused. */
    @JvmField val forRule: Boolean = false,
) {
    /** What each member's settings were in the rows the config was built from (StoredProfiles.pathKey). */
    @JvmField var memberKeys: Map<Long, String> = emptyMap()

    /** The member tag of a profile id, null when it is not built. */
    fun tagOf(profileId: Long): String? = members.entries.firstOrNull { it.value == profileId }?.key
}

/**
 * ChainStepProbe (generate.h): [hop] indexes the chain editor's top-first hop list, the list's size standing for the
 * group's landing proxy; [alone] dials it by itself rather than through every hop above it.
 */
class ChainStepProbe(@JvmField val hop: Int, @JvmField val alone: Boolean)

/**
 * ChainStepTestBuild (generate.h) of [ConfigGenerator.buildChainStepTest]: [build] is the test box of the probes,
 * [tagToProbe] its ingress tags, [vpnEndpointTags] the probes exiting through a VPN endpoint (their
 * tunnel coming up is a Connect OK). [invalidHops] failed IsValid and were not probed; [error] is empty on success.
 */
class ChainStepBuild(
    @JvmField val error: String = "",
    @JvmField val build: GeneratedConfig? = null,
    @JvmField val tagToProbe: Map<String, ChainStepProbe> = emptyMap(),
    @JvmField val invalidHops: Set<Int> = emptySet(),
    @JvmField val vpnEndpointTags: List<String> = emptyList(),
    @JvmField val hasLanding: Boolean = false,
)
