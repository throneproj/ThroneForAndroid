package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.Protocols
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_METHODS
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.types.AutoSelector
import io.nekohasekai.sagernet.outbound.types.Chain
import io.nekohasekai.sagernet.outbound.types.Tailscale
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
 * inbounds, route_exclude_address_set, TLS spoof, extra cores and the L3 bridge.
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
     * The config for the started profile [profileId], wrapped in the landing / front proxy of its group
     * (generate.cpp:1815-1832). An auto-selector also builds each member with the landing / front proxy of the tracked
     * group it came from, the one its plan checked it against. The bridge ports go to [ports], which the box running the
     * config closes; without one they are leased for the build only.
     */
    @JvmOverloads
    fun build(profileId: Long, ports: PortLease? = null): GeneratedConfig = leased(ports) { buildLeased(profileId, it) }

    private inline fun <T> leased(ports: PortLease?, block: (PortLease) -> T): T =
        if (ports != null) block(ports) else PortLease().use(block)

    private fun buildLeased(profileId: Long, ports: PortLease): GeneratedConfig {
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
                tagToProfileId = emptyMap(),
                fullConfigs = emptyMap(),
                skipped = emptyMap(),
                tunIPv4Cidr = tunIPv4CidrOf(core),
                error = null,
                involvedProfileIds = reads.ids,
                trafficProfiles = mapOf(Tags.PROXY to setOf(profileId)),
            )
        }
        val route = routing.profile?.let(::routeProfileForBuild)
            ?: return GeneratedConfig.failure("Routing profile does not exist, try resetting the route profile in Routing Settings")

        val state = BuildState(forTest = false, ports)
        val chains = ChainBuilder(reads, buildContext, state, ExitHop.outbound(settings))
        val main = reads.startPath(profileId)
        // One plan serves the Xray decision and the build (the desktop plans twice, :446-452 and :1631).
        val plan = main.selector?.let { (id, selector) -> AutoSelectorPlanner(routing.selectors, clock, main.surround).plan(id, selector) }

        calculatePrerequisites(state, reads, main, route, plan)
        if (state.failed) return GeneratedConfig.failure(state.error)

        buildLogSection(state)
        buildNtpSection(state)
        buildCertificateSection(state)
        buildInboundSection(state)
        buildOutboundsSection(state, chains, reads, main, plan, route)
        if (state.failed) return GeneratedConfig.failure(state.error)
        buildDnsSection(state, useDnsObj = true)
        buildRouteSection(state, route)
        if (state.failed) return GeneratedConfig.failure(state.error)
        buildExperimentalSection(state)
        buildServicesSection(state)
        buildXrayConfig(state)
        if (state.failed) return GeneratedConfig.failure(state.error)

        val anyXray = state.isXrayNeeded || state.xrayFullConfigs.isNotEmpty()
        val (trafficProfiles, carriedTags) = countTraffic(state, main, plan)
        return GeneratedConfig(
            coreConfig = state.coreConfig.toCompact(),
            xrayConfig = if (state.isXrayNeeded) state.xrayConfig.toCompact() else null,
            needXray = state.isXrayNeeded,
            xrayDnsStrategy = if (anyXray) buildContext.xrayOutboundDomainStrategy() else "",
            xrayFullConfigs = ArrayList(state.xrayFullConfigs),
            tagToProfileId = emptyMap(),
            fullConfigs = emptyMap(),
            skipped = emptyMap(),
            tunIPv4Cidr = state.tunIPv4Cidr,
            error = null,
            involvedProfileIds = reads.ids,
            autoSelector = state.autoSelector,
            ruleSelectors = state.ruleSelectors.map { it.build },
            routeRuleOrigins = ArrayList(state.routeRuleOrigins),
            outboundNames = outboundNames(state, profile),
            trafficProfiles = trafficProfiles,
            carriedTags = carriedTags,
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
            if (id < 0 || tag in names) continue
            profiles.get(id)?.let { names[tag] = it.displayName() }
        }
        for (selector in state.ruleSelectors) {
            for ((tag, id) in selector.build.members) if (tag !in names) profiles.get(id)?.let { names[tag] = it.displayName() }
        }
        // No rule names these, but one of them may ask the user to sign in.
        for ((path, tag) in state.tunnels) if (tag !in names) profiles.get(path.first())?.let { names[tag] = it.displayName() }
        return names
    }

    /** The bytes that the core counts under one tag go through [path], exit first, and belong to the profiles [ids]. */
    private class Counted(val path: List<Long>, val ids: Set<Long>)

    /**
     * [GeneratedConfig.trafficProfiles] and [GeneratedConfig.carriedTags]. What Xray hops dial comes back into sing-box and
     * is counted once more there, which shows when it comes back into a VPN tunnel that a rule or a member names as well.
     * Behind WARP a selector's members share the exit's tag, which cannot tell them apart; behind hops of its own chain
     * their tags count for nobody.
     */
    private fun countTraffic(state: BuildState, main: StartPath, plan: AutoSelectorPlan?): Pair<Map<String, Set<Long>>, Set<String>> {
        fun carriers(path: List<Long>): List<String> =
            (1 until path.size).filter { profiles.get(path[it - 1])?.isXray() == true }.mapNotNull { state.tunnels[path.drop(it)] }

        val mainIds = profiles.pathOf(main.profileId).toSet() + main.profileId
        val counted = listOf(Tags.PROXY, Tags.WARP_BYPASS).associateWithTo(LinkedHashMap()) { Counted(main.hopIds, mainIds) }
        val selector = state.autoSelector
        val members = selector?.members.orEmpty().mapValues { (_, id) ->
            val hopIds = plan!!.hopIds(id)
            Counted(hopIds + main.hopIds.drop(main.hopIds.indexOf(selector!!.selectorId) + 1), mainIds + hopIds)
        }
        if (selector?.groupTag != Tags.CHAIN_SELECTOR) counted += members
        for (endpoint in state.routeEndpoints) {
            for ((tag, hopIds) in endpoint.tags) if (tag !in counted) counted[tag] = Counted(hopIds, hopIds.toSet() + endpoint.profileId)
        }
        for ((id, tag) in state.prerequisites.outboundMap) {
            if (id > 0 && tag !in counted) counted[tag] = Counted(profiles.startPath(id).hopIds, profiles.pathOf(id).toSet() + id)
        }
        for (rule in state.ruleSelectors) {
            val at = rule.path.hopIds.indexOf(rule.build.selectorId)
            // Behind a landing proxy the bytes count at that proxy, which cannot tell the members apart.
            if (at > 0) continue
            counted -= rule.build.groupTag
            for ((tag, id) in rule.build.members) {
                val hopIds = rule.plan.hopIds(id)
                if (tag !in counted) counted[tag] = Counted(hopIds + rule.path.hopIds.drop(1), (hopIds + rule.path.hopIds).toSet())
            }
        }
        if (selector != null && selector.groupTag != Tags.PROXY) {
            // The pick decides which tunnel counts the bytes again that `proxy` has counted, so such a one counts for nobody.
            members.values.forEach { counted -= carriers(it.path) }
            if (selector.groupTag in state.singIngressTags) counted -= members.keys
        }
        val carriedBy = HashMap<String, Counted>()
        for ((tag, own) in counted) carriers(own.path).firstNotNullOfOrNull(counted::get)?.let { carriedBy[tag] = it }
        return counted.mapValues { (tag, own) -> own.ids - carriedBy[tag]?.ids.orEmpty() } to carriedBy.keys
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
     * calculatePrerequisites (:542-745) minus the DNS-server hijack and extra cores: the exit check, the Xray decision,
     * the route outbounds, the rule-sets, the DNS site lists and the tun exclusions. The endpoints of the routing profile
     * are checked where they are built ([buildRouteEndpoints]).
     */
    private fun calculatePrerequisites(
        state: BuildState, reads: ProfileProvider, main: StartPath, route: RouteProfile, plan: AutoSelectorPlan?,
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
        state.proxyUsesXray = (main.hopIds + plan?.build.orEmpty().flatMap { plan!!.hopIds(it) }).any { id ->
            reads.get(id)?.let { it.isXray() || it.isXrayFullConfig() } == true
        }

        // Route outbounds (:580-618), each profile once (D12).
        for (id in route.usedOutboundIds()) {
            if (id < 0) continue
            // The started selector is what the rules' traffic goes through anyway.
            if (id == main.profileId && id == main.selector?.first) {
                pre.outboundMap[id] = pre.outboundMap.getValue(OutboundIds.WARP_BYPASS)
                continue
            }
            reads.routeOutboundProblem(id)?.let { problem ->
                val index = routing.profile?.rules.orEmpty().indexOfFirst { !it.disabled && it.outbound_id == id && it.usesOutbound() }
                val rule = routing.profile?.rules?.getOrNull(index)
                state.error = if (rule == null) problem.text
                else vtr(R.string.validation_route_rule_warning, ruleLabel(rule, index), problem.text)
                return
            }
            // Wrapped in its own group's landing / front, as when the profile is started on its own (a1d1229c).
            pre.routeChains[id] = reads.startPath(id)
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

        if (!settings.vpnMode) return
        // The kill switch lets nothing out around the tun and the core, so direct IPs reach the direct outbound (#2100).
        if (settings.enableTunRouting && !settings.killSwitch) pre.directIpCidrs.addAll(route.directIps())
        if (settings.bypassLan) {
            // sing-tun keeps an excluded range out of the tun entirely, so a rule aimed at one would never fire (#1741).
            val hijacked = route.hijackedIps()
            for (saved in settings.privateRanges) {
                if (saved.isBlank()) continue
                val range = DnsServers.routeExcludePrefix(saved)
                if (range.isEmpty()) {
                    Logs.w("Skipped the Tun private range \"${saved.trim()}\": it is not a valid IP address or CIDR.")
                    continue
                }
                if (!hijacked.overlaps(range)) pre.bypassedPrivateRanges.add(range)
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
                val listed = routing.catalog.urlOf(entry)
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
     * prefix `proxy-<profile id>` whose ingress tag, `proxy-<profile id>-0` or the tunnel of an earlier one that it is,
     * is reported in [GeneratedConfig.outboundTags]. The desktop numbers candidates per build instead; ids keep the
     * tags of builds that test at once (a failed probe's halves) apart, as the core's result buffers are process-wide.
     * There is no `proxy` tag, no inbounds except the Xray -> sing-box bridges, no experimental or services section, and
     * the DNS falls through to dns-direct. Xray candidates share one Xray config; custom Xray full configs each get
     * their own instance ([GeneratedConfig.xrayFullConfigs]). The bridge ports go to [ports] as in [build].
     */
    @JvmOverloads
    fun buildTest(profileIds: List<Long>, ports: PortLease? = null): GeneratedConfig = leased(ports) { buildTestLeased(profileIds, it) }

    /**
     * The scan probe box of BuildScanTestConfig (generate_test.cpp): candidates built under `scan-<n>` without the
     * candidate check, since the scan validated its base once, and without the NTP client, whose server a start waits
     * for: the finder has little time. The scan's synthetic clones have no group.
     */
    @JvmOverloads
    fun buildScanTest(profileIds: List<Long>, ports: PortLease? = null): GeneratedConfig =
        leased(ports) { buildTestLeased(profileIds, it, TestBuildOptions(chainPrefix = "scan", validate = false, ntp = false)) }

    /**
     * BuildChainStepTestConfig (generate.cpp): the chain editor's unsaved [hops], top first, as synthetic chains behind
     * the front proxy of [group]: hop i alone (from the second hop on) and hops 0..i in sequence, then the group's
     * landing proxy alone and after every hop. They take ids from -2000000 down and are built under `step-<n>`
     * without the candidate check or the group hops; a hop that fails IsValid is not probed and ends the sequence.
     */
    @JvmOverloads
    fun buildChainStepTest(hops: List<Long>, group: ProfileGroup?, ports: PortLease? = null): ChainStepBuild {
        if (hops.isEmpty()) return ChainStepBuild(error = vtr(R.string.chain_step_no_hops))
        group?.let(profiles::groupProxyProblem)?.let { return ChainStepBuild(error = it) }
        val front = group?.frontProxyId?.takeIf { it > 0 } ?: -1L
        val landing = group?.landingProxyId?.takeIf { it > 0 } ?: -1L
        val involved = hops + listOf(front, landing).filter { it > 0 }
        for (id in involved) {
            val refusal = when (HopKind.of(profiles.get(id))) {
                HopKind.Missing -> R.string.chain_step_hop_missing
                HopKind.XrayFullConfig -> R.string.chain_step_untestable
                HopKind.AutoSelector -> R.string.chain_step_selector
                else -> continue
            }
            return ChainStepBuild(error = vtr(refusal))
        }
        if (involved.any { profiles.runsNode(listOf(it)) }) return ChainStepBuild(error = vtr(R.string.test_skip_node))
        val top = profiles.get(hops.first())
        if (front > 0 && front != hops.first() && HopKind.of(top) == HopKind.Direct) {
            val name = top?.displayName().orEmpty()
            return ChainStepBuild(error = vtr(R.string.validation_group_behind_front, name, group?.name.orEmpty()))
        }
        return leased(ports) { lease ->
            val checker = ChainBuilder(profiles, buildContext.copy(buildingTestConfig = true), BuildState(forTest = true, lease))
            val rejected = rejectedMembers(checker, profiles, involved.associateWith(::listOf))
            for ((id, reason) in rejected) Logs.w("Invalid ent ${profiles.get(id)?.name.orEmpty()}: $reason")
            if (front in rejected || landing in rejected) return ChainStepBuild(error = vtr(R.string.chain_step_group_proxy_invalid))
            val invalidHops = hops.indices.filterTo(LinkedHashSet<Int>()) { hops[it] in rejected }
            val hasLanding = landing > 0

            val overrides = HashMap<Long, Outbound>()
            val probes = LinkedHashMap<Long, ChainStepProbe>()
            var nextId = CHAIN_STEP_SYNTHETIC_ID_BASE
            fun addProbe(topFirst: List<Long>, probe: ChainStepProbe) {
                val chain = Chain()
                if (front > 0 && front != topFirst.first()) chain.list.add(front)
                chain.list.addAll(topFirst)
                val id = nextId--
                overrides[id] = chain
                probes[id] = probe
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
                if (pathValid) addProbe(if (landing == hops.last()) hops else hops + landing, ChainStepProbe(hops.size, alone = false))
            }
            if (probes.isEmpty()) return ChainStepBuild(invalidHops = invalidHops, hasLanding = hasLanding)

            // The synthetic chains have no group: the proxies of the edited chain's group are hops of theirs.
            val probed = object : ProfileProvider by profiles {
                override fun get(id: Long): Outbound? = overrides[id] ?: profiles.get(id)
            }
            val build = ConfigGenerator(probed, settings, buildContext, routing, clock)
                .buildTestLeased(probes.keys.toList(), lease, TestBuildOptions(chainPrefix = "step", validate = false))
            if (!build.ok) return ChainStepBuild(error = build.error.orEmpty(), invalidHops = invalidHops, hasLanding = hasLanding)
            val tagToProbe = LinkedHashMap<String, ChainStepProbe>()
            val vpnEndpointTags = ArrayList<String>()
            for ((tag, id) in build.tagToProfileId) {
                probes[id]?.let { tagToProbe[tag] = it }
                if (probed.exitsThroughVpn(id)) vpnEndpointTags.add(tag)
            }
            ChainStepBuild("", build, tagToProbe, invalidHops, vpnEndpointTags, hasLanding)
        }
    }

    private fun buildTestLeased(
        profileIds: List<Long>, ports: PortLease, options: TestBuildOptions = TestBuildOptions.DEFAULT,
    ): GeneratedConfig {
        val ctx = buildContext.copy(buildingTestConfig = true)
        val state = BuildState(forTest = true, ports)
        val chains = ChainBuilder(profiles, ctx, state)
        buildLogSection(state)
        buildCertificateSection(state)
        if (options.ntp) buildNtpSection(state)

        val tagToProfileId = LinkedHashMap<String, Long>()
        val fullConfigs = LinkedHashMap<Long, String>()
        val skipped = LinkedHashMap<Long, Refusal>()
        // A repeated candidate would repeat its id-derived tags.
        for (id in profileIds.distinct()) {
            val skip = testSkip(id, chains, options.validate)
            if (skip != null) {
                skipped[id] = skip
                continue
            }
            val custom = profiles.get(id)?.let(TypeAccess::asCustom)
            if (custom != null && custom.isFullConfig()) {
                // Passed through as its own config without the ports a running box may hold.
                val obj = custom.configObject()
                obj["inbounds"] = JsonArray()
                obj.remove("services")
                obj.obj("experimental").obj("clash_api").remove("external_controller")
                fullConfigs[id] = obj.toCompact()
                continue
            }
            val own = profiles.hopsOf(id)
            val prefix = options.chainPrefix?.let { hopTag(it, tagToProfileId.size + 1) } ?: "${Tags.TEST_CHAIN_PREFIX}-$id"
            val tag = chains.buildOutboundChain(ChainRequest(profiles.groupOf(id)?.wrap(own) ?: own, prefix, taken = tagToProfileId.keys))
            if (state.failed) return GeneratedConfig.failure(state.error)
            tagToProfileId[tag] = id
        }
        buildDnsSection(state, useDnsObj = false)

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
        val xrayDnsStrategy = if (state.isXrayNeeded || state.xrayFullConfigs.isNotEmpty()) ctx.xrayOutboundDomainStrategy() else ""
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
            xrayFullConfigs = ArrayList(state.xrayFullConfigs),
            tagToProfileId = tagToProfileId,
            fullConfigs = fullConfigs,
            skipped = skipped,
            tunIPv4Cidr = null,
            error = null,
        )
    }

    /**
     * Why a test leaves profile [id] out, null when it is built; without [validate] only what no box can hold. The
     * proxies of its group and the global fragment settings fail every other profile the same way, so they are no
     * fault of this one.
     */
    private fun testSkip(id: Long, chains: ChainBuilder, validate: Boolean): Refusal? {
        val outbound = profiles.get(id) ?: return Refusal("Profile does not exist")
        if (outbound.invalid) return Refusal("Unsupported profile type: ${outbound.type}")
        if (outbound.type == "autoselector") return Refusal("Skipping auto selector conf (test its members instead)")
        val own = profiles.hopsOf(id)
        if (outbound.type == "chain") {
            val kinds = own.map { HopKind.of(profiles.get(it)) }
            if (HopKind.XrayFullConfig in kinds) return Refusal("Skipping chain with an Xray full config hop (cannot test)")
            if (HopKind.AutoSelector in kinds) return Refusal("Skipping chain with an auto selector hop (test its members instead)")
            if (HopKind.Unsupported in kinds) return Refusal(HopProblem.Unsupported.text)
        }
        val group = profiles.groupOf(id)
        if (profiles.runsNode(group?.wrap(own) ?: own)) return Refusal(vtr(R.string.test_skip_node))
        if (!validate || TypeAccess.isCustomFullConfig(outbound)) return null
        profiles.pathProblem(id, group)?.let { return it }
        val error = chains.buildError(own)
        if (error.isNotEmpty()) return Refusal(error, if (error == chains.fragmentError) Fault.Around else Fault.Profile)
        val around = chains.groupError(group).ifEmpty { chains.handshakeError((group?.wrap(own) ?: own).last()) }
        return around.ifEmpty { null }?.let { Refusal(it, Fault.Around) }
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
            // The core's own default, whose name it looks up only when it is written here.
            "server" to settings.ntpServer.ifEmpty { "time.apple.com" },
            "server_port" to settings.ntpServerPort,
        )
        // Without a detour the core dials directly; it refuses one to a direct outbound that has no setting.
        if (settings.ntpOutbound == Tags.PROXY && !state.forTest) ntp["detour"] = Tags.PROXY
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
            // The route rule drops a bare IPv6's zone (Prefixable), so the exclusion must too; anything unparsable fails that rule anyway.
            for (item in pre.directIpCidrs) {
                var text = item.trim()
                val zone = text.indexOf('%')
                if (zone > 0 && text.substring(0, zone).contains(':') && !text.contains('/')) text = text.substring(0, zone)
                DnsServers.routeExcludePrefix(text).takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
        if (!tunSubnets) return excluded
        excluded = Cidrs.subtract(excluded, settings.tunIPv4Cidr)
        if (settings.ipv6Enabled) excluded = Cidrs.subtract(excluded, settings.tunIPv6Cidr)
        return excluded
    }

    /**
     * buildOutboundsSection (:1795-1911): the main chain (WARP in front of it while WARP is the exit), built around its
     * auto-selector if it has one, one chain per route outbound, the endpoints of the routing profile, then bridges and
     * `direct`.
     */
    private fun buildOutboundsSection(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, main: StartPath, plan: AutoSelectorPlan?, route: RouteProfile,
    ) {
        reads.pathProblem(main.profileId, main.group)?.let {
            state.error = it.text
            return
        }
        val warpWrap = ExitHop.wraps(settings)
        val hopIds = if (warpWrap) listOf(WarpHop.PROFILE_ID) + main.hopIds else main.hopIds
        if (main.selector != null && plan != null) {
            buildChainAroundSelector(state, chains, reads, hopIds, main.selector.first, main.selector.second, plan, warpWrap)
        } else {
            chains.buildOutboundChain(ChainRequest(hopIds, Tags.MAIN_CHAIN_PREFIX, includeProxy = true, warpWrap = warpWrap))
        }
        if (state.failed) return
        state.tailscaleDns = tailscaleDns(state, reads, main)

        // A chain takes as many suffixes as it has hops.
        var routeSuffix = 0
        val ruleSelectors = ArrayList<Pair<StartPath, Int>>()
        for ((id, path) in state.prerequisites.routeChains) {
            val hops = path.hopIds
            if (path.selector != null) {
                ruleSelectors.add(path to routeSuffix)
            } else {
                state.prerequisites.outboundMap[id] = chains.buildOutboundChain(
                    ChainRequest(hops, Tags.ROUTE_CHAIN_PREFIX, link = hops.size > 1, startSuffix = routeSuffix),
                )
                if (state.failed) return
            }
            routeSuffix += hops.size
        }
        // Last, to share the tunnels they have in common with every other path.
        for ((path, suffix) in ruleSelectors) {
            state.prerequisites.outboundMap[path.profileId] = buildRuleSelector(state, chains, reads, path, suffix)
            if (state.failed) return
        }
        buildRouteEndpoints(state, chains, reads, main, plan, route)
        if (state.failed) return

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

    /** noteExitEndpoint (generate_outbounds.cpp): the path ends in the landing proxy of the group or else in the profile's own exit. */
    private fun tailscaleDns(state: BuildState, reads: ProfileProvider, main: StartPath): JsonObject? {
        val exits = listOfNotNull(reads.hopsOf(main.profileId).firstOrNull(), main.group?.landingProxyId)
        return exits.mapNotNull { id ->
            val node = reads.get(id) as? Tailscale ?: return@mapNotNull null
            jsonObjectOf(
                "type" to node.type,
                "tag" to Tags.DNS_TAILSCALE,
                "endpoint" to state.tunnels.getValue(main.hopIds.drop(main.hopIds.indexOf(id))),
                "accept_default_resolvers" to node.globalDNS,
            )
        }.lastOrNull()
    }

    /**
     * The VPNs that the routing profile starts next to the profile, as `aux-<n>`: no outbound dials through them, the
     * route rules send them what they claim. None shares a hop with the started profile, the outbounds of the rules or
     * another endpoint, since a server drops the older one of two connections of the same VPN profile.
     */
    private fun buildRouteEndpoints(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, main: StartPath, plan: AutoSelectorPlan?, route: RouteProfile,
    ) {
        if (route.endpointIds.isEmpty()) return
        val used = main.hopIds.toHashSet()
        for (path in state.prerequisites.routeChains.values) used.addAll(path.hopIds)
        for (selector in listOfNotNull(plan) + state.ruleSelectors.map { it.plan }) {
            // Its members may be hops of an endpoint, the proxies of their groups not.
            for (id in selector.build) used.addAll(selector.hopIds(id) - id)
        }
        val outboundMap = state.prerequisites.outboundMap
        val usedByEndpoints = HashSet<Long>()
        var suffix = 0
        for (id in route.endpointIds) {
            fun fail(text: Int, name: String) {
                state.error = vtr(text, name)
            }

            val name = reads.get(id)?.displayTypeAndName() ?: return fail(R.string.validation_route_endpoint_missing, id.toString())
            val hopIds = reads.hopsOf(id)
            if (hopIds.isEmpty()) return fail(R.string.validation_route_endpoint_empty, name)
            val hops = hopIds.map { reads.get(it) ?: return fail(R.string.validation_route_endpoint_hop_missing, name) }
            if (!Protocols.isVpnEndpoint(hops.first().type)) return fail(R.string.validation_route_endpoint_not_vpn, name)
            for ((at, hop) in hops.withIndex()) {
                when (HopKind.of(hop)) {
                    HopKind.SingBox, HopKind.Direct -> Unit
                    HopKind.Xray -> return fail(R.string.validation_route_endpoint_xray, name)
                    HopKind.Missing, HopKind.Unsupported -> return fail(R.string.validation_route_endpoint_empty, name)
                    else -> return fail(R.string.validation_route_endpoint_hop_kind, name)
                }
                if (hopIds[at] in used) return fail(R.string.validation_route_endpoint_used, hop.displayTypeAndName())
                if (!usedByEndpoints.add(hopIds[at])) return fail(R.string.validation_route_endpoint_twice, hop.displayTypeAndName())
            }
            outboundMap[id] = chains.buildOutboundChain(ChainRequest(hopIds, Tags.ENDPOINT_PREFIX, link = hops.size > 1, startSuffix = suffix))
            if (state.failed) return
            suffix += hops.size
            val tags = linkedMapOf(outboundMap.getValue(id) to hopIds)
            if (id in route.innerHopEndpointIds) {
                for (at in 1 until hops.size) {
                    // Only a VPN claims addresses that a rule can send it.
                    if (!Protocols.isVpnEndpoint(hops[at].type)) continue
                    val path = hopIds.drop(at)
                    val tag = state.tunnels.getValue(path)
                    state.collectVpnEndpoint(tag, hops[at])
                    outboundMap[hopIds[at]] = tag
                    tags[tag] = path
                }
            }
            state.routeEndpoints.add(RouteEndpoint(id, tags))
        }
        val tags = state.routeEndpoints.flatMap { it.tags.keys }
        val ruled = route.rules.filter { it.type == RuleType.ENDPOINT_PREFERRED_BY.id }.mapNotNull { outboundMap[it.outbound_id] }
        state.endpointTags = (ruled.filter { it in tags } + tags).distinct()
    }

    /** SelectorGroupRequest (generate.cpp) without the traffic crediting, which is in [countTraffic]. */
    private class SelectorGroupRequest(
        val groupTag: String,
        /** Every member dials through this outbound; empty when they are dialed directly. */
        val upstreamTag: String,
        val upstreamIds: List<Long>,
        val upstreamResolvesViaDns: Boolean,
        val memberPrefix: String = Tags.POOL_CHAIN_PREFIX,
        /** Only routing rules use it: the core looks for working members on its own, and with none its rules block. */
        val forRule: Boolean = false,
    ) {
        /** Set when a member's outermost hop looks hostnames up via DNS rules. */
        var headsResolveViaDns = false
    }

    /**
     * buildChainAroundSelector (generate.cpp): a path with an auto-selector hop. The hops that dial in front of the
     * selector are built once as `upstream-<n>`, which every member's chain detours into; the hops it is the way out of,
     * WARP among them, are the main chain, whose last hop detours into the group. The group is `auto-selector`, or
     * `proxy` / `warp-bypass` when nothing but WARP is behind it.
     */
    private fun buildChainAroundSelector(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, hopIds: List<Long>, selectorId: Long,
        selector: AutoSelector, plan: AutoSelectorPlan, warpWrap: Boolean,
    ) {
        val at = hopIds.indexOf(selectorId)
        val exitIds = hopIds.subList(0, at)
        val upstreamIds = hopIds.subList(at + 1, hopIds.size)
        var upstreamTag = ""
        var upstreamResolvesViaDns = false
        if (upstreamIds.isNotEmpty()) {
            upstreamTag = chains.buildOutboundChain(ChainRequest(upstreamIds, Tags.SELECTOR_UPSTREAM_PREFIX))
            if (state.failed) return
            upstreamResolvesViaDns = reads.get(upstreamIds.first())?.let(chains::resolvesHostnamesViaDnsRules) == true
        }

        val onlyWarp = exitIds == listOf(WarpHop.PROFILE_ID)
        val groupTag = when {
            exitIds.isEmpty() -> Tags.PROXY
            onlyWarp -> Tags.WARP_BYPASS
            else -> Tags.CHAIN_SELECTOR
        }
        val request = SelectorGroupRequest(groupTag, upstreamTag, upstreamIds, upstreamResolvesViaDns)
        state.autoSelector = buildAutoSelectorGroup(state, chains, reads, selector, selectorId, plan, request) ?: return
        if (exitIds.isEmpty()) return
        chains.buildOutboundChain(
            ChainRequest(
                exitIds, Tags.MAIN_CHAIN_PREFIX, includeProxy = true, warpWrap = warpWrap,
                tailDetour = groupTag, tailIds = hopIds.drop(at), tailResolvesViaDns = request.headsResolveViaDns,
            ),
        )
    }

    /**
     * buildChainAroundSelector for the auto selector of a routing rule: the proxies of its group are built as `route-<n>`
     * from [suffix] on, the landing one first, then the group, then the front one. Returns the tag that the rules name.
     */
    private fun buildRuleSelector(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, path: StartPath, suffix: Int,
    ): String {
        val (selectorId, selector) = path.selector!!
        val plan = AutoSelectorPlanner(routing.selectors, clock, path.surround).planForRule(selectorId, selector)
        if (routing.ruleTest) plan.build = plan.build.take(AutoSelector.RULE_POOL_SIZE)
        val at = path.hopIds.indexOf(selectorId)
        val exitIds = path.hopIds.subList(0, at)
        val upstreamIds = path.hopIds.subList(at + 1, path.hopIds.size)
        val groupTag = hopTag(Tags.ROUTE_CHAIN_PREFIX, suffix + at)
        var upstreamTag = ""
        if (upstreamIds.isNotEmpty()) {
            upstreamTag = chains.buildOutboundChain(ChainRequest(upstreamIds, Tags.ROUTE_CHAIN_PREFIX, startSuffix = suffix + at + 1))
            if (state.failed) return groupTag
        }
        val request = SelectorGroupRequest(
            groupTag, upstreamTag, upstreamIds,
            upstreamResolvesViaDns = upstreamIds.firstOrNull()?.let(reads::get)?.let(chains::resolvesHostnamesViaDnsRules) == true,
            memberPrefix = "$groupTag-${Tags.POOL_CHAIN_PREFIX}",
            forRule = true,
        )
        val build = buildAutoSelectorGroup(state, chains, reads, selector, selectorId, plan, request) ?: return groupTag
        state.ruleSelectors.add(RuleSelector(path, plan, build))
        if (exitIds.isEmpty()) return groupTag
        return chains.buildOutboundChain(
            ChainRequest(
                exitIds, Tags.ROUTE_CHAIN_PREFIX, startSuffix = suffix,
                tailDetour = groupTag, tailIds = path.hopIds.drop(at), tailResolvesViaDns = request.headsResolveViaDns,
            ),
        )
    }

    /**
     * buildAutoSelectorGroup (:1622-1776): per member of the plan's build its chain ([AutoSelectorPlan.hopIds]) under
     * `pool-<i>` (ingress `pool-<i>-0`, or the tunnel of an earlier one that it is), custom Xray full configs each in its
     * own instance, then the core `auto-selector` outbound [SelectorGroupRequest.groupTag] over the members with the warm
     * health of fresh results and the pin. Through an upstream every member chain detours into it and no warm health is
     * passed on. Null when it fails the start.
     */
    private fun buildAutoSelectorGroup(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, selector: AutoSelector, selectorId: Long,
        plan: AutoSelectorPlan, request: SelectorGroupRequest,
    ): AutoSelectorBuild? {
        val groupTag = request.groupTag
        fun withoutMembers(reason: String, rejected: Map<Long, String> = emptyMap()): AutoSelectorBuild? {
            if (!request.forRule) {
                state.error = reason
                return null
            }
            Logs.w("[Auto selector] The routing rules that use \"${selector.displayName()}\" block their traffic: $reason")
            state.outbounds.add(jsonObjectOf("type" to "block", "tag" to groupTag))
            return AutoSelectorBuild(
                groupTag, selectorId, members = emptyMap(), memberIds = emptyList(), rejected = rejected,
                carriers = plan.carriers, intervalSec = selector.intervalSec, forRule = true,
            )
        }
        if (!plan.ok) return withoutMembers(plan.error)
        val viaUpstream = request.upstreamTag.isNotEmpty()

        // One member the core rejects fails the whole group's start, so drop it instead.
        val rejected = rejectedMembers(chains, reads, plan.build.associateWith(plan::hopIds), direct = !viaUpstream)
        val plannedMembers = ArrayList<Pair<SelectorMember, List<Long>>>()
        for (id in plan.build) {
            if (id in rejected) continue
            val member = plan.member(id) ?: continue
            if (reads.get(id) == null) continue
            val hopIds = plan.hopIds(id)
            if (reads.get(hopIds.first())?.let(chains::resolvesHostnamesViaDnsRules) == true) request.headsResolveViaDns = true
            plannedMembers.add(member to hopIds)
        }
        val builtAt = clock()
        val warm = JsonArray()
        var pinnedTag = ""
        val memberTags = JsonArray()
        val tierTags = List(if (selector.prioritized) selector.tiers.size else 0) { JsonArray() }
        val members = LinkedHashMap<String, Long>()
        val memberIds = ArrayList<Long>(plannedMembers.size)
        var heavy = 0
        for ((idx, planned) in plannedMembers.withIndex()) {
            val (member, hopIds) = planned
            // Each takes a tunnel of its own, or a local port and a place in the Xray sidecar.
            if (request.forRule && hopIds.any { id -> reads.get(id)?.let { it.isXray() || it.isXrayFullConfig() || it.isEndpoint() } == true } &&
                hopIds + request.upstreamIds !in state.tunnels && ++heavy > AutoSelector.MAX_BUILD_LIMIT
            ) continue
            memberIds.add(member.id)
            val tag = chains.buildOutboundChain(
                ChainRequest(
                    hopIds, hopTag(request.memberPrefix, idx),
                    tailDetour = request.upstreamTag, tailIds = request.upstreamIds, tailResolvesViaDns = request.upstreamResolvesViaDns,
                ),
            )
            if (state.failed) return null
            if (member.id == selector.pinnedID) pinnedTag = tag
            // A tunnel that an earlier member is as well.
            if (tag in members) continue
            memberTags.add(tag)
            // Members matching no tier stay unlisted: the core ranks them after the last tier.
            plan.tierOf[member.id]?.let { tier -> if (tier >= 0 && tier < tierTags.size) tierTags[tier].add(tag) }
            members[tag] = member.id
            // A direct result does not describe a member reached through the upstream.
            if (!viaUpstream && AutoSelectorPlanner.hasLatencyResult(member.latency) && member.latencyAt > 0) {
                val age = builtAt - member.latencyAt
                if (age >= 0 && age <= AutoSelectorPlanner.resultValiditySecs(member.latency)) {
                    // rtt 0 is how the core reads "known bad" rather than "never measured".
                    warm.add(jsonObjectOf("tag" to tag, "rtt" to (if (member.latency > 0) member.latency else 0), "age" to age))
                }
            }
        }
        if (heavy > AutoSelector.MAX_BUILD_LIMIT) {
            Logs.w(
                "[Auto selector] Left out ${heavy - AutoSelector.MAX_BUILD_LIMIT} profiles of \"${selector.displayName()}\": routing rules " +
                    "run at most ${AutoSelector.MAX_BUILD_LIMIT} tunnels and Xray profiles of one selector."
            )
        }
        if (memberTags.isEmpty()) {
            val reason = vtr(R.string.autosel_error_no_members) + (rejected.values.firstOrNull()?.let { ": $it" } ?: "")
            return withoutMembers(reason, rejected)
        }

        val keptUp = if (request.forRule) minOf(memberTags.size, AutoSelector.RULE_POOL_SIZE) else memberTags.size
        val group = jsonObjectOf(
            "type" to "auto-selector",
            "tag" to groupTag,
            "outbounds" to memberTags,
            "url" to selector.testURL.ifEmpty { settings.testUrl },
            "interval" to "${selector.intervalSec}s",
            "bench_interval" to "${selector.benchIntervalSec(keptUp)}s",
            "watch_interval" to "${selector.watchIntervalSec}s",
            "active_size" to selector.activeSize,
            "sampling" to AutoSelector.SAMPLING,
            "tolerance" to selector.toleranceMs,
            "expected" to selector.expected,
            "dial_retries" to AutoSelector.DIAL_RETRIES,
            "interrupt_exist_connections" to selector.interruptOnSwitch,
        )
        if (request.forRule) {
            group["pool_size"] = AutoSelector.RULE_POOL_SIZE
            group["idle_timeout"] = "${AutoSelector.RULE_IDLE_MINS}m"
        }
        if (warm.isNotEmpty()) group["warm"] = warm
        if (pinnedTag.isNotEmpty()) group["pinned"] = pinnedTag
        if (selector.maxRTTms > 0) group["max_rtt"] = "${selector.maxRTTms}ms"
        // Never the latency test URL: that one is fetched through the proxy and is routinely blocked directly.
        val connectivityUrl = selector.connectivityURL.ifEmpty { settings.directTestUrl }
        if (connectivityUrl.isNotEmpty()) group["connectivity_url"] = connectivityUrl
        if (settings.urlTestCheckStall) group["stall_check"] = true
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
        return AutoSelectorBuild(
            groupTag = groupTag,
            selectorId = selectorId,
            members = members,
            memberIds = memberIds,
            rejected = rejected,
            carriers = plan.carriers,
            intervalSec = selector.intervalSec,
            tierLabels = if (selector.prioritized) (0..selector.tiers.size).map(selector::tierLabel) else emptyList(),
            upstream = viaUpstream,
            forRule = request.forRule,
        )
    }

    /**
     * invalidProfileIDs (:1602-1620): the profiles of [paths] (id to the hops of its path) with a path that cannot be
     * built, or that the core check of [RoutingInput.memberCheck] refuses. [direct]: the last hop of a path is dialed
     * directly, not through an upstream.
     */
    private fun rejectedMembers(
        chains: ChainBuilder, reads: ProfileProvider, paths: Map<Long, List<Long>>, direct: Boolean = true,
    ): Map<Long, String> {
        val rejected = LinkedHashMap<Long, String>()
        val valid = ArrayList<Pair<Long, Outbound>>()
        for ((id, hopIds) in paths) {
            val outbound = reads.get(id) ?: continue
            val error = scanHops(hopIds.map { HopKind.of(reads.get(it)) }).problem?.text
                ?: chains.buildError(hopIds).ifEmpty { if (direct) chains.handshakeError(hopIds.last()) else "" }
            if (error.isNotEmpty() && error != chains.fragmentError) rejected[id] = error else valid.add(id to outbound)
        }
        val check = routing.memberCheck ?: return rejected
        if (valid.isNotEmpty()) rejected.putAll(check.rejected(valid, buildContext))
        return rejected
    }

    /**
     * buildDNSSection (:873-1114) without the extra-core and DNS-server hijack rules. The DNS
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
            state.tailscaleDns?.let { server ->
                // Its control servers are what brings the node up that dns-remote dials through.
                val control = jsonObjectOf(
                    "domain" to JsonArray.of("controlplane.tailscale.com", "login.tailscale.com", "log.tailscale.io"),
                    "domain_suffix" to JsonArray.of("tailscale.com", "tailscale.net", "tailscale.io"),
                )
                appendDnsRoute(rules, control, Tags.DNS_DIRECT, false, race)
                servers.add(server)
                val names = JsonArray.of("ts.net", "tailscale.net")
                rules.add(jsonObjectOf("domain_suffix" to names, "action" to "route", "server" to Tags.DNS_TAILSCALE))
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
            val byPriority = (state.endpointTags.filter { it in state.vpnEndpointTags } + state.vpnEndpointTags.keys).distinct()
            for (endpointTag in byPriority) {
                // The exit's own node has its server and rules above.
                if (endpointTag == state.tailscaleDns?.string("endpoint")) continue
                val type = state.vpnEndpointTags.getValue(endpointTag)
                val dnsTag = "${Tags.DNS_VPN_PREFIX}-$endpointTag"
                val server = jsonObjectOf("tag" to dnsTag, "type" to type, "endpoint" to endpointTag)
                // Its route rule takes a device's short name too, and the endpoint resolves that through these rules.
                if (type == "tailscale") server["accept_search_domain"] = true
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
        // A rule for an endpoint may stand anywhere in the profile; the other endpoints come after all rules.
        val ruledEndpoints = profileRules.flatMapTo(HashSet()) { (it as JsonObject).array("preferred_by").strings() }
        for (tag in state.endpointTags) {
            if (tag in ruledEndpoints) continue
            append(
                jsonObjectOf("preferred_by" to JsonArray.of(tag), "action" to "route", "outbound" to tag),
                RouteRuleOriginKind.ENDPOINT_GATE,
                tag,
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

    /** False for a tunnel to its own networks only, and for a direct outbound, which would only repeat the direct way. */
    private fun proxyReachesInternet(state: BuildState): Boolean {
        if (state.vpnGateTags.contains(Tags.PROXY)) return false
        val proxy = (state.outbounds.asSequence() + state.endpoints.asSequence())
            .firstOrNull { it is JsonObject && it.string("tag") == Tags.PROXY } as JsonObject? ?: return false
        val type = proxy.string("type")
        return type != "direct" && (type !in NODE_ENDPOINT_TYPES || proxy.string("exit_node").isNotEmpty())
    }

    /**
     * get_route_rules(false, outboundMap) (RouteProfile.cpp:593-628) with get_rule_json (RouteRule.cpp:82-190): empty
     * rules ([RouteRule.isEmpty]) are skipped, custom ones with a log line, since one imported or restored without
     * conditions would catch all traffic; the adblock reject goes in front of the first rule stored as `route`, else last.
     * An endpoint rule whose endpoint left the profile is skipped, rule-level TLS spoof is dropped (D8), so is a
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
            val tag = state.prerequisites.outboundMap[rule.outbound_id]
            if (type == RuleType.ENDPOINT_PREFERRED_BY && tag !in state.endpointTags) {
                Logs.w("Skipping an endpoint rule whose endpoint is no longer in the routing profile")
                continue
            }
            if (rule.isEmpty()) {
                if (type == RuleType.CUSTOM) {
                    val label = ruleLabel(rule, stored.getOrNull(index)?.index ?: index)
                    Logs.w("Skipping rule \"$label\" of routing profile \"${route.name}\": it has no match conditions")
                }
                continue
            }
            val json = rule.toConfigJson(tag)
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

        private val SELECTOR_PREFIXES = listOf("ruleset:", "domain:", "suffix:", "keyword:", "regex:")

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

    override fun handshakeVia(id: Long): Long = inner.handshakeVia(id)
}

/** kChainStepSyntheticIdBase (generate.cpp): far below every sentinel id (-1, WarpHop.PROFILE_ID). */
private const val CHAIN_STEP_SYNTHETIC_ID_BASE = -2_000_000L

/**
 * TestBuildOptions (generate.cpp): [chainPrefix] numbers the candidates `<prefix>-<n>` from 1 instead of
 * `proxy-<profile id>`; without [validate] a candidate is not checked first and a failed build fails the whole box.
 */
private class TestBuildOptions(val chainPrefix: String? = null, val validate: Boolean = true, val ntp: Boolean = true) {
    companion object {
        val DEFAULT = TestBuildOptions()
    }
}
