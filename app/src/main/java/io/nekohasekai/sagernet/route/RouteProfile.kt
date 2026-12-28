package io.nekohasekai.sagernet.route

import io.nekohasekai.sagernet.outbound.config.Cidrs
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.validation.Severity

/**
 * A RouteProfile (include/database/entities/RouteProfile.h). [id] 0 means not saved yet. The desktop's raw profile
 * ([is_raw], [raw_route], [prevent_modifications]) is carried verbatim so backups give it back to the desktop;
 * Android never builds a config from it, and it is never current.
 */
@Suppress("PropertyName")
class RouteProfile {
    @JvmField var id: Long = 0L
    @JvmField var name: String = ""
    @JvmField var default_outbound_id: Long = OutboundIds.PROXY
    @JvmField var is_remote: Boolean = false
    @JvmField var remote_url: String = ""
    @JvmField var auto_update: Boolean = false
    @JvmField var remote_last_update: Long = 0L
    @JvmField var is_raw: Boolean = false
    @JvmField var raw_route: String = ""
    @JvmField var prevent_modifications: Boolean = false

    /** Compact JSON int arrays of profile ids, see [endpointIds] and [innerHopEndpointIds]. */
    @JvmField var endpoint_profile_ids: String = "[]"
    @JvmField var inner_hop_endpoint_ids: String = "[]"

    /** Picks between the global DNS settings and [dns], which is kept either way once set. */
    @JvmField var custom_dns: Boolean = false
    @JvmField var dns: RouteDns? = null

    @JvmField var rules: MutableList<RouteRule> = mutableListOf()

    /** The subscription group whose refreshes replace the [RouteRule.remote] rules, -1 = none; local only, never shared. */
    @JvmField var source_gid: Long = -1L

    fun copy(): RouteProfile {
        val c = RouteProfile()
        c.id = id
        c.name = name
        c.default_outbound_id = default_outbound_id
        c.is_remote = is_remote
        c.remote_url = remote_url
        c.auto_update = auto_update
        c.remote_last_update = remote_last_update
        c.is_raw = is_raw
        c.raw_route = raw_route
        c.prevent_modifications = prevent_modifications
        c.endpoint_profile_ids = endpoint_profile_ids
        c.inner_hop_endpoint_ids = inner_hop_endpoint_ids
        c.custom_dns = custom_dns
        c.dns = dns
        c.rules = rules.mapTo(ArrayList()) { it.copy() }
        c.source_gid = source_gid
        return c
    }

    /**
     * AppendSimpleRule (RouteProfile.cpp:1200-1240) for an address line ("suffix:example.com") and the simple rule of
     * [outbound] (PROXY, DIRECT, BLOCK or WARP_BYPASS), which is added at the end when missing; false when the line is
     * rejected. Values are kept once, domain/suffix/keyword lowercased (add_simple_address_rule).
     */
    fun appendSimpleAddressRule(line: String, outbound: Long, catalog: RuleSetCatalog? = null): Boolean {
        val prefix = line.substringBefore(':', "").trim()
        val attr = SIMPLE_ADDRESS_ATTRIBUTES[prefix] ?: return false
        var value = line.substringAfter(':').trim()
        // sing-box lowercases the host but takes these as written; a regex stays as written, lowercasing can change it.
        if (prefix == "domain" || prefix == "suffix" || prefix == "keyword") value = value.lowercase()
        if (value.isEmpty() || RouteRule.checkValue(attr.name, value, catalog)?.severity == Severity.Error) return false
        val type = when (outbound) {
            OutboundIds.PROXY -> RuleType.SIMPLE_ADDRESS_PROXY
            OutboundIds.DIRECT -> RuleType.SIMPLE_ADDRESS_BYPASS
            OutboundIds.WARP_BYPASS -> RuleType.SIMPLE_ADDRESS_WARP_BYPASS
            else -> RuleType.SIMPLE_ADDRESS_BLOCK
        }
        val existing = rules.firstOrNull { it.type == type.id }
        val rule = existing ?: RouteRule().apply {
            this.type = type.id
            name = SIMPLE_ADDRESS_NAMES.getValue(type)
            if (type == RuleType.SIMPLE_ADDRESS_BLOCK) action = "reject" else outbound_id = outbound
        }
        val values = attr.get(rule)
        if (value !in values) values.add(value)
        if (existing == null) rules.add(rule)
        return true
    }

    /** ActiveDns: the DNS this profile imposes; null while the global settings apply. */
    fun activeDns(): RouteDns? = if (custom_dns) dns else null

    /** endpointProfileIDs: the VPN profiles, or chains that end in one, that start with this routing profile. */
    var endpointIds: List<Long>
        get() = idList(endpoint_profile_ids)
        set(value) {
            endpoint_profile_ids = value.joinToString(",", "[", "]")
        }

    /** innerHopEndpointIDs: those of [endpointIds] whose inner VPN hops get rules of their own too. */
    var innerHopEndpointIds: List<Long>
        get() = idList(inner_hop_endpoint_ids)
        set(value) {
            inner_hop_endpoint_ids = value.joinToString(",", "[", "]")
        }

    private fun idList(json: String): List<Long> =
        RULE_IDS.findAll(json).mapNotNull { it.value.toLongOrNull() }.filter { it > 0 }.distinct().toList()

    /**
     * get_used_outbounds (RouteProfile.cpp:672-685), deduplicated (D12) and limited to the rules whose JSON
     * carries an outbound, so a leftover id on a reject or sniff rule does not require that server.
     */
    fun usedOutboundIds(): List<Long> {
        return rules.filter { it.usesOutbound() }.map { it.outbound_id }.distinct()
    }

    /** RoutedSites: one route rule's sites and [RouteRule.networkConditions]; any server counts as not [direct]. */
    class RoutedSites(val direct: Boolean, val conditions: JsonObject, val sites: List<String>)

    /**
     * get_routed_sites: in rule order, so that the first rule to name a site picks its DNS server too. Inverted and app
     * rules are left out, a DNS rule cannot follow them.
     */
    fun routedSites(): List<RoutedSites> {
        val out = ArrayList<RoutedSites>()
        for (rule in rules) {
            if (rule.disabled || rule.type == RuleType.ENDPOINT_PREFERRED_BY.id || rule.effectiveAction() != "route") continue
            if (rule.invert || rule.matchesByApp()) continue
            val sites = ruleSites(rule)
            if (sites.isNotEmpty()) out.add(RoutedSites(rule.outbound_id == OutboundIds.DIRECT, rule.networkConditions(), sites))
        }
        return out
    }

    /**
     * ProxiesOnlyListedSites: everything but listed sites and addresses goes direct, and [routedSites] names every one
     * of those sites, so the direct DNS server may answer the rest.
     */
    fun proxiesOnlyListedSites(): Boolean {
        if (is_raw || default_outbound_id != OutboundIds.DIRECT) return false
        return rules.all { rule ->
            if (rule.disabled || rule.type == RuleType.ENDPOINT_PREFERRED_BY.id) return@all true
            val action = rule.effectiveAction()
            if ((action != "route" && action != "bypass") || rule.outbound_id == OutboundIds.DIRECT) return@all true
            if (action != "route" || rule.invert || rule.matchesByApp()) return@all false
            // A downloaded list may hold names the DNS rules never see.
            !rule.hasDownloadedList() && rule.namesDestination()
        }
    }

    /**
     * get_direct_ips without its rule-sets (D13), for the tun to leave out: a tun route holds for every app, port and
     * network, so a range counts only while no rule above can want part of it. What a rule takes by name or rule-set
     * is not known here.
     */
    fun directIps(): List<String> {
        val out = ArrayList<String>()
        val taken = Cidrs.PrefixSet()
        // DNS is hijacked above all of these rules, wherever this one stands.
        val (hijacks, others) = rules.partition { it.effectiveAction() == "hijack-dns" }
        for (rule in hijacks) if (rule.diverts() && !rule.invert) rule.ranges().forEach(taken::add)
        for (rule in others) {
            if (!rule.diverts()) {
                val direct = rule.action == "route" && rule.outbound_id == OutboundIds.DIRECT && rule.matchesByDestinationOnly()
                if (direct && !rule.isEmpty()) addPrefixed(out, "", rule.ip_cidr.filterNot(taken::overlaps))
            } else if (!rule.invert && rule.namesDestination()) {
                rule.ranges().forEach(taken::add)
            } else {
                break
            }
        }
        return out
    }

    /** get_hijacked_ips (RouteProfile.cpp:761-772): the ranges rules want for anything but direct, wherever they stand. */
    internal fun hijackedIps(): Cidrs.PrefixSet {
        val out = Cidrs.PrefixSet()
        for (rule in rules) {
            if (rule.invert || !rule.diverts() || rule.effectiveAction() == "route-options") continue
            if (rule.usesOutbound() && rule.outbound_id == OutboundIds.DIRECT) continue
            rule.ranges().forEach(out::add)
        }
        return out
    }

    private fun ruleSites(rule: RouteRule): List<String> {
        val out = ArrayList<String>()
        for (entry in rule.rule_set) {
            val e = entry.trim()
            if (e.startsWith("geosite-")) out.add("ruleset:$e")
        }
        addPrefixed(out, "domain:", rule.domain)
        addPrefixed(out, "suffix:", rule.domain_suffix)
        addPrefixed(out, "keyword:", rule.domain_keyword)
        addPrefixed(out, "regex:", rule.domain_regex)
        return out
    }

    private fun addPrefixed(out: MutableList<String>, prefix: String, values: List<String>) {
        for (value in values) {
            val v = value.trim()
            if (v.isNotEmpty()) out.add(prefix + v)
        }
    }

    companion object {
        private val RULE_IDS = Regex("-?\\d+")

        /** The member each "prefix:value" address line fills (add_simple_address_rule). */
        private val SIMPLE_ADDRESS_ATTRIBUTES = mapOf(
            "domain" to RouteRule::domain, "suffix" to RouteRule::domain_suffix, "keyword" to RouteRule::domain_keyword,
            "regex" to RouteRule::domain_regex, "ruleset" to RouteRule::rule_set, "ip" to RouteRule::ip_cidr,
        )

        /** ruleTypeToString (RouteRule.h:47-56): the names get_simple_rules gives the address rules. */
        private val SIMPLE_ADDRESS_NAMES = mapOf(
            RuleType.SIMPLE_ADDRESS_PROXY to "Simple Address Proxy",
            RuleType.SIMPLE_ADDRESS_BYPASS to "Simple Address Bypass",
            RuleType.SIMPLE_ADDRESS_BLOCK to "Simple Address Block",
            RuleType.SIMPLE_ADDRESS_WARP_BYPASS to "Simple Address Warp-bypass",
        )

        /** routeItemUniqueRuleName: a custom rule named like one before it, or as in [taken], becomes "X (2)", "X (3)". */
        fun uniqueNames(rules: List<RouteRule>, taken: MutableSet<String> = HashSet()) {
            val (custom, simple) = rules.partition { it.type == RuleType.CUSTOM.id }
            simple.mapTo(taken) { it.name }
            for (rule in custom) {
                val base = rule.name
                var n = 2
                while (!taken.add(rule.name)) rule.name = "$base (${n++})"
            }
        }

        /** GetDefaultChain (RouteProfile.cpp:981-985). */
        fun defaultProfile(): RouteProfile = RouteProfile().apply { name = "Default" }
    }
}
