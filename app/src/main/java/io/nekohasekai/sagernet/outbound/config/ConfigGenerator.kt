package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.OutboundChecks
import io.nekohasekai.sagernet.outbound.OutboundFactory
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_METHODS
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.types.AutoSelector
import io.nekohasekai.sagernet.outbound.types.Chain
import io.nekohasekai.sagernet.route.OutboundIds
import io.nekohasekai.sagernet.route.RouteDns
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.route.RuleSets
import io.nekohasekai.sagernet.route.RuleType
import io.nekohasekai.sagernet.validation.Empty
import io.nekohasekai.sagernet.validation.Family
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.vtr

/**
 * The desktop's config generator (src/configs/generate.cpp) for the Android app: [build] is BuildSingBoxConfig
 * (:2319-2395) for one selected profile under the route profile of [routing], [buildTest] is BuildTestConfig
 * (:2544-2693) for a batch of URL-test candidates. Sections are emitted in the desktop's order and serialised
 * compact with sorted keys, so a config matches the desktop's byte for byte wherever the inputs match.
 *
 * Not generated on Android (desktop-only or out of scope): raw route profiles, the `hijack` / `hijack-dns`
 * inbounds, route_exclude_address_set, TLS spoof, extra cores, auxiliary VPN endpoints, the L3 bridge and
 * Tailscale profiles.
 */
class ConfigGenerator @JvmOverloads constructor(
    private val profiles: ProfileProvider,
    private val settings: GeneratorSettings,
    private val buildContext: BuildContext = BuildContext.DEFAULT,
    private val routing: RoutingInput = RoutingInput.DEFAULT,
    /** Unix seconds: result freshness and warm-health ages of auto-selector members. */
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) {

    /**
     * The config for the started profile [profileId]; [landingProxyId] becomes the exit and [frontProxyId] the
     * entry of the main chain when > 0 (the landing / front proxy of its group [groupId], generate.cpp:1815-1832). An
     * auto-selector also builds each member with the landing / front proxy of the tracked group it came from, the one
     * its plan checked it against. The bridge ports go to [ports], which the box running the config closes; without one
     * they are leased for the build only. [groupName] names the group when its landing / front proxy is gone.
     */
    @JvmOverloads
    fun build(
        profileId: Long, landingProxyId: Long = -1, frontProxyId: Long = -1, ports: PortLease? = null, groupName: String = "",
        groupId: Long = -1,
    ): GeneratedConfig {
        val lease = ports ?: PortLease()
        try {
            return buildLeased(profileId, landingProxyId, frontProxyId, lease, groupName, groupId)
        } finally {
            if (ports == null) lease.close()
        }
    }

    private fun buildLeased(
        profileId: Long, landingProxyId: Long, frontProxyId: Long, ports: PortLease, groupName: String, groupId: Long,
    ): GeneratedConfig {
        val reads = RecordingProfiles(profiles)
        val profile = reads.get(profileId) ?: return GeneratedConfig.failure("Profile $profileId does not exist")
        if (profile.invalid) return GeneratedConfig.failure("Profile $profileId has a type this build cannot use: ${profile.type}")
        // A custom full config is the whole core config (:2320-2350), never wrapped in WARP.
        val custom = TypeAccess.asCustom(profile)
        if (custom != null && custom.isFullConfig()) {
            val core = custom.build(buildContext).json
            if (core.isEmpty()) return GeneratedConfig.failure("Custom full config is not a valid JSON object")
            return GeneratedConfig(
                coreConfig = core.toCompact(),
                xrayConfig = null,
                needXray = false,
                xrayDnsStrategy = "",
                xrayFullConfigs = emptyList(),
                outboundTags = emptyList(),
                tagToProfileId = emptyMap(),
                fullConfigs = emptyMap(),
                skipped = emptyMap(),
                tunIPv4Cidr = tunIPv4CidrOf(core),
                error = null,
                involvedProfileIds = reads.ids,
            )
        }
        val route = routing.profile?.let(::routeProfileForBuild)
            ?: return GeneratedConfig.failure("Routing profile does not exist, try resetting the route profile in Routing Settings")

        val state = BuildState(forTest = false, ports)
        val chains = ChainBuilder(reads, buildContext, state, ExitHop.outbound(settings))
        // One plan serves the Xray decision and the build (the desktop plans twice, :446-452 and :1631): the started
        // selector's, or that of a chain's selector hop.
        val selectorHop = if (profile.type == "chain") chains.selectorHop(profile) else null
        val plan = when {
            profile is AutoSelector -> AutoSelectorPlanner(routing.selectors, clock).plan(profileId, profile)
            selectorHop != null -> AutoSelectorPlanner(routing.selectors, clock).plan(selectorHop.first, selectorHop.second)
            else -> null
        }
        val landing = landingProxyId
        val front = frontProxyId

        calculatePrerequisites(state, chains, reads, profile, route, landing, front, plan)
        if (state.failed) return GeneratedConfig.failure(state.error)

        buildLogSection(state)
        buildNtpSection(state)
        buildCertificateSection(state)
        buildInboundSection(state)
        val origin = HopOrigin(profile, listOf(ChainGroup(groupName, landing, front)))
        buildOutboundsSection(state, chains, reads, profile, profileId, groupId, landing, front, plan, selectorHop, origin)
        if (state.failed) return GeneratedConfig.failure(state.error)
        buildDnsSection(state, useDnsObj = true)
        buildRouteSection(state, route)
        if (state.failed) return GeneratedConfig.failure(state.error)
        buildExperimentalSection(state)
        buildServicesSection(state)
        buildXrayConfig(state)
        if (state.failed) return GeneratedConfig.failure(state.error)

        val anyXray = state.isXrayNeeded || state.xrayFullConfigs.isNotEmpty()
        return GeneratedConfig(
            coreConfig = state.coreConfig.toCompact(),
            xrayConfig = if (state.isXrayNeeded) state.xrayConfig.toCompact() else null,
            needXray = state.isXrayNeeded,
            xrayDnsStrategy = if (anyXray) buildContext.xrayOutboundDomainStrategy() else "",
            xrayFullConfigs = ArrayList(state.xrayFullConfigs),
            outboundTags = emptyList(),
            tagToProfileId = emptyMap(),
            fullConfigs = emptyMap(),
            skipped = emptyMap(),
            tunIPv4Cidr = state.tunIPv4Cidr,
            error = null,
            involvedProfileIds = reads.ids,
            autoSelector = state.autoSelector,
            routeRuleOrigins = ArrayList(state.routeRuleOrigins),
            outboundNames = outboundNames(state, profile),
            rootTproxy = if (settings.tproxyRoot) rootTproxyCapture(state) else null,
        )
    }

    /**
     * outboundNames (generate.cpp): the tags a route decision can name, by the profile behind them. Read through the
     * unrecorded [profiles], so naming adds nothing to involvedProfileIds.
     */
    private fun outboundNames(state: BuildState, profile: Outbound): Map<String, String> {
        val names = LinkedHashMap<String, String>()
        state.autoSelector?.members?.forEach { (tag, id) -> profiles.get(id)?.let { names[tag] = it.displayName() } }
        val exitWraps = ExitHop.wraps(settings)
        names[if (exitWraps) Tags.WARP_BYPASS else Tags.PROXY] = profile.displayName()
        if (exitWraps) names[Tags.PROXY] = ExitHop.name(settings)
        for ((id, tag) in state.prerequisites.outboundMap) {
            if (id < 0) continue
            profiles.get(id)?.let { names[tag] = it.displayName() }
        }
        return names
    }

    /**
     * The profile the build works on: a copy (the desktop copies it too, :1964) without its disabled rules, which the
     * desktop skips in every rule walk (23b5bfcb), and with the Linux-only `bypass` action turned into `route` to the
     * same outbound (D12), so it also feeds the DNS and tun lists like any route rule.
     */
    private fun routeProfileForBuild(profile: RouteProfile): RouteProfile = profile.copy().also { copy ->
        copy.rules.removeAll { it.disabled }
        for (rule in copy.rules) if (rule.action == "bypass") rule.action = "route"
    }

    /**
     * calculatePrerequisites (:542-745) minus auxiliary endpoints, the DNS-server hijack and extra cores: the exit
     * check, the Xray decision, the route outbounds, the rule-sets, the DNS site lists and the tun exclusions.
     */
    private fun calculatePrerequisites(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, profile: Outbound, route: RouteProfile,
        landingProxyId: Long, frontProxyId: Long, plan: AutoSelectorPlan?,
    ) {
        val pre = state.prerequisites
        val exitRefusal = ExitHop.error(settings)
        if (exitRefusal.isNotEmpty()) {
            state.error = exitRefusal
            return
        }
        pre.outboundMap[OutboundIds.PROXY] = Tags.PROXY
        pre.outboundMap[OutboundIds.DIRECT] = Tags.DIRECT
        pre.outboundMap[OutboundIds.WARP_BYPASS] = if (ExitHop.wraps(settings)) Tags.WARP_BYPASS else Tags.PROXY
        state.proxyUsesXray = chains.proxyPathUsesXray(profile, plan?.build ?: emptyList())

        // Route outbounds (:580-618), each profile once (D12): a chain takes as many suffixes as it has hops.
        var suffix = 0
        for (id in route.usedOutboundIds()) {
            if (id < 0) continue
            val needed = reads.get(id)
            if (needed == null) {
                state.error = "The routing profile is referencing outbounds that no longer exist, consider revising your settings"
                return
            }
            if (needed.isExtraCore() || TypeAccess.isCustomFullConfig(needed)) {
                state.error = "Outbounds used in routing profile cannot use an extra core or be a custom full config"
                return
            }
            // The editor no longer offers selectors, but older and imported rules may still name one.
            if (needed.type == "autoselector") {
                state.error = vtr(R.string.validation_route_outbound_selector)
                return
            }
            val hopIds = ArrayList<Long>()
            if (needed.type == "chain") {
                val hops = TypeAccess.chainHops(needed)
                if (hops.isEmpty()) {
                    state.error = "Chain outbound in routing profile is empty or corrupted"
                    return
                }
                for (hopId in hops) {
                    val hop = reads.get(hopId)
                    if (hop == null) {
                        state.error = "Chain outbound in routing profile contains a missing profile"
                        return
                    }
                    if (hop.isExtraCore() || TypeAccess.isCustomFullConfig(hop) || hop.isXrayFullConfig() || hop.type == "chain") {
                        state.error = "Chain hops in routing profile cannot use an extra core, a custom full config, or be of type chain"
                        return
                    }
                    if (hop.type == "autoselector") {
                        state.error = vtr(R.string.route_outbound_chain_selector, needed.displayTypeAndName())
                        return
                    }
                    if (chains.usesXrayCore(hop)) state.proxyUsesXray = true
                }
                hopIds.addAll(hops.asReversed())
            } else {
                if (chains.usesXrayCore(needed)) state.proxyUsesXray = true
                hopIds.add(id)
            }
            // Wrapped in its own group's landing / front, as when the profile is started on its own (a1d1229c).
            val group = reads.groupOf(id)
            if (group != null) {
                if (needed.isXrayFullConfig() && (group.landingProxyId > 0 || group.frontProxyId > 0)) {
                    state.error = vtr(R.string.validation_route_outbound_xray_full_config_group)
                    return
                }
                for (proxyId in listOf(group.landingProxyId, group.frontProxyId)) {
                    val proxy = (if (proxyId > 0) reads.get(proxyId) else null) ?: continue
                    // No extra core starts for a route chain, and a full config would take over the shared Xray config.
                    if (proxy.isExtraCore() || TypeAccess.isCustomFullConfig(proxy) || proxy.isXrayFullConfig()) {
                        state.error = "Group \"${group.name}\" has a front or landing proxy that uses an extra core or is a full config, so its profiles cannot be routing rule outbounds"
                        return
                    }
                    if (chains.usesXrayCore(proxy)) state.proxyUsesXray = true
                }
                if (group.landingProxyId > 0) hopIds.add(0, group.landingProxyId)
                if (group.frontProxyId > 0) hopIds.add(group.frontProxyId)
            }
            pre.outboundMap[id] = hopTag(Tags.ROUTE_CHAIN_PREFIX, suffix)
            pre.routeOutboundGroups.add(
                RouteOutboundGroup(hopIds, group?.let { ChainGroup(it.name, it.landingProxyId, it.frontProxyId) }, needed.isXrayFullConfig()),
            )
            suffix += hopIds.size
        }

        collectRuleSets(state, route)
        if (state.failed) return

        if (settings.enableDnsRouting) {
            for (entry in route.routedSites()) {
                val last = pre.dnsSites.lastOrNull()
                val target = if (last != null && last.direct == entry.direct && last.conditions == entry.conditions) last
                else DnsSites(entry.direct, entry.conditions).also { pre.dnsSites.add(it) }
                parseDomainSelectors(entry.sites, target.selectors)
            }
            // A deferred start leaves rule-sets out of the DNS rules, so the direct server would get their proxied names.
            pre.dnsAutoDirect = route.proxiesOnlyListedSites() &&
                !(settings.deferRuleSets && pre.dnsSites.any { !it.direct && it.selectors.ruleSets.isNotEmpty() })
        }

        for (id in groupProxyIds(landingProxyId, frontProxyId, plan)) {
            if (id <= 0) continue
            val groupProxy = reads.get(id) ?: continue
            if (chains.usesXrayCore(groupProxy)) state.proxyUsesXray = true
        }

        parseSelectorList(route.directIps()) { prefix, value -> if (prefix == "ip:") pre.directIpCidrs.add(value) }

        if (settings.bypassLan) {
            // sing-tun keeps an excluded range out of the tun entirely, so a rule aimed at one would never fire (#1741).
            val hijacked = route.hijackedIps(settings.privateRanges)
            for (saved in settings.privateRanges) {
                if (saved.isBlank()) continue
                val range = DnsServers.routeExcludePrefix(saved)
                if (range.isEmpty()) {
                    if (settings.vpnMode && !state.forTest) Logs.w("Skipped the Tun private range \"${saved.trim()}\": it is not a valid IP address or CIDR.")
                    continue
                }
                if (hijacked.none { Cidrs.overlap(range, it) }) pre.bypassedPrivateRanges.add(range)
            }
        }
    }

    /**
     * Root mode without an interface (TPROXY) has no tun inbound to carry what the root helper captures: the per-app
     * lists, IPv6, and the tun's route_exclude_address minus the tun's own subnets.
     */
    private fun rootTproxyCapture(state: BuildState): RootTproxyCapture {
        val packages = perAppList()
        return RootTproxyCapture(
            includePackages = if (settings.perAppBypass) emptyList() else packages,
            excludePackages = if (settings.perAppBypass) packages else emptyList(),
            bypass = routeExcludeAddresses(state, tunSubnets = false),
            ipv6 = settings.ipv6Enabled,
        )
    }

    /**
     * The landing / front proxies the main path dials: the given pair and, with an auto-selector started or as a chain
     * hop, those of the groups its built members came from, each once.
     */
    private fun groupProxyIds(landingProxyId: Long, frontProxyId: Long, plan: AutoSelectorPlan?): Collection<Long> {
        val ids = linkedSetOf(frontProxyId, landingProxyId)
        if (plan == null) return ids
        for (id in plan.build) {
            val group = plan.groupOf(id) ?: continue
            ids.add(group.frontProxyId)
            ids.add(group.landingProxyId)
        }
        return ids
    }

    /**
     * get_used_rule_sets resolved the way buildRuleSetArray does (:1916-1936): a .srs/.json URL downloads verbatim under
     * its hashed tag, a srslist name through the ruleset_mirror. Entries are trimmed and deduplicated by tag (the core
     * refuses a repeated tag), and an unknown name fails here instead of at core start (D12).
     */
    private fun collectRuleSets(state: BuildState, route: RouteProfile) {
        val sets = state.prerequisites.ruleSets
        val stored = storedRules()
        for ((index, rule) in route.rules.withIndex()) {
            if (rule.type == RuleType.ENDPOINT_PREFERRED_BY.id) continue
            for (raw in rule.rule_set) {
                val entry = QtStrings.trimmed(raw)
                if (entry.isEmpty()) continue
                val tag = RuleSets.tagFor(entry)
                if (sets.containsKey(tag)) continue
                if (RuleSets.isUrl(entry)) {
                    sets[tag] = entry
                    continue
                }
                val listed = if (entry == RuleSets.ADBLOCK_TAG) RuleSets.ADBLOCK_URL else routing.catalog.urlOf(entry)
                if (listed == null) {
                    val ruleName = ruleLabel(rule, stored.getOrNull(index)?.index ?: index)
                    state.error = "Unknown rule-set \"$entry\" in rule \"$ruleName\" of routing profile \"${route.name}\""
                    return
                }
                sets[tag] = RuleSets.mirrorLink(listed, settings.rulesetMirror)
            }
        }
    }

    /** The stored rules behind the build copy's, index for index: the copy only leaves out the disabled ones. */
    private fun storedRules(): List<IndexedValue<RouteRule>> = routing.profile?.rules?.withIndex()?.filter { !it.value.disabled }.orEmpty()

    /** RuleLabel (RouteProfile.cpp): a rule's name in messages, else "#" and its 1-based place in the stored profile. */
    private fun ruleLabel(rule: RouteRule, storedIndex: Int): String =
        if (QtStrings.trimmed(rule.name).isEmpty()) "#${storedIndex + 1}" else rule.name

    private fun parseDomainSelectors(items: List<String>, sink: DomainSelectors) = parseSelectorList(items) { prefix, value ->
        when (prefix) {
            "ruleset:" -> sink.ruleSets.add(value)
            "domain:" -> sink.domains.add(value)
            "suffix:" -> sink.suffixes.add(value)
            "keyword:" -> sink.keywords.add(value)
            "regex:" -> sink.regexes.add(value)
        }
    }

    /** parseSelectorList (:116-134): the first prefix a trimmed item starts with takes the trimmed rest, if any. */
    private fun parseSelectorList(items: List<String>, sink: (prefix: String, value: String) -> Unit) {
        for (raw in items) {
            val item = raw.trim()
            val prefix = SELECTOR_PREFIXES.firstOrNull { item.startsWith(it) } ?: continue
            val value = item.substring(prefix.length).trim()
            if (value.isNotEmpty()) sink(prefix, value)
        }
    }

    /**
     * One test box for every candidate at once (BuildTestConfig, :2544-2693): a candidate is a chain under the
     * prefix `proxy-<profile id>` whose ingress tag `proxy-<profile id>-0` is reported in
     * [GeneratedConfig.outboundTags]. The desktop numbers candidates per build instead; ids keep the tags of builds
     * that test at once (a failed probe's halves) apart, as the core's result buffers are process-wide. There is no
     * `proxy` tag, no inbounds except the Xray -> sing-box bridges, no experimental or services section, and the
     * DNS falls through to dns-direct. Xray candidates share one Xray config; custom Xray full configs each get
     * their own instance ([GeneratedConfig.xrayFullConfigs]). The bridge ports go to [ports] as in [build].
     */
    @JvmOverloads
    fun buildTest(candidates: List<TestCandidate>, ports: PortLease? = null): GeneratedConfig {
        val lease = ports ?: PortLease()
        try {
            return buildTestLeased(candidates, lease)
        } finally {
            if (ports == null) lease.close()
        }
    }

    /**
     * The scan probe box of BuildScanTestConfig (generate_test.cpp): candidates built under `scan-<n>` without the
     * candidate check, since the scan validated its base once; a failed build fails the whole box. Group hops come only
     * from [ProfileProvider.groupOf], which the scan's synthetic clones do not have.
     */
    @JvmOverloads
    fun buildScanTest(candidates: List<TestCandidate>, ports: PortLease? = null): GeneratedConfig {
        val lease = ports ?: PortLease()
        try {
            return buildTestLeased(candidates, lease, TestBuildOptions(chainPrefix = "scan", validate = false))
        } finally {
            if (ports == null) lease.close()
        }
    }

    /**
     * BuildChainStepTestConfig (generate.cpp): the chain editor's unsaved [hops], top first, as synthetic chains behind
     * the group's [frontProxyId]: hop i alone (from the second hop on) and hops 0..i in sequence, then the group's
     * [landingProxyId] alone and after every hop. They take ids from -2000000 down and are built under `step-<n>`
     * without the candidate check or the group hops; a hop that fails IsValid is not probed and ends the sequence.
     */
    @JvmOverloads
    fun buildChainStepTest(hops: List<Long>, landingProxyId: Long, frontProxyId: Long, ports: PortLease? = null): ChainStepBuild {
        if (hops.isEmpty()) return ChainStepBuild(error = vtr(R.string.chain_step_no_hops))
        val front = frontProxyId.takeIf { it > 0 } ?: -1L
        val landing = landingProxyId.takeIf { it > 0 } ?: -1L
        val involved = ArrayList(hops)
        if (front > 0) involved.add(front)
        if (landing > 0) involved.add(landing)
        for (id in involved) {
            val hop = profiles.get(id) ?: return ChainStepBuild(
                error = vtr(if (id == front || id == landing) R.string.chain_step_group_proxy_missing else R.string.chain_step_hop_missing),
            )
            if (hop.isExtraCore() || hop.isXrayFullConfig()) return ChainStepBuild(error = vtr(R.string.chain_step_untestable))
            if (hop.type == "autoselector") return ChainStepBuild(error = vtr(R.string.chain_step_selector))
        }
        val lease = ports ?: PortLease()
        try {
            val checker = ChainBuilder(profiles, buildContext.copy(buildingTestConfig = true), BuildState(forTest = true, lease))
            val rejected = rejectedMembers(checker, profiles, involved.distinct())
            for ((id, reason) in rejected) Logs.w("Invalid ent ${profiles.get(id)?.name.orEmpty()}: $reason")
            if (front in rejected || landing in rejected) return ChainStepBuild(error = vtr(R.string.chain_step_group_proxy_invalid))
            val invalidHops = hops.indices.filterTo(LinkedHashSet<Int>()) { hops[it] in rejected }
            val hasLanding = landing > 0

            val overrides = HashMap<Long, Outbound>()
            val probes = HashMap<Long, ChainStepProbe>()
            val exitTypes = HashMap<Long, String>()
            val candidates = ArrayList<TestCandidate>()
            var nextId = CHAIN_STEP_SYNTHETIC_ID_BASE
            fun addProbe(topFirst: List<Long>, probe: ChainStepProbe) {
                val chain = Chain()
                if (front > 0) chain.list.add(front)
                chain.list.addAll(topFirst)
                val id = nextId--
                overrides[id] = chain
                probes[id] = probe
                exitTypes[id] = profiles.get(topFirst.last())?.type.orEmpty()
                candidates.add(TestCandidate(id))
            }
            var pathValid = true
            for (i in hops.indices) {
                if (i in invalidHops) {
                    pathValid = false
                    continue
                }
                if (i > 0) addProbe(listOf(hops[i]), ChainStepProbe(i, alone = true))
                if (pathValid) addProbe(hops.subList(0, i + 1), ChainStepProbe(i, alone = false))
            }
            if (hasLanding) {
                addProbe(listOf(landing), ChainStepProbe(hops.size, alone = true))
                if (pathValid) addProbe(hops + landing, ChainStepProbe(hops.size, alone = false))
            }
            if (candidates.isEmpty()) return ChainStepBuild(invalidHops = invalidHops, hasLanding = hasLanding)

            val synthetic = object : ProfileProvider {
                override fun get(id: Long): Outbound? = overrides[id] ?: profiles.get(id)

                override fun groupOf(id: Long): ProfileGroup? = profiles.groupOf(id)
            }
            val build = ConfigGenerator(
                profiles = synthetic, settings = settings, buildContext = buildContext, routing = routing, clock = clock,
            ).buildTestLeased(candidates, lease, TestBuildOptions(chainPrefix = "step", validate = false))
            if (!build.ok) return ChainStepBuild(error = build.error.orEmpty(), invalidHops = invalidHops, hasLanding = hasLanding)
            val tagToProbe = LinkedHashMap<String, ChainStepProbe>()
            val vpnEndpointTags = ArrayList<String>()
            for ((tag, id) in build.tagToProfileId) {
                probes[id]?.let { tagToProbe[tag] = it }
                val exitType = exitTypes[id]
                if (exitType != null && OutboundFactory.isVpnEndpoint(exitType)) vpnEndpointTags.add(tag)
            }
            return ChainStepBuild("", build, tagToProbe, invalidHops, vpnEndpointTags, hasLanding)
        } finally {
            if (ports == null) lease.close()
        }
    }

    private fun buildTestLeased(
        candidates: List<TestCandidate>, ports: PortLease, options: TestBuildOptions = TestBuildOptions.DEFAULT,
    ): GeneratedConfig {
        val ctx = buildContext.copy(buildingTestConfig = true)
        val state = BuildState(forTest = true, ports)
        val chains = ChainBuilder(profiles, ctx, state)
        // The DNS section comes before the chains here, so their dns-ech servers are collected up front (generate_test.cpp).
        for (candidate in candidates) {
            for (hopId in chains.unwrapChain(candidate.id)) profiles.get(hopId)?.let { state.collectEchQueryName(it) }
        }
        buildDnsSection(state, useDnsObj = false)
        buildLogSection(state)
        buildCertificateSection(state)
        buildNtpSection(state)

        val outboundTags = ArrayList<String>()
        val tagToProfileId = LinkedHashMap<String, Long>()
        val fullConfigs = LinkedHashMap<Long, String>()
        val xrayFullConfigs = ArrayList<String>()
        val skipped = LinkedHashMap<Long, String>()

        // A repeated candidate would repeat its id-derived tags.
        val resolved = candidates.distinctBy { it.id }.map { it to profiles.get(it.id) }
        var xrayCount = 0
        var chainCount = 0
        var fullConfigCount = 0
        fun frontIsXrayFullConfig(candidate: TestCandidate): Boolean =
            candidate.frontProxyId > 0 && profiles.get(candidate.frontProxyId)?.isXrayFullConfig() == true
        for ((candidate, outbound) in resolved) {
            if (outbound == null) continue
            if (outbound.isXray()) xrayCount++
            if (outbound.type == "chain") chainCount++
            if (outbound.isXrayFullConfig() || frontIsXrayFullConfig(candidate)) fullConfigCount++
        }
        // Reserved in one batch so no two candidates collide; every chain is assumed to transition twice (:2553-2554).
        val xrayPorts = ports.reserve(xrayCount + 2 * chainCount + fullConfigCount)
        var xrayPortIdx = 0
        // Every drained full config takes one too: they run side by side.
        var fullConfigPortIdx = xrayCount + 2 * chainCount
        fun takeFullConfigPort(): Int = if (fullConfigPortIdx < xrayPorts.size) xrayPorts[fullConfigPortIdx++] else -1
        var suffix = 1

        for ((candidate, outbound) in resolved) {
            val id = candidate.id
            if (outbound == null) {
                skipped[id] = "Profile does not exist"
                continue
            }
            val skipReason = classifyTestCandidate(outbound)
            if (skipReason != null) {
                skipped[id] = skipReason
                continue
            }
            if (outbound.invalid) {
                skipped[id] = "Unsupported profile type: ${outbound.type}"
                continue
            }
            if (outbound.isXrayFullConfig()) {
                val invalid = if (options.validate) chains.candidateError(listOf(id)) else ""
                if (invalid.isNotEmpty()) {
                    skipped[id] = invalid
                    continue
                }
                // The single xrayConfig slot is drained per full config so they all share one sing-box.
                val mark = ChainBuildMark(state)
                val tag = chains.buildOutboundChain(
                    ChainRequest(listOf(id), prefix = "${Tags.TEST_XRAY_FULL_PREFIX}-$id", xrayFullConfigPort = takeFullConfigPort()),
                )
                if (state.failed) {
                    if (!options.validate) return GeneratedConfig.failure(state.error)
                    skipped[id] = state.error
                    mark.rollback()
                    continue
                }
                if (!state.isXrayNeeded || state.xrayConfig.isEmpty()) {
                    skipped[id] = "Custom Xray full config produced no Xray config"
                    continue
                }
                xrayFullConfigs.add(state.xrayConfig.toCompact())
                state.xrayConfig = JsonObject()
                state.isXrayNeeded = false
                outboundTags.add(tag)
                tagToProfileId[tag] = id
                continue
            }
            val customCandidate = TypeAccess.asCustom(outbound)
            if (customCandidate != null && customCandidate.isFullConfig()) {
                // Passed through as its own config with the inbounds emptied (:2606-2612).
                val obj = customCandidate.configObject()
                obj["inbounds"] = JsonArray()
                fullConfigs[id] = obj.toCompact()
                continue
            }
            val hopIds = ArrayList<Long>()
            if (candidate.landingProxyId > 0) hopIds.add(candidate.landingProxyId)
            hopIds.addAll(chains.unwrapChain(id))
            if (candidate.frontProxyId > 0) hopIds.add(candidate.frontProxyId)
            val origin = HopOrigin(outbound, listOf(ChainGroup(candidate.groupName, candidate.landingProxyId, candidate.frontProxyId)))
            val invalid = if (options.validate) chains.candidateError(hopIds, origin) else ""
            if (invalid.isNotEmpty()) {
                skipped[id] = invalid
                continue
            }
            var singToXrayPort = -1
            var xrayToSingPort = -1
            if (outbound.isXray()) singToXrayPort = xrayPorts[xrayPortIdx++]
            if (outbound.type == "chain") {
                singToXrayPort = xrayPorts[xrayPortIdx++]
                xrayToSingPort = xrayPorts[xrayPortIdx++]
            }
            val mark = ChainBuildMark(state)
            val tag = chains.buildOutboundChain(
                ChainRequest(
                    hopIds, options.chainPrefix?.let { hopTag(it, suffix) } ?: "${Tags.TEST_CHAIN_PREFIX}-$id",
                    singToXrayPort = singToXrayPort, xrayToSingPort = xrayToSingPort,
                    xrayFullConfigPort = if (frontIsXrayFullConfig(candidate)) takeFullConfigPort() else -1, origin = origin,
                ),
            )
            // skipFailedBuild (generate.cpp): a profile whose chain fails halfway is reported failed; the rest still test.
            if (state.failed) {
                if (!options.validate) return GeneratedConfig.failure(state.error)
                skipped[id] = state.error
                mark.rollback()
                suffix++
                continue
            }
            // A custom Xray config as the group's front proxy ends this chain; it runs in its own instance like a full config candidate.
            if (state.xrayConfig.isNotEmpty()) {
                xrayFullConfigs.add(state.xrayConfig.toCompact())
                state.xrayConfig = JsonObject()
                state.isXrayNeeded = false
            }
            outboundTags.add(tag)
            tagToProfileId[tag] = id
            suffix++
        }
        // The group front and landing hops the up-front collection did not see.
        addEchResolverServers(state)

        buildXrayConfig(state)
        if (state.failed) return GeneratedConfig.failure(state.error)
        state.outbounds.add(jsonObjectOf("type" to "direct", "tag" to Tags.DIRECT))
        state.coreConfig["outbounds"] = state.outbounds
        state.coreConfig["endpoints"] = state.endpoints
        val mismatch = state.bridgeIngressMismatch()
        if (mismatch.isNotEmpty()) return GeneratedConfig.failure(mismatch)
        val inbounds = JsonArray()
        val routeRules = JsonArray()
        // There is no route.final here, so an unrouted bridge would exit through the batch's first outbound.
        for (i in state.xrayToSingBridges.indices) {
            val bridge = state.xrayToSingBridges[i]
            val inboundTag = "${Tags.BRIDGE_PREFIX}-${bridge.port}"
            inbounds.add(socksBridgeInbound(inboundTag, bridge))
            routeRules.add(jsonObjectOf("inbound" to inboundTag, "action" to "route", "outbound" to state.singIngressTags[i]))
        }
        val xrayDnsStrategy = if (state.isXrayNeeded || xrayFullConfigs.isNotEmpty()) ctx.xrayOutboundDomainStrategy() else ""
        // A running tun owns the OS resolver, so the sidecar resolves against the probe box's dns-direct instead.
        val route = jsonObjectOf(
            "auto_detect_interface" to true,
            "default_domain_resolver" to directDomainResolver(ctx),
        )
        if (routeRules.isNotEmpty()) route["rules"] = routeRules
        state.coreConfig["route"] = route
        state.coreConfig["inbounds"] = inbounds

        return GeneratedConfig(
            coreConfig = state.coreConfig.toCompact(),
            xrayConfig = if (state.isXrayNeeded) state.xrayConfig.toCompact() else null,
            needXray = state.isXrayNeeded,
            xrayDnsStrategy = xrayDnsStrategy,
            xrayFullConfigs = xrayFullConfigs,
            outboundTags = outboundTags,
            tagToProfileId = tagToProfileId,
            fullConfigs = fullConfigs,
            skipped = skipped,
            tunIPv4Cidr = null,
            error = null,
        )
    }

    /** classifyTestCandidate (:2236-2259): the skip reason, or null when the candidate is built. */
    private fun classifyTestCandidate(outbound: Outbound): String? {
        if (outbound.isExtraCore()) return "Skipping extra-core conf"
        if (outbound.isXrayFullConfig()) return null
        if (outbound.type == "chain") {
            for (hopId in TypeAccess.chainHops(outbound)) {
                val hop = profiles.get(hopId) ?: continue
                if (hop.isExtraCore() || hop.isXrayFullConfig()) {
                    return "Skipping chain with terminal (extra-core or Xray full config) hop (cannot test)"
                }
                if (hop.type == "autoselector") return "Skipping chain with an auto selector hop (test its members instead)"
            }
            return null
        }
        if (outbound.type == "tailscale") return "Skipping Tailscale conf"
        if (outbound.type == "autoselector") return "Skipping auto selector conf (test its members instead)"
        return null
    }

    // ------------------------------------------------------------------------------------------------ sections

    /** buildLogSection (:757-759). */
    private fun buildLogSection(state: BuildState) {
        state.coreConfig["log"] = jsonObjectOf("level" to settings.logLevel)
    }

    /** buildNTPSection (:761-771). */
    private fun buildNtpSection(state: BuildState) {
        if (!settings.ntpEnabled) return
        val ntp = jsonObjectOf(
            "enabled" to true,
            "server" to settings.ntpServer,
            "server_port" to settings.ntpServerPort,
            "detour" to if (settings.ntpOutbound == Tags.PROXY && !state.forTest) Tags.PROXY else Tags.DIRECT,
        )
        // The core refuses an empty or malformed interval; without one it uses 30m.
        val interval = validDuration(settings.ntpInterval)
        if (interval.isNotEmpty()) ntp["interval"] = interval
        state.coreConfig["ntp"] = ntp
    }

    /** buildCertificateSection (:773-776). */
    private fun buildCertificateSection(state: BuildState) {
        state.coreConfig["certificate"] = jsonObjectOf("store" to if (settings.useMozillaCerts) "mozilla" else "system")
    }

    /**
     * buildInboundSection (:1118-1210): dns-in, mixed-in, tun-in (tproxy-in in Root mode without an interface), then
     * the custom inbounds; bridges come later.
     */
    private fun buildInboundSection(state: BuildState) {
        if (state.forTest) return
        val inbounds = JsonArray()
        inbounds.add(jsonObjectOf("tag" to Tags.DNS_IN, "type" to "direct", "listen" to "127.0.0.1", "listen_port" to settings.dnsInPort))
        if (settings.mixedInboundEnabled) {
            val mixed = jsonObjectOf(
                "tag" to Tags.MIXED_IN,
                "type" to "mixed",
                "listen" to settings.mixedListen,
                "listen_port" to settings.mixedPort,
            )
            if (settings.mixedAuth) {
                mixed["users"] = JsonArray.of(jsonObjectOf("username" to settings.mixedUsername, "password" to settings.mixedPassword))
            }
            inbounds.add(mixed)
        }
        when {
            settings.tproxyRoot -> buildTproxyInbound(state)?.let { inbounds.add(it) }
            settings.vpnMode -> inbounds.add(buildTunInbound(state))
        }
        for (item in JsonInput.parseObject(settings.customInboundJson).array("inbounds")) inbounds.add(item)
        state.coreConfig["inbounds"] = inbounds
    }

    /**
     * Root mode without an interface: the root helper TPROXYs the captured traffic into this listener, which takes the
     * tun's place in the rules. Its port is leased with the bridge ports, a free one each start.
     */
    private fun buildTproxyInbound(state: BuildState): JsonObject? {
        val port = state.ports.reserve(1, "::")[0].takeIf { it > 0 } ?: state.ports.reserve(1, "0.0.0.0")[0]
        if (port <= 0) {
            state.error = "No free port for the TPROXY inbound"
            return null
        }
        return jsonObjectOf("tag" to Tags.TPROXY_IN, "type" to ROOT_TPROXY_TYPE, "listen" to "::", "listen_port" to port)
    }

    /**
     * The tun inbound of :1141-1180 with the Android field set of design §2.4: no interface_name (the platform opens
     * the device), auto_redirect only for VPN + root (root runs it for the platform), per-app package lists instead of
     * uid rules, the opt-in system HTTP proxy handed to the VpnService builder through `platform.http_proxy`, and an
     * explicit 1.14 `dns_mode`. No `stack` (deprecated in 1.15): sing-tun's default userspace stack, as on the desktop.
     */
    private fun buildTunInbound(state: BuildState): JsonObject {
        val tun = JsonObject()
        tun["tag"] = Tags.TUN_IN
        tun["type"] = "tun"
        tun["auto_route"] = true
        if (settings.vpnRedirect) tun["auto_redirect"] = true
        tun["mtu"] = if (settings.hiddenRootTun) ROOT_HIDDEN_TUN_MTU else settings.tunMtu
        tun["strict_route"] = settings.tunStrictRoute
        state.tunIPv4Cidr = settings.tunIPv4Cidr
        val address = JsonArray.of(settings.tunIPv4Cidr)
        if (settings.ipv6Enabled) address.add(settings.tunIPv6Cidr)
        tun["address"] = address
        tun["route_exclude_address"] = JsonArray().also { array -> routeExcludeAddresses(state).forEach { array.add(it) } }
        // hijack (the 1.14 default, spelled out): OpenTun receives the tun's derived DNS address for the VPN builder
        // and connections to it are hijacked into the DNS module; "disabled" would leave apps on the LAN resolver,
        // which the bypassed private ranges keep outside the tun (fork docs/configuration/inbound/tun.md, dns_mode).
        tun["dns_mode"] = "hijack"
        val packages = perAppList()
        if (packages.isNotEmpty()) {
            tun[if (settings.perAppBypass) "exclude_package" else "include_package"] = JsonValues.stringArray(packages)
        }
        // ProxyInfo carries no credentials: apps would only get 407 from a mixed inbound with users.
        if (!settings.rootMode && settings.mixedInboundEnabled && settings.httpProxyEnabled && !settings.mixedAuth) {
            val httpProxy = jsonObjectOf("enabled" to true, "server" to "127.0.0.1", "server_port" to settings.mixedPort)
            val bypass = JsonValues.stringArray(settings.httpProxyBypassDomains.map { it.trim() })
            if (bypass.isNotEmpty()) httpProxy["bypass_domain"] = bypass
            tun["platform"] = jsonObjectOf("http_proxy" to httpProxy)
        }
        return tun
    }

    /** The inbound of the platform's captured traffic: tun-in, or tproxy-in in Root mode without an interface. */
    private val captureInbound: String get() = if (settings.tproxyRoot) Tags.TPROXY_IN else Tags.TUN_IN

    /** The per-app packages, empty while the per-app mode is off. */
    private fun perAppList(): List<String> =
        if (settings.perAppEnabled) settings.perAppPackages.map { it.trim() }.filter { it.isNotEmpty() } else emptyList()

    /** An app outside the per-app choice still gets into the tun by binding a socket to it. */
    private fun excludedAppsRule(): JsonObject? {
        val packages = perAppList()
        if (!settings.blockExcludedApps || packages.isEmpty() || !settings.vpnMode || settings.tproxyRoot) return null
        val parts = JsonArray.of(jsonObjectOf("inbound" to Tags.TUN_IN, "network" to JsonArray.of("tcp", "udp")))
        val anyApp = JsonArray.of(".*")
        when {
            settings.excludedAppsUnidentified -> parts.add(jsonObjectOf("package_name_regex" to anyApp, "invert" to true))
            settings.perAppBypass -> parts.add(jsonObjectOf("package_name" to JsonValues.stringArray(packages)))
            else -> {
                parts.add(jsonObjectOf("package_name_regex" to anyApp))
                val inside = packages + BuildConfig.APPLICATION_ID
                parts.add(jsonObjectOf("package_name" to JsonValues.stringArray(inside), "invert" to true))
            }
        }
        if (settings.strictPrivateDns) parts.add(jsonObjectOf("network" to "tcp", "port" to 853, "invert" to true))
        return jsonObjectOf("type" to "logical", "mode" to "and", "rules" to parts, "action" to "reject")
    }

    /**
     * route_exclude_address (:1158-1178): loopback, broadcast and the bypassed private ranges while the bypass is on,
     * plus the direct ip_cidr values with enable_tun_routing. Never route_exclude_address_set: the Android tun ignores
     * address sets (D13). The desktop cuts the tun subnet out only on macOS; Android needs it too, since the tun DNS
     * address (tun address + 1) lies in 172.16.0.0/12 and an excluded one takes every query out of the tunnel (D13).
     */
    private fun routeExcludeAddresses(state: BuildState, tunSubnets: Boolean = true): List<String> {
        val pre = state.prerequisites
        var excluded: List<String> = ArrayList<String>().apply {
            if (settings.bypassLan) {
                add("127.0.0.0/8")
                add("255.255.255.255/32")
                addAll(pre.bypassedPrivateRanges)
            }
            // The kill switch lets nothing out around the tun and the core, so direct IPs reach the direct outbound (#2100).
            if (settings.enableTunRouting && !settings.killSwitch) {
                // The route rule drops a bare IPv6's zone (Prefixable), so the exclusion must too; anything unparsable fails that rule anyway.
                for (item in pre.directIpCidrs) {
                    var text = item.trim()
                    val zone = text.indexOf('%')
                    if (zone > 0 && text.substring(0, zone).contains(':') && !text.contains('/')) text = text.substring(0, zone)
                    DnsServers.routeExcludePrefix(text).takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
        }
        if (!tunSubnets) return excluded
        excluded = Cidrs.subtract(excluded, settings.tunIPv4Cidr)
        if (settings.ipv6Enabled) excluded = Cidrs.subtract(excluded, settings.tunIPv6Cidr)
        return excluded
    }

    /**
     * buildOutboundsSection (:1795-1911): the main chain (WARP in front of it while WARP is the exit), the auto-selector
     * group, or a chain built around its auto-selector hop ([selectorHop], planned by [plan]), one chain per route
     * outbound, then bridges and `direct`. [origin] names a deleted hop of the main and route chains.
     */
    private fun buildOutboundsSection(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, profile: Outbound, profileId: Long, groupId: Long,
        landingProxyId: Long, frontProxyId: Long, plan: AutoSelectorPlan?, selectorHop: Pair<Long, AutoSelector>?,
        origin: HopOrigin,
    ) {
        val warpWrap = ExitHop.wraps(settings)
        // Members of the selector's own group carry its front themselves, so only a landing or other groups need a wrap.
        val groupWrapsSelector = profile is AutoSelector &&
            (landingProxyId > 0 || (frontProxyId > 0 && !profile.drawsOnlyFrom(groupId)))
        val aroundSelector = if (profile is AutoSelector && groupWrapsSelector) profileId to profile else selectorHop
        if (profile is AutoSelector && plan != null && !groupWrapsSelector) {
            // With an exit in front every member sits behind the single `proxy`-tagged exit outbound, so the group takes warp-bypass.
            val request = SelectorGroupRequest(if (warpWrap) Tags.WARP_BYPASS else Tags.PROXY, landsOnProxy = warpWrap)
            buildAutoSelectorGroup(state, chains, reads, profile, profileId, plan, request)
            if (state.failed) return
            if (warpWrap) {
                buildExitInFrontOfSelector(chains, request.headsResolveViaDns)
                if (state.failed) return
            }
        } else if (aroundSelector != null && plan != null) {
            buildChainAroundSelector(
                state, chains, reads, profile, aroundSelector.first, aroundSelector.second, plan, groupId, landingProxyId, frontProxyId,
                warpWrap, origin,
            )
            if (state.failed) return
        } else {
            // Exit first: the landing proxy becomes "proxy", the stored chain list is reversed, the front proxy is dialed directly.
            val hopIds = ArrayList<Long>()
            if (landingProxyId > 0) hopIds.add(landingProxyId)
            if (profile.type == "chain") hopIds.addAll(TypeAccess.chainHops(profile).asReversed()) else hopIds.add(profileId)
            if (frontProxyId > 0) hopIds.add(frontProxyId)
            if (hopIds.isEmpty()) {
                state.error = vtr(R.string.chain_step_no_hops)
                return
            }
            if (warpWrap) hopIds.add(0, WarpHop.PROFILE_ID)
            chains.buildOutboundChain(
                ChainRequest(hopIds, Tags.MAIN_CHAIN_PREFIX, includeProxy = true, warpWrap = warpWrap, origin = origin),
            )
            if (state.failed) return
        }

        var routeSuffix = 0
        val routeGroups = state.prerequisites.routeOutboundGroups
        // Each custom Xray full config a rule targets runs as its own instance beside the main one (generate_outbounds.cpp).
        val fullConfigPorts = state.ports.reserve(routeGroups.count { it.ownXrayInstance })
        var fullConfigPortIdx = 0
        for (routeGroup in routeGroups) {
            // missingHopError asks the started profile's group first, then the others, among them this outbound's own.
            val routeOrigin = routeGroup.group?.let { HopOrigin(origin.profile, origin.groups + it) } ?: origin
            val hopIds = routeGroup.hopIds
            val ownInstance = routeGroup.ownXrayInstance
            chains.buildOutboundChain(
                ChainRequest(
                    hopIds, Tags.ROUTE_CHAIN_PREFIX, link = hopIds.size > 1, startSuffix = routeSuffix,
                    xrayFullConfigPort = if (ownInstance) fullConfigPorts[fullConfigPortIdx++] else -1, sideXrayInstance = ownInstance,
                    origin = routeOrigin,
                ),
            )
            if (state.failed) return
            routeSuffix += hopIds.size
        }

        // The Xray -> sing-box bridges of the main and the route chains alike, hence after every chain.
        val mismatch = state.bridgeIngressMismatch()
        if (mismatch.isNotEmpty()) {
            state.error = mismatch
            return
        }
        val inbounds = state.coreConfig.array("inbounds")
        for (i in state.xrayToSingBridges.indices) {
            inbounds.add(socksBridgeInbound(bridgeTagFor(state.singIngressTags, i), state.xrayToSingBridges[i]))
        }
        state.coreConfig["inbounds"] = inbounds

        state.outbounds.add(jsonObjectOf("type" to "direct", "tag" to Tags.DIRECT))
        state.coreConfig["endpoints"] = state.endpoints
        state.coreConfig["outbounds"] = state.outbounds
    }

    /** SelectorGroupRequest (generate.cpp) without the traffic crediting, which the service derives from [AutoSelectorBuild]. */
    private class SelectorGroupRequest(
        val groupTag: String,
        /** Every member dials through this outbound; empty when they are dialed directly. */
        val upstreamTag: String = "",
        val upstreamResolvesViaDns: Boolean = false,
        /** Bytes land on WARP or the exit hops rather than on a member. */
        val landsOnProxy: Boolean = false,
        /** The group whose landing (and, with an upstream, front) already wraps the whole selector. */
        val outerGid: Long = -1,
    ) {
        /** Set when a member's outermost hop looks hostnames up via DNS rules. */
        var headsResolveViaDns = false
    }

    /**
     * buildChainAroundSelector (generate.cpp): a chain with an auto-selector hop. The hops above the selector and the
     * group's front proxy are built once as `upstream-<n>`, which every member's chain detours into; the hops below it,
     * the group's landing proxy and WARP are the main chain, whose last hop detours into the group. The group is
     * `auto-selector`, or `proxy` / `warp-bypass` when nothing but WARP is below it. A selector started on its own is a
     * chain of one, wrapped only by its group [groupId]'s front and landing.
     */
    private fun buildChainAroundSelector(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, chain: Outbound, selectorId: Long,
        selector: AutoSelector, plan: AutoSelectorPlan, groupId: Long, landingProxyId: Long, frontProxyId: Long, warpWrap: Boolean,
        origin: HopOrigin,
    ) {
        val standalone = chain === selector
        val list = if (standalone) listOf(selectorId) else TypeAccess.chainHops(chain)
        val at = list.indexOf(selectorId)
        val exitIds = ArrayList<Long>()
        if (warpWrap) exitIds.add(WarpHop.PROFILE_ID)
        if (landingProxyId > 0) exitIds.add(landingProxyId)
        for (i in list.size - 1 downTo at + 1) exitIds.add(list[i])
        val upstreamIds = ArrayList<Long>()
        for (i in at - 1 downTo 0) upstreamIds.add(list[i])
        // Members of this group alone keep the front in their own wrap, which is how their tests reach them.
        if (frontProxyId > 0 && (upstreamIds.isNotEmpty() || !selector.drawsOnlyFrom(groupId))) upstreamIds.add(frontProxyId)

        for (id in exitIds + upstreamIds) {
            if (id == WarpHop.PROFILE_ID) continue
            val hop = reads.get(id)
            if (hop == null) {
                state.error = chains.missingHopError(id, origin)
                return
            }
            if (hop.type == "autoselector") {
                state.error = vtr(R.string.validation_chain_selector_twice)
                return
            }
            if (hop.isExtraCore() || TypeAccess.isCustomFullConfig(hop) || hop.isXrayFullConfig()) {
                state.error = vtr(if (standalone) R.string.validation_selector_group_custom else R.string.validation_chain_selector_custom)
                return
            }
        }

        var upstreamTag = ""
        var upstreamResolvesViaDns = false
        if (upstreamIds.isNotEmpty()) {
            upstreamTag = chains.buildOutboundChain(ChainRequest(upstreamIds, Tags.SELECTOR_UPSTREAM_PREFIX, origin = origin))
            if (state.failed) return
            upstreamResolvesViaDns = reads.get(upstreamIds.first())?.let(chains::resolvesHostnamesViaDnsRules) == true
        }

        val onlyWarp = exitIds == listOf(WarpHop.PROFILE_ID)
        val groupTag = when {
            exitIds.isEmpty() -> Tags.PROXY
            onlyWarp -> Tags.WARP_BYPASS
            else -> Tags.CHAIN_SELECTOR
        }
        val request = SelectorGroupRequest(groupTag, upstreamTag, upstreamResolvesViaDns, landsOnProxy = exitIds.isNotEmpty(), outerGid = groupId)
        buildAutoSelectorGroup(state, chains, reads, selector, selectorId, plan, request)
        if (state.failed || exitIds.isEmpty()) return
        chains.buildOutboundChain(
            ChainRequest(
                exitIds, Tags.MAIN_CHAIN_PREFIX, includeProxy = true, warpWrap = warpWrap, origin = origin,
                tailDetour = groupTag, tailResolvesViaDns = request.headsResolveViaDns,
            ),
        )
    }

    /**
     * buildAutoSelectorGroup (:1622-1776): per member of the plan's build a chain `[landing?, member, front?]` with
     * the landing / front proxy of the member's own group ([AutoSelectorPlan.groupOf]), minus what the hops around the
     * whole selector already hold for [SelectorGroupRequest.outerGid], under `pool-<i>` (ingress
     * `pool-<i>-0`) with the bridge ports reserved in one batch, custom Xray full configs each in
     * its own instance, then the core `auto-selector` outbound [SelectorGroupRequest.groupTag] over the
     * members with the warm health of fresh results and the pin. Through an upstream every member chain detours into
     * it, the members it cannot reach are left out, and no warm health is passed on.
     */
    private fun buildAutoSelectorGroup(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, selector: AutoSelector, selectorId: Long,
        plan: AutoSelectorPlan, request: SelectorGroupRequest,
    ) {
        if (!plan.ok) {
            state.error = plan.error
            return
        }
        val groupTag = request.groupTag
        val viaUpstream = request.upstreamTag.isNotEmpty()

        class PlannedMember(val member: SelectorMember, val hopIds: List<Long>, val bridges: MemberBridges, val origin: HopOrigin)

        // One member the core rejects fails the whole group's start, so drop it instead.
        val rejected = rejectedMembers(chains, reads, plan.build)
        val plannedMembers = ArrayList<PlannedMember>()
        var bridgeCount = 0
        var unfitForUpstream = 0
        for (id in plan.build) {
            if (id in rejected) continue
            val member = plan.member(id) ?: continue
            val memberGroup = plan.groupOf(id) ?: continue
            if (reads.get(id) == null) continue
            // Wrapping it again would put the same hop in the path twice.
            val outerGroup = memberGroup.id == request.outerGid
            val hopIds = ArrayList<Long>()
            if (memberGroup.landingProxyId > 0 && !outerGroup) hopIds.add(memberGroup.landingProxyId)
            hopIds.add(id)
            if (memberGroup.frontProxyId > 0 && !(outerGroup && viaUpstream)) hopIds.add(memberGroup.frontProxyId)
            if (viaUpstream && !chains.fitsBeforeUpstream(hopIds)) {
                unfitForUpstream++
                continue
            }
            if (reads.get(hopIds.first())?.let(chains::resolvesHostnamesViaDnsRules) == true) request.headsResolveViaDns = true
            val bridges = chains.bridgesFor(hopIds, viaUpstream)
            bridgeCount += bridges.count
            val origin = HopOrigin(selector, listOf(ChainGroup(memberGroup.name, memberGroup.landingProxyId, memberGroup.frontProxyId)))
            plannedMembers.add(PlannedMember(member, hopIds, bridges, origin))
        }
        if (unfitForUpstream > 0) {
            Logs.w(
                "[Auto selector] Left out $unfitForUpstream profile(s) that cannot be reached through the hops in front of the " +
                    "selector (custom Xray configs, or too many switches between sing-box and Xray).",
            )
        }
        // One batch for every member: reserving per member can deal the same port twice.
        val bridgePorts = state.ports.reserve(bridgeCount)
        var portIdx = 0

        val builtAt = clock()
        val warm = JsonArray()
        var pinnedTag = ""
        val memberTags = JsonArray()
        val tierTags = List(if (selector.prioritized) selector.tiers.size else 0) { JsonArray() }
        val members = LinkedHashMap<String, Long>()
        for ((idx, planned) in plannedMembers.withIndex()) {
            val bridges = planned.bridges
            val tag = chains.buildOutboundChain(
                ChainRequest(
                    planned.hopIds,
                    hopTag(Tags.POOL_CHAIN_PREFIX, idx),
                    singToXrayPort = if (bridges.singToXray) bridgePorts[portIdx++] else -1,
                    xrayToSingPort = if (bridges.xrayToSing) bridgePorts[portIdx++] else -1,
                    xrayFullConfigPort = if (bridges.xrayFullConfig) bridgePorts[portIdx++] else -1,
                    sideXrayInstance = bridges.xrayFullConfig,
                    origin = planned.origin,
                    tailDetour = request.upstreamTag,
                    tailResolvesViaDns = request.upstreamResolvesViaDns,
                ),
            )
            if (state.failed) return
            val member = planned.member
            memberTags.add(tag)
            // Members matching no tier stay unlisted: the core ranks them after the last tier.
            plan.tierOf[member.id]?.let { tier -> if (tier >= 0 && tier < tierTags.size) tierTags[tier].add(tag) }
            members[tag] = member.id
            if (member.id == selector.pinnedID) pinnedTag = tag
            // A direct result does not describe a member reached through the upstream.
            if (!viaUpstream && AutoSelectorPlanner.hasLatencyResult(member.latency) && member.latencyAt > 0) {
                val age = builtAt - member.latencyAt
                if (age >= 0 && age <= AutoSelectorPlanner.resultValiditySecs(member.latency)) {
                    // rtt 0 is how the core reads "known bad" rather than "never measured".
                    warm.add(jsonObjectOf("tag" to tag, "rtt" to (if (member.latency > 0) member.latency else 0), "age" to age))
                }
            }
        }
        if (memberTags.isEmpty()) {
            state.error = "Auto selector produced no usable members"
            return
        }

        val group = jsonObjectOf(
            "type" to "auto-selector",
            "tag" to groupTag,
            "outbounds" to memberTags,
            "url" to selector.testURL.ifEmpty { settings.testUrl },
            "interval" to "${selector.intervalSec}s",
            "bench_interval" to "${selector.benchIntervalSec(memberTags.size)}s",
            "watch_interval" to "${selector.watchIntervalSec}s",
            "active_size" to selector.activeSize,
            "sampling" to AutoSelector.SAMPLING,
            "tolerance" to selector.toleranceMs,
            "expected" to selector.expected,
            "dial_retries" to AutoSelector.DIAL_RETRIES,
            "interrupt_exist_connections" to selector.interruptOnSwitch,
        )
        if (warm.isNotEmpty()) group["warm"] = warm
        if (pinnedTag.isNotEmpty()) group["pinned"] = pinnedTag
        if (selector.maxRTTms > 0) group["max_rtt"] = "${selector.maxRTTms}ms"
        // Never the latency test URL: that one is fetched through the proxy and is routinely blocked directly.
        val connectivityUrl = selector.connectivityURL.ifEmpty { settings.directTestUrl }
        if (connectivityUrl.isNotEmpty()) group["connectivity_url"] = connectivityUrl
        if (viaUpstream) group["upstream"] = request.upstreamTag
        if (selector.balance) {
            group["balance"] = true
            group["balance_mode"] = selector.balanceMode
            group["balance_interval"] = "${AutoSelector.BALANCE_INTERVAL_SEC}s"
        }
        if (selector.prioritized) {
            group["strategy"] = AutoSelector.STRATEGY_PRIORITY
            group["tiers"] = JsonArray().also { tiers -> tierTags.forEach { tiers.add(it) } }
            group["failback_checks"] = AutoSelector.FAILBACK_CHECKS
            group["failback_delay"] = "${AutoSelector.FAILBACK_DELAY_SEC}s"
        }
        if (selector.passive) {
            group["passive"] = jsonObjectOf("enabled" to true, "site_memory" to "${AutoSelector.SITE_MEMORY_MINS}m")
        }
        state.outbounds.add(group)
        state.autoSelector = AutoSelectorBuild(
            groupTag = groupTag,
            selectorId = selectorId,
            members = members,
            rejected = rejected,
            intervalSec = selector.intervalSec,
            landsOnProxy = request.landsOnProxy,
            tierLabels = if (selector.prioritized) (0..selector.tiers.size).map(selector::tierLabel) else emptyList(),
            upstream = viaUpstream,
        )
    }

    /**
     * invalidProfileIDs (:1602-1620) over the plan's build: every member must pass the structural check of a test
     * candidate (hop scan, Build / BuildXray), and then the core check of [RoutingInput.memberCheck] when one is set.
     */
    private fun rejectedMembers(chains: ChainBuilder, reads: ProfileProvider, ids: List<Long>): Map<Long, String> {
        val rejected = LinkedHashMap<Long, String>()
        val valid = ArrayList<Pair<Long, Outbound>>()
        // A bad global fragment setting is not the member's fault; the desktop's IsValid passes it and the start names it.
        val fragmentError = OutboundChecks.fragmentSettingsError(buildContext)
        for (id in ids) {
            val outbound = reads.get(id) ?: continue
            val error = chains.candidateError(listOf(id))
            if (error.isNotEmpty() && error != fragmentError) rejected[id] = error else valid.add(id to outbound)
        }
        val check = routing.memberCheck ?: return rejected
        if (valid.isNotEmpty()) rejected.putAll(check.rejected(valid, buildContext))
        return rejected
    }

    /**
     * buildExitInFrontOfSelector (generate_outbounds.cpp): the group holds warp-bypass, so the exit is `proxy` dialing
     * through it, built as a one-hop chain so it gets a hop's domain_resolver.
     */
    private fun buildExitInFrontOfSelector(chains: ChainBuilder, headsResolveViaDns: Boolean) {
        chains.buildOutboundChain(
            ChainRequest(
                listOf(WarpHop.PROFILE_ID), Tags.MAIN_CHAIN_PREFIX, includeProxy = true,
                tailDetour = Tags.WARP_BYPASS, tailResolvesViaDns = headsResolveViaDns,
            ),
        )
    }

    /**
     * buildDNSSection (:873-1114) without the Tailscale, extra-core and DNS-server hijack rules. The DNS
     * values in [settings] are RouteDns::Current's; a routing profile with its own DNS also overrides the DNS object.
     */
    private fun buildDnsSection(state: BuildState, useDnsObj: Boolean) {
        if (useDnsObj && customDnsObject(buildContext, state)) {
            val dns = JsonInput.parseObject(settings.dnsObject)
            if (settings.deferRuleSets && dns.isArray("rules")) {
                // As in appendDnsRoutingRules; a whole rule goes, since dropping only its rule_set would widen it.
                val rules = JsonArray()
                dns.array("rules").filterNot(::referencesRuleSet).forEach { rules.add(it) }
                dns["rules"] = rules
            }
            state.coreConfig["dns"] = dns
            return
        }
        val servers = JsonArray()
        val rules = JsonArray()
        // Merged in front of `rules` at the end.
        val headRules = JsonArray()
        val race = DnsRace()
        // An empty setting still reaches buildDnsObj, which reports it.
        fun roleAddresses(text: String): List<String> = DnsServers.splitDnsAddresses(text).ifEmpty { listOf(text) }
        val directAddresses = roleAddresses(settings.directDns)
        val directTags = dnsRoleTags(Tags.DNS_DIRECT, directAddresses.size)
        race.members[Tags.DNS_DIRECT] = directTags

        if (!state.forTest) {
            val remoteAddresses = roleAddresses(settings.remoteDns)
            val remoteTags = dnsRoleTags(Tags.DNS_REMOTE, remoteAddresses.size)
            race.members[Tags.DNS_REMOTE] = remoteTags
            for ((i, address) in remoteAddresses.withIndex()) {
                var remoteDnsObj = DnsServers.buildDnsObj(address)
                // Xray resolves through this server's transport and cannot carry udp or quic (:882-885).
                if (state.proxyUsesXray && (remoteDnsObj.string("type") == "udp" || remoteDnsObj.string("type") == "quic")) {
                    remoteDnsObj = DnsServers.buildDnsObj(DnsServers.upgradeUdpDnsToDoH(remoteDnsObj.string("server")))
                }
                remoteDnsObj["tag"] = remoteTags[i]
                remoteDnsObj["domain_resolver"] = Tags.DNS_LOCAL
                remoteDnsObj["detour"] = Tags.PROXY
                servers.add(remoteDnsObj)
            }
        }

        for ((i, address) in directAddresses.withIndex()) {
            val directDnsObj = DnsServers.buildDnsObj(address, state.forTest)
            directDnsObj["tag"] = directTags[i]
            directDnsObj["domain_resolver"] = Tags.DNS_LOCAL
            servers.add(directDnsObj)
        }

        appFamilyGuard(state)?.let { headRules.add(it) }

        if (!state.forTest && settings.dnsPredefinedEnable) {
            val predefined = PredefinedDns.parse(settings.dnsPredefinedRules) ?: emptyList()
            for (entry in predefined) {
                emitPredefinedFamily(headRules, entry.domain, entry.v4, "A")
                emitPredefinedFamily(headRules, entry.domain, entry.v6, "AAAA")
            }
        }

        if (!state.forTest && settings.dnsUseHosts) {
            servers.add(jsonObjectOf("tag" to Tags.DNS_HOSTS, "type" to "hosts"))
            // The transport NXDOMAINs whatever it cannot answer, hence the preferred_by gate and query_type limit.
            headRules.add(
                jsonObjectOf(
                    "preferred_by" to JsonArray.of(Tags.DNS_HOSTS),
                    "query_type" to JsonArray.of("A", "AAAA"),
                    "action" to "route",
                    "server" to Tags.DNS_HOSTS,
                    "disable_cache" to true,
                ),
            )
        }

        if (!state.forTest && state.dnsTunnelDomains.isNotEmpty()) {
            appendDnsRoute(headRules, jsonObjectOf("domain_suffix" to JsonValues.stringArray(state.dnsTunnelDomains)), Tags.DNS_DIRECT, false, race)
        }

        // An ad domain's HTTPS record carries ECH keys, which would hide from the route rule's sniffer the name it blocks on.
        // Ahead of the VPN gates, whose resolvers would hand the keys out. A deferred start leaves rule-sets out of DNS rules.
        if (!state.forTest && settings.adblockEnable && !settings.deferRuleSets) {
            headRules.add(
                jsonObjectOf(
                    "rule_set" to JsonArray.of(RuleSets.ADBLOCK_TAG),
                    "query_type" to JsonArray.of("HTTPS"),
                    "action" to "predefined",
                    "rcode" to "NOERROR",
                ),
            )
        }

        // Strict tunnel DNS takes every query that would otherwise go to dns-remote.
        var remoteDnsTag = Tags.DNS_REMOTE
        if (!state.forTest) {
            for ((endpointTag, type) in state.vpnEndpointTags) {
                val dnsTag = "${Tags.DNS_VPN_PREFIX}-$endpointTag"
                val server = jsonObjectOf("tag" to dnsTag, "type" to type, "endpoint" to endpointTag)
                if (endpointTag == state.vpnStrictTag) {
                    server["accept_default_resolvers"] = true
                    server["accept_search_domain"] = true
                    remoteDnsTag = dnsTag
                }
                servers.add(server)
                headRules.add(jsonObjectOf("preferred_by" to JsonArray.of(dnsTag), "action" to "route", "server" to dnsTag))
            }
        }

        if (settings.fakeIp) {
            val fakeServer = jsonObjectOf("tag" to Tags.DNS_FAKE, "type" to "fakeip", "inet4_range" to "198.18.0.0/15")
            // No inet6_range makes the transport answer AAAA empty itself; the rule stays on both types.
            // Not fc00::/18: the Tun's fc00::/7 private-range bypass would route fake addresses outside it.
            if (!settings.fakeIpDisableIpv6) fakeServer["inet6_range"] = "2001:db8::/32"
            servers.add(fakeServer)
            rules.add(jsonObjectOf("query_type" to JsonArray.of("A", "AAAA"), "action" to "route", "server" to Tags.DNS_FAKE))
        }

        // Below the fakeip rule, which keeps answering A / AAAA for these sites as on the desktop (R6 §3.5).
        val pre = state.prerequisites
        // A test box builds no dns-remote server at all, so its fall-through goes out direct.
        // Strict tunnel DNS is meant to take every query, so "auto" never moves the rest away from it.
        val useDirectFinalDns = state.forTest || settings.dnsFinalOut == Tags.DIRECT ||
            (settings.dnsFinalOut == RouteDns.FINAL_AUTO && pre.dnsAutoDirect && state.vpnStrictTag.isEmpty())
        // Rule order, so the first route rule to name a site picks its DNS too. The final server answers the last ones anyway.
        for (entry in pre.dnsSites.dropLastWhile { it.direct == useDirectFinalDns }) {
            if (state.forTest && !entry.direct) continue
            appendDnsRoutingRules(
                rules, entry.selectors, if (entry.direct) Tags.DNS_DIRECT else remoteDnsTag,
                if (entry.direct) buildContext.directDnsDisableIpv6 else settings.remoteDnsDisableIpv6, race, entry.conditions,
            )
        }
        appendDnsRoute(
            rules, JsonObject(),
            if (useDirectFinalDns) Tags.DNS_DIRECT else remoteDnsTag,
            if (useDirectFinalDns) buildContext.directDnsDisableIpv6 else settings.remoteDnsDisableIpv6,
            race,
        )

        val dnsLocalObj = DnsServers.buildDnsObj(settings.underlyingDns.ifEmpty { "local" }, state.forTest)
        dnsLocalObj["tag"] = Tags.DNS_LOCAL
        servers.add(dnsLocalObj)

        // Named by the hops' domain_resolver only: the core's ECH query skips DNS rules.
        for ((tag, resolver) in state.echResolvers) servers.add(echResolverServer(tag, resolver, state.forTest))

        val allRules = JsonArray()
        for (rule in headRules) allRules.add(rule)
        for (rule in rules) allRules.add(rule)
        val dns = jsonObjectOf("servers" to servers, "rules" to allRules, "cache_capacity" to settings.dnsCacheCapacity)
        if (settings.dnsDisableCache) dns["disable_cache"] = true
        if (settings.dnsDisableExpire) dns["disable_expire"] = true
        if (settings.dnsReverseMapping) dns["reverse_mapping"] = true
        val queryTimeout = validDuration(settings.dnsQueryTimeout)
        if (queryTimeout.isNotEmpty()) dns["timeout"] = queryTimeout
        // The core refuses the config outright when optimistic meets either cache switch.
        if (settings.dnsOptimistic && !settings.dnsDisableCache && !settings.dnsDisableExpire) {
            val optimisticTimeout = validDuration(settings.dnsOptimisticTimeout)
            dns["optimistic"] = if (optimisticTimeout.isEmpty()) true
            else jsonObjectOf("enabled" to true, "timeout" to optimisticTimeout)
        }
        state.coreConfig["dns"] = dns
    }

    /**
     * #90, Android-only: without FakeIP apps resolve names themselves, so the route's `resolve` action only ever sees
     * IP literals and an "only" resolve strategy did nothing. This answers the other family empty for the queries
     * apps send instead. It is no rule `strategy`: that needs the legacy DNS mode, which the query_type rules here
     * rule out (dns/router.go resolveLegacyDNSMode). Proxy-server and direct-domain lookups name their server
     * (domain_resolver) and never walk the rules, so only the app-facing inbounds are affected. ipv6_only is left out
     * while the tun has no IPv6 address: Android then keeps VPN apps off IPv6, and A-less answers would cut them off.
     */
    private fun appFamilyGuard(state: BuildState): JsonObject? {
        if (state.forTest || settings.fakeIp) return null
        val dropped = when (settings.resolveDomainStrategy) {
            "ipv4_only" -> "AAAA"
            "ipv6_only" -> if (settings.vpnMode && !settings.ipv6Enabled) return null else "A"
            else -> return null
        }
        return jsonObjectOf(
            "inbound" to JsonArray.of(Tags.DNS_IN, Tags.MIXED_IN, captureInbound),
            "query_type" to JsonArray.of(dropped),
            "action" to "predefined",
        )
    }

    // The desktop never stores a malformed duration (dialog_manage_routes.cpp:230-237) and the core rejects one.
    private fun validDuration(text: String): String = QtStrings.trimmed(text).takeIf { isValidDuration(it) } ?: ""

    /**
     * appendDnsRoutingRules (:386-399): one rule-set rule and one inline rule that always carries all four keys, both
     * narrowed by the route rule's network [conditions] if it has any.
     */
    private fun appendDnsRoutingRules(
        rules: JsonArray, selectors: DomainSelectors, server: String, disableIPv6: Boolean, race: DnsRace,
        conditions: JsonObject = JsonObject(),
    ) {
        // A DNS rule pins the DNS mode a set's metadata implies at start (dns/router.go:229-276): the download of a
        // set that started empty could flip it and be refused before it is cached (rule_set_remote.go:214), so
        // every later start would fail on it again.
        if (selectors.ruleSets.isNotEmpty() && !settings.deferRuleSets) {
            appendDnsRoute(rules, conditions.copy().merge(jsonObjectOf("rule_set" to selectors.ruleSets)), server, disableIPv6, race)
        }
        if (selectors.hasInlineConditions()) {
            appendDnsRoute(
                rules,
                conditions.copy().merge(
                    jsonObjectOf(
                        "domain" to selectors.domains,
                        "domain_suffix" to selectors.suffixes,
                        "domain_keyword" to selectors.keywords,
                        "domain_regex" to selectors.regexes,
                    )
                ),
                server, disableIPv6, race,
            )
        }
    }

    /** A DNS rule, or a logical one's sub-rule, that matches a rule-set. */
    private fun referencesRuleSet(rule: Any): Boolean =
        rule is JsonObject && (rule.contains("rule_set") || rule.array("rules").any(::referencesRuleSet))

    // "*." is rewritten to the queried name by the core; a family without an address is refused rather than passed
    // through, else the other family defeats the override (:936-957).
    private fun emitPredefinedFamily(rules: JsonArray, domain: String, addresses: List<String>, type: String) {
        if (addresses.isEmpty()) {
            rules.add(jsonObjectOf("domain" to domain, "action" to "predefined", "query_type" to type, "rcode" to "NXDOMAIN"))
            return
        }
        val answers = JsonArray()
        for (address in addresses) answers.add("*. IN $type $address")
        rules.add(jsonObjectOf("domain" to domain, "action" to "predefined", "query_type" to type, "rcode" to "NOERROR", "answer" to answers))
    }

    /**
     * appendDnsRoute (generate.cpp): the AAAA guard answers empty instead of falling through to another server. A role
     * with several servers ([DnsRace]) races them: one `evaluate` per member, then a `respond` per member and
     * definitive rcode, then a SERVFAIL on the same conditions.
     */
    private fun appendDnsRoute(rules: JsonArray, conditions: JsonObject, server: String, disableIPv6: Boolean, race: DnsRace) {
        if (disableIPv6) {
            val guard = conditions.copy()
            guard["query_type"] = JsonArray.of("AAAA")
            guard["action"] = "predefined"
            rules.add(guard)
        }
        val members = race.members[server].orEmpty()
        if (members.size < 2) {
            val route = conditions.copy()
            route["action"] = "route"
            route["server"] = server
            rules.add(route)
            return
        }
        // Evaluates precede the race rules: an armed race rule would hold back each later non-speculative evaluate.
        val prefix = "race${race.groups++}-"
        for ((i, member) in members.withIndex()) {
            val evaluate = conditions.copy()
            evaluate["action"] = "evaluate"
            evaluate["server"] = member
            evaluate["tag"] = "$prefix$i"
            rules.add(evaluate)
        }
        for (rcode in listOf("NOERROR", "NXDOMAIN")) {
            for (i in members.indices) {
                rules.add(jsonObjectOf("match_response" to "$prefix$i", "response_rcode" to rcode, "action" to "respond", "race" to true))
            }
        }
        // Held until every race rule missed; without it the query would fall through to a later rule's server.
        val fail = conditions.copy()
        fail["action"] = "predefined"
        fail["rcode"] = "SERVFAIL"
        rules.add(fail)
    }

    /** buildRouteSection (:1957-2146) for a structured route profile. */
    private fun buildRouteSection(state: BuildState, route: RouteProfile) {
        val sourceIndexes = ArrayList<Int>()
        val profileRules = getRouteRules(state, route, sourceIndexes)
        if (state.failed) return
        val mismatch = state.bridgeIngressMismatch()
        if (mismatch.isNotEmpty()) {
            state.error = mismatch
            return
        }
        val rules = JsonArray()
        val origins = state.routeRuleOrigins
        fun append(rule: JsonObject, kind: RouteRuleOriginKind, name: String = "") {
            rules.add(rule)
            origins.add(RouteRuleOrigin(kind, name = name))
        }
        // Bridge rules come first: what Xray hands back must reach its tailing hop before any other rule sees it.
        for (i in state.xrayToSingBridges.indices) {
            append(
                jsonObjectOf("inbound" to bridgeTagFor(state.singIngressTags, i), "action" to "route", "outbound" to state.singIngressTags[i]),
                RouteRuleOriginKind.XRAY_BRIDGE,
            )
        }
        append(jsonObjectOf("action" to "sniff"), RouteRuleOriginKind.SNIFF)
        if (settings.resolveDomainStrategy.isNotEmpty()) {
            append(
                jsonObjectOf("inbound" to JsonArray.of(Tags.MIXED_IN, captureInbound), "action" to "resolve", "strategy" to settings.resolveDomainStrategy),
                RouteRuleOriginKind.RESOLVE,
            )
        }
        append(jsonObjectOf("protocol" to "dns", "action" to "hijack-dns"), RouteRuleOriginKind.DNS_HIJACK)
        if (!state.forTest) {
            append(jsonObjectOf("inbound" to Tags.DNS_IN, "action" to "reject"), RouteRuleOriginKind.DNS_INBOUND_REJECT)
            excludedAppsRule()?.let { append(it, RouteRuleOriginKind.EXCLUDED_APPS) }
        }
        // The build copy lacks the disabled rules; an origin names a rule by its place in the stored profile.
        val storedIndexes = storedRules().map { it.index }
        for ((i, rule) in profileRules.withIndex()) {
            rules.add(rule)
            val source = sourceIndexes[i]
            origins.add(
                if (source < 0) RouteRuleOrigin(RouteRuleOriginKind.AD_BLOCK)
                else RouteRuleOrigin(RouteRuleOriginKind.PROFILE_RULE, storedIndexes.getOrElse(source) { source }, route.rules[source].name)
            )
        }
        val defaultOutbound = route.default_outbound_id
        val finalTag = when (defaultOutbound) {
            OutboundIds.BLOCK -> Tags.DIRECT
            OutboundIds.WARP_BYPASS -> if (ExitHop.wraps(settings)) Tags.WARP_BYPASS else Tags.PROXY
            else -> OutboundIds.toName(defaultOutbound)
        }
        // final still names the tunnel, but nothing may reach it unmatched.
        if (!state.forTest && state.vpnGateTags.contains(finalTag)) {
            // A hostname destination has no address for preferred_by to match until it is resolved.
            val gateResolve = jsonObjectOf("action" to "resolve")
            if (settings.resolveDomainStrategy.isNotEmpty()) gateResolve["strategy"] = settings.resolveDomainStrategy
            append(gateResolve, RouteRuleOriginKind.TUNNEL_GATE, finalTag)
            append(
                jsonObjectOf("preferred_by" to JsonArray.of(finalTag), "action" to "route", "outbound" to finalTag),
                RouteRuleOriginKind.TUNNEL_GATE,
                finalTag,
            )
            append(jsonObjectOf("action" to "reject"), RouteRuleOriginKind.TUNNEL_GATE, finalTag)
        }
        // A block default is a direct final that nothing reaches (:2064-2068, :2126-2128).
        if (defaultOutbound == OutboundIds.BLOCK) append(jsonObjectOf("action" to "reject"), RouteRuleOriginKind.BLOCK_FINAL)

        val routeObj = JsonObject()
        routeObj["rules"] = rules
        val ruleSets = buildRuleSetArray(state)
        routeObj["rule_set"] = ruleSets
        routeObj["final"] = finalTag
        // Remote sets without a client of their own download through final, or the proxy when that is direct: the lists'
        // hosts are often blocked themselves. No detour dials direct.
        if (ruleSets.any { it is JsonObject && it.string("type") == "remote" && !it.contains("http_client") }) {
            val httpDefault = jsonObjectOf("tag" to Tags.HTTP_DEFAULT)
            if (finalTag != Tags.DIRECT) httpDefault["detour"] = finalTag
            else if (proxyReachesInternet(state)) httpDefault["detour"] = Tags.PROXY
            state.coreConfig["http_clients"] = JsonArray.of(httpDefault)
            routeObj["default_http_client"] = Tags.HTTP_DEFAULT
        }
        if (settings.trafficStats) routeObj["find_process"] = true
        routeObj["default_domain_resolver"] = directDomainResolver(buildContext)
        if (settings.vpnMode) routeObj["auto_detect_interface"] = true
        state.coreConfig["route"] = routeObj
    }

    /** False for a tunnel to its own networks only, and for a direct outbound, to which the core refuses a detour. */
    private fun proxyReachesInternet(state: BuildState): Boolean {
        if (state.vpnGateTags.contains(Tags.PROXY)) return false
        val proxy = (state.outbounds.asSequence() + state.endpoints.asSequence())
            .firstOrNull { it is JsonObject && it.string("tag") == Tags.PROXY } as JsonObject? ?: return false
        return proxy.string("type") != "direct"
    }

    /**
     * get_route_rules(false, outboundMap) (RouteProfile.cpp:593-628) with get_rule_json (RouteRule.cpp:82-190): empty
     * rules ([RouteRule.isEmpty]) are skipped, custom ones with a log line, since one imported or restored without
     * conditions would catch all traffic; the adblock reject goes in front of the first rule stored as `route`, else last.
     * Endpoint rules are skipped (no auxiliary endpoints on Android), rule-level TLS spoof is dropped (D8), so is a
     * TLS fragment method or fallback delay the core would refuse (a restored value; the editor checks its own), and a
     * rule whose apps include unidentified ones, or that has both apps and package regexes, becomes a logical rule
     * ([RouteRule.toConfigJson]).
     */
    private fun getRouteRules(state: BuildState, route: RouteProfile, sourceIndexes: MutableList<Int>? = null): JsonArray {
        val out = JsonArray()
        var addedAdblock = false
        val stored = storedRules()
        for ((index, rule) in route.rules.withIndex()) {
            val type = RuleType.ofId(rule.type)
            if (type == RuleType.ENDPOINT_PREFERRED_BY) continue
            if (rule.isEmpty()) {
                if (type == RuleType.CUSTOM) {
                    val label = ruleLabel(rule, stored.getOrNull(index)?.index ?: index)
                    Logs.w("Skipping rule \"$label\" of routing profile \"${route.name}\": it has no match conditions")
                }
                continue
            }
            val json = rule.toConfigJson(state.prerequisites.outboundMap[rule.outbound_id])
            if (json.isEmpty()) {
                state.error = "Aborted generating routing section, an error has occurred"
                return out
            }
            var stripped = json.contains("tls_spoof")
            json.remove("tls_spoof")
            json.remove("tls_spoof_method")
            if (json.contains("tls_fragment_fallback_delay") && validDuration(json.string("tls_fragment_fallback_delay")).isEmpty()) {
                json.remove("tls_fragment_fallback_delay")
                stripped = true
            }
            if (json.contains("tls_fragment") && json.string("tls_fragment") !in TLS_FRAGMENT_METHODS) {
                json.remove("tls_fragment")
                stripped = true
            }
            // The core refuses a route-options rule left without options ("empty route option action").
            if (stripped && json.string("action") == "route-options" && ROUTE_OPTION_KEYS.none { json.contains(it) }) continue
            // By the stored action: the desktop keeps a bypass rule as bypass, so the reject goes after it there.
            if (!addedAdblock && settings.adblockEnable && json.string("action") == "route" && stored.getOrNull(index)?.value?.action != "bypass") {
                out.add(adblockRule())
                sourceIndexes?.add(-1)
                addedAdblock = true
            }
            out.add(json)
            sourceIndexes?.add(index)
        }
        if (!addedAdblock && settings.adblockEnable) {
            out.add(adblockRule())
            sourceIndexes?.add(-1)
        }
        return out
    }

    // no_drop: past 50 rejects in 30 s the core would silently drop instead, stalling ad-heavy pages on SYN retries.
    private fun adblockRule(): JsonObject =
        jsonObjectOf("action" to "reject", "no_drop" to true, "rule_set" to JsonArray.of(RuleSets.ADBLOCK_TAG))

    /**
     * buildRuleSetArray (:1916-1955): the profile's sets, then adblock; always present. No update_interval or
     * http_client, so the core refreshes each set every 24 h through route.default_http_client (`http-default`), as on
     * the desktop. A deferred start ([GeneratorSettings.deferRuleSets], Android-only)
     * adds an empty initial_path and a download through `proxy`.
     */
    private fun buildRuleSetArray(state: BuildState): JsonArray {
        val out = JsonArray()
        val sets = state.prerequisites.ruleSets
        for ((tag, url) in sets) out.add(remoteRuleSet(tag, url))
        if (settings.adblockEnable && !sets.containsKey(RuleSets.ADBLOCK_TAG)) {
            out.add(remoteRuleSet(RuleSets.ADBLOCK_TAG, RuleSets.mirrorLink(RuleSets.ADBLOCK_URL, settings.rulesetMirror)))
        }
        return out
    }

    private fun remoteRuleSet(tag: String, url: String): JsonObject {
        val format = RuleSets.urlFormat(url).ifEmpty { RuleSets.FORMAT_BINARY }
        val ruleSet = jsonObjectOf("type" to "remote", "tag" to tag, "format" to format, "url" to url)
        // bundledRuleSet (generate_route.cpp:280-302): the presets' sets ship with the app, so their first start needs
        // no download; the core reads initial_path only while it has no cached copy (rule_set_remote.go:97-140).
        val bundled = format == RuleSets.FORMAT_BINARY && tag in settings.bundledRuleSets
        if (bundled) ruleSet["initial_path"] = "$BUNDLED_RULE_SET_DIR/$tag.srs"
        if (settings.deferRuleSets) {
            // the updater fetches a set started from initial_path right away (rule_set_updater.go:45-50)
            if (!bundled) {
                ruleSet["initial_path"] = if (format == RuleSets.FORMAT_SOURCE) EMPTY_SOURCE_RULE_SET_PATH else EMPTY_RULE_SET_PATH
            }
            ruleSet["http_client"] = jsonObjectOf("detour" to Tags.PROXY)
        }
        return ruleSet
    }

    /** buildExperimentalSection (:2133-2155). */
    private fun buildExperimentalSection(state: BuildState) {
        if (state.forTest) return
        val experimental = JsonObject()
        if (settings.clashApiEnabled) {
            // An empty host would listen on every interface.
            var listenHost = settings.clashApiListen.trim().ifEmpty { "127.0.0.1" }
            if (listenHost.contains(':') && !listenHost.startsWith('[') && Validation.ip(listenHost.substringBefore('%'), Family.V6).isEmpty()) {
                listenHost = "[$listenHost]"
            }
            val clashApi = jsonObjectOf(
                "external_controller" to "$listenHost:${settings.clashApiPort}",
                "secret" to settings.clashApiSecret,
            )
            if (settings.clashApiExternalUi.isNotEmpty()) clashApi["external_ui"] = settings.clashApiExternalUi
            experimental["clash_api"] = clashApi
        }
        // enabled is unconditional: the same file backs the remote rule-set cache and the auto-selector's last pick.
        // FakeIP mappings are always kept: apps still dial the previous run's fake addresses (TTL 600 s) after a
        // restart, which Android does on every reload, and a fresh store does not know them.
        experimental["cache_file"] = jsonObjectOf(
            "enabled" to true,
            "store_fakeip" to (settings.dnsPersistCache || settings.fakeIp),
            "store_dns" to settings.dnsPersistCache,
        )
        state.coreConfig["experimental"] = experimental
    }

    /**
     * buildServicesSection (:2186-2212): the core builds the traffic tracker from the mere presence of an api service;
     * with a port it also serves the sing-box dashboard, the copy the app bundles and unpacks into [DASHBOARD_PATH]
     * before the start, like the desktop.
     */
    private fun buildServicesSection(state: BuildState) {
        if (state.forTest) return
        val dashboard = settings.apiPort > 0
        if (!dashboard && !settings.trafficStats) return
        val api = jsonObjectOf(
            "type" to "api",
            "listen" to "127.0.0.1",
            "listen_port" to if (dashboard) settings.apiPort else 0,
            "secret" to settings.apiSecret,
        )
        if (dashboard) {
            // Defaults to "*", i.e. any page the user visits could reach loopback.
            api["access_control_allow_origin"] = JsonArray.of("http://127.0.0.1:${settings.apiPort}")
            api["dashboard"] = jsonObjectOf("enabled" to true, "path" to DASHBOARD_PATH)
        }
        state.coreConfig["services"] = JsonArray.of(api)
    }

    /** buildXrayConfig (:2189-2221): one socks inbound and routing rule per Xray ingress, no dns object. */
    private fun buildXrayConfig(state: BuildState) {
        if (state.xrayOutbounds.isEmpty()) return
        state.isXrayNeeded = true
        if (state.xrayIngressTags.size != state.singToXrayBridges.size) {
            state.error = "xray ingress tags size does not match bridge count!"
            return
        }
        val inbounds = JsonArray()
        val routeRules = JsonArray()
        for (i in state.xrayIngressTags.indices) {
            val outboundTag = state.xrayIngressTags[i]
            val inboundTag = "$outboundTag-inbound"
            inbounds.add(xraySocksInbound(inboundTag, state.singToXrayBridges[i]))
            routeRules.add(jsonObjectOf("type" to "field", "inboundTag" to JsonArray.of(inboundTag), "outboundTag" to outboundTag))
        }
        // Only a custom Xray full config that ended a chain can already be in the slot.
        if (state.xrayConfig.isNotEmpty()) {
            mergeIntoXrayFullConfig(state, inbounds, routeRules)
            return
        }
        state.xrayConfig["log"] = jsonObjectOf(
            "loglevel" to settings.xrayLogLevel,
            "access" to if (settings.xrayLogLevel == "info") "" else "none",
        )
        state.xrayConfig["inbounds"] = inbounds
        state.xrayConfig["outbounds"] = state.xrayOutbounds
        state.xrayConfig["routing"] = jsonObjectOf("domainStrategy" to "AsIs", "rules" to routeRules)
    }

    /**
     * mergeIntoXrayFullConfig (generate_xray.cpp): the user's first outbound stays the default, and the bridge rules go
     * first so no user rule takes their traffic. The user's log and other keys are kept.
     */
    private fun mergeIntoXrayFullConfig(state: BuildState, inbounds: JsonArray, routeRules: JsonArray) {
        val config = state.xrayConfig
        val userInbounds = config.array("inbounds")
        val userOutbounds = config.array("outbounds")
        fun clash(generated: JsonArray, user: JsonArray): String {
            val userTags = user.mapTo(HashSet<String>()) { (it as? JsonObject)?.string("tag").orEmpty() }
            return generated.firstNotNullOfOrNull { item -> (item as? JsonObject)?.string("tag")?.takeIf { it in userTags } }.orEmpty()
        }
        for (tag in listOf(clash(inbounds, userInbounds), clash(state.xrayOutbounds, userOutbounds))) {
            if (tag.isEmpty()) continue
            state.error = vtr(R.string.xray_full_config_tag_clash, tag)
            return
        }
        val selectors = xrayTagSelectors(config)
        for (item in state.xrayOutbounds) {
            val tag = (item as? JsonObject)?.string("tag").orEmpty()
            val selector = selectors.firstOrNull { tag.startsWith(it) } ?: continue
            state.error = vtr(R.string.xray_full_config_selector_clash, selector, tag)
            return
        }
        for (item in inbounds) userInbounds.add(item)
        for (item in state.xrayOutbounds) userOutbounds.add(item)
        val routing = if (config.contains("routing")) config.obj("routing") else jsonObjectOf("domainStrategy" to "AsIs")
        val rules = routeRules.copy()
        for (rule in routing.array("rules")) rules.add(rule)
        routing["rules"] = rules
        config["inbounds"] = userInbounds
        config["outbounds"] = userOutbounds
        config["routing"] = routing
    }

    /** xrayTagSelectors (generate_xray.cpp): Xray picks these outbounds by tag prefix; a balancer's selector may also be one comma-separated string. */
    private fun xrayTagSelectors(config: JsonObject): List<String> {
        val selectors = ArrayList<String>()
        fun collect(value: Any?) {
            if (value is String) selectors.addAll(value.split(','))
            if (value is JsonArray) for (item in value) if (item is String) selectors.add(item)
        }
        for (balancer in config.obj("routing").array("balancers")) collect((balancer as? JsonObject)?.get("selector"))
        collect(config.obj("observatory")["subjectSelector"])
        collect(config.obj("burstObservatory")["subjectSelector"])
        return selectors
    }

    /** The first IPv4 tun address of a custom full config (:2316-2331). */
    private fun tunIPv4CidrOf(core: JsonObject): String? {
        for (item in core.array("inbounds")) {
            val inbound = item as? JsonObject ?: continue
            if (inbound.string("type") != "tun") continue
            val addresses = if (inbound.isString("address")) listOf(inbound.string("address")) else inbound.array("address").strings()
            val cidr = addresses.firstOrNull { it.isNotEmpty() && !it.contains(':') }
            if (cidr != null) return cidr
        }
        return null
    }

    companion object {
        /**
         * apiDashboardDir (generate.h:10-11), the api service's `dashboard.path` relative to the core's working dir;
         * not the Clash external_ui dir, which holds a different UI.
         */
        const val DASHBOARD_PATH = "sb-dashboard"

        /** The empty binary rule-set a deferred start begins uncached sets with, relative to the core's working dir. */
        const val EMPTY_RULE_SET_PATH = "empty-rule-set.srs"
        const val EMPTY_SOURCE_RULE_SET_PATH = "empty-rule-set.json"

        /** The unpacked bundled rule-sets (`<tag>.srs`), relative to the core's working dir. */
        const val BUNDLED_RULE_SET_DIR = "rule-sets"

        /** Root mode's hidden tun takes the default network's MTU: a connected socket's IP_MTU reports the route's. */
        private const val ROOT_HIDDEN_TUN_MTU = 1500

        /** The core's transparent listener of Root mode without an interface (Throne core/mobile). */
        const val ROOT_TPROXY_TYPE = "root_tproxy"

        private val SELECTOR_PREFIXES = listOf("ruleset:", "domain:", "suffix:", "keyword:", "regex:", "ip:")

        /**
         * The JSON fields of the fork's RawRouteOptionsActionOptions (option/rule_action.go). network_type is a match
         * condition there, not an option, so it never keeps a route-options rule from being empty.
         */
        private val ROUTE_OPTION_KEYS = listOf(
            "override_address", "override_port", "network_strategy", "fallback_delay", "udp_disable_domain_unmapping",
            "udp_connect", "udp_timeout", "tls_fragment", "tls_fragment_fallback_delay", "tls_spoof", "tls_spoof_method",
        )

        /** IsValidDuration (generate.cpp): the sing-box duration grammar ([Validation.duration]), not negative, e.g. `1m30s`. */
        @JvmStatic
        fun isValidDuration(text: String): Boolean = Validation.duration(text, Validation.DurationRule(Empty.Required)).isEmpty()
    }
}

/** ChainBuildMark (generate.cpp): what buildOutboundChain leaves behind, so a test batch can drop a profile whose chain failed halfway. */
private class ChainBuildMark(private val state: BuildState) {
    private val outbounds = state.outbounds.size
    private val endpoints = state.endpoints.size
    private val xrayOutbounds = state.xrayOutbounds.size
    private val xrayIngressTags = state.xrayIngressTags.size
    private val singIngressTags = state.singIngressTags.size
    private val singToXrayBridges = state.singToXrayBridges.size
    private val xrayToSingBridges = state.xrayToSingBridges.size
    private val dnsTunnelDomains = state.dnsTunnelDomains.size
    private val echResolvers = HashSet(state.echResolvers.keys)
    private val vpnEndpointTags = HashMap(state.vpnEndpointTags)
    private val vpnStrictTag = state.vpnStrictTag
    private val vpnGateTags = state.vpnGateTags.size
    private val xrayConfig = state.xrayConfig
    private val isXrayNeeded = state.isXrayNeeded

    private fun <T> truncate(list: MutableList<T>, size: Int) {
        while (list.size > size) list.removeAt(list.size - 1)
    }

    fun rollback() {
        state.outbounds.truncate(outbounds)
        state.endpoints.truncate(endpoints)
        state.xrayOutbounds.truncate(xrayOutbounds)
        truncate(state.xrayIngressTags, xrayIngressTags)
        truncate(state.singIngressTags, singIngressTags)
        truncate(state.singToXrayBridges, singToXrayBridges)
        truncate(state.xrayToSingBridges, xrayToSingBridges)
        truncate(state.dnsTunnelDomains, dnsTunnelDomains)
        state.echResolvers.keys.retainAll(echResolvers)
        state.vpnEndpointTags.clear()
        state.vpnEndpointTags.putAll(vpnEndpointTags)
        state.vpnStrictTag = vpnStrictTag
        truncate(state.vpnGateTags, vpnGateTags)
        state.xrayConfig = xrayConfig
        state.isXrayNeeded = isXrayNeeded
        state.error = ""
    }
}

/** What Root mode without an interface captures ([GeneratedConfig.rootTproxy]). */
class RootTproxyCapture(
    @JvmField val includePackages: List<String>,
    @JvmField val excludePackages: List<String>,
    /** The destinations left out of the capture, both families. */
    @JvmField val bypass: List<String>,
    @JvmField val ipv6: Boolean,
)

/** Records every profile id a build reads (buildProfileSink, generate.cpp:411-418). */
private class RecordingProfiles(private val inner: ProfileProvider) : ProfileProvider {
    val ids = LinkedHashSet<Long>()

    override fun get(id: Long): Outbound? = inner.get(id)?.also { ids.add(id) }

    override fun groupOf(id: Long): ProfileGroup? = inner.groupOf(id)
}

/** kChainStepSyntheticIdBase (generate.cpp): far below every sentinel id (-1, WarpHop.PROFILE_ID). */
private const val CHAIN_STEP_SYNTHETIC_ID_BASE = -2_000_000L

/**
 * TestBuildOptions (generate.cpp): [chainPrefix] numbers the candidates `<prefix>-<n>` from 1 instead of
 * `proxy-<profile id>`; without [validate] a candidate is not checked first and a failed build fails the whole box.
 */
private class TestBuildOptions(val chainPrefix: String? = null, val validate: Boolean = true) {
    companion object {
        val DEFAULT = TestBuildOptions()
    }
}
