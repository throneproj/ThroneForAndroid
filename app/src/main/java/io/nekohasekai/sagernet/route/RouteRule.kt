package io.nekohasekai.sagernet.route

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.RouteManager
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_DISORDER
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_METHODS
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_SEGMENT
import io.nekohasekai.sagernet.outbound.config.Fault
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.routeOutboundProblem
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.route.RuleAttribute.Json
import io.nekohasekai.sagernet.validation.Family
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.vtr

/**
 * RuleIssue (RouteRule.h). [attr] and [related] (the other attribute of a cross-field problem) are member names, which
 * are also the rule editor's preference keys: the desktop's outbound, method, override_destination and route_only are
 * outbound_id, reject_method, sniff_override_dest and resolve_route_only. [value] is the offending list item, empty
 * when the message is about the attribute as a whole.
 */
data class RuleIssue(
    @JvmField val severity: Severity,
    @JvmField val attr: String,
    @JvmField val message: String,
    @JvmField val value: String = "",
    @JvmField val related: String = "",
)

/**
 * What [RouteRule.validate] reads besides the rule: srslist.h's ruleSetList ([catalog]; null or empty leaves rule-set
 * names unjudged, URLs are still checked) and ProfilesRepo ([profiles]; null leaves server outbounds unchecked).
 */
class RuleEnv(@JvmField val catalog: RuleSetCatalog? = null, @JvmField val profiles: ProfileProvider? = null) {
    companion object {
        /** The stored profiles and the rule-set list; the list may be read from a file, so call it off the main thread. */
        @JvmStatic
        fun stored(): RuleEnv = RuleEnv(RouteManager.catalog(), StoredProfiles())
    }
}

/**
 * RouteRule (include/database/entities/RouteRule.h, src/database/entities/RouteRule.cpp). Members carry the desktop
 * member names so preference bindings, backups and the desktop columns line up; [package_name] is the Android
 * addition the desktop also stores (column `package_name_json`, rule key `package_name`). [package_name_regex],
 * [network_type] and [network_is_expensive] exist only on Android: the desktop drops a rule carrying them on import.
 */
@Suppress("PropertyName")
class RouteRule {
    @JvmField var name: String = ""
    @JvmField var type: Int = RuleType.CUSTOM.id
    /** Kept in the profile but left out of the generated config. */
    @JvmField var disabled: Boolean = false
    /**
     * Came from the profile's remote source, so the next update replaces it (RouteRule.h). Local state, never shared;
     * stored as the profile's `remote_rules`.
     */
    @JvmField var remote: Boolean = false
    @JvmField var ip_version: String = ""
    @JvmField var network: String = ""
    @JvmField var protocol: String = ""
    @JvmField var inbound: MutableList<String> = mutableListOf()
    @JvmField var domain: MutableList<String> = mutableListOf()
    @JvmField var domain_suffix: MutableList<String> = mutableListOf()
    @JvmField var domain_keyword: MutableList<String> = mutableListOf()
    @JvmField var domain_regex: MutableList<String> = mutableListOf()
    @JvmField var source_ip_cidr: MutableList<String> = mutableListOf()
    @JvmField var source_ip_is_private: Boolean = false
    @JvmField var ip_cidr: MutableList<String> = mutableListOf()
    @JvmField var ip_is_private: Boolean = false
    @JvmField var source_port: MutableList<String> = mutableListOf()
    @JvmField var source_port_range: MutableList<String> = mutableListOf()
    @JvmField var port: MutableList<String> = mutableListOf()
    @JvmField var port_range: MutableList<String> = mutableListOf()
    @JvmField var process_name: MutableList<String> = mutableListOf()
    @JvmField var process_path: MutableList<String> = mutableListOf()
    @JvmField var process_path_regex: MutableList<String> = mutableListOf()
    /** The apps the rule matches; [UNKNOWN_PACKAGE] also matches connections whose app is not identified. */
    @JvmField var package_name: MutableList<String> = mutableListOf()
    /** Go regexes on the package name; an app matching one counts as listed in [package_name]. */
    @JvmField var package_name_regex: MutableList<String> = mutableListOf()
    /** [NETWORK_TYPES] values the current default network must have. */
    @JvmField var network_type: MutableList<String> = mutableListOf()
    @JvmField var network_is_expensive: Boolean = false
    @JvmField var wifi_ssid: MutableList<String> = mutableListOf()
    @JvmField var wifi_bssid: MutableList<String> = mutableListOf()
    /** Carried for the desktop: Android gives apps no access to the neighbour table, so here it never matches. */
    @JvmField var gateway_mac_address: MutableList<String> = mutableListOf()
    @JvmField var rule_set: MutableList<String> = mutableListOf()
    @JvmField var invert: Boolean = false
    @JvmField var outbound_id: Long = OutboundIds.DIRECT
    @JvmField var action: String = "route"
    @JvmField var reject_method: String = ""
    @JvmField var no_drop: Boolean = false
    @JvmField var override_address: String = ""
    @JvmField var override_port: String = ""
    /** One of [TLS_FRAGMENT_METHODS], "" for none. */
    @JvmField var tls_fragment: String = ""
    @JvmField var tls_fragment_fallback_delay: String = ""
    @JvmField var tls_spoof: String = ""
    @JvmField var tls_spoof_method: String = ""
    @JvmField var sniffers: MutableList<String> = mutableListOf()
    @JvmField var sniff_override_dest: Boolean = false
    @JvmField var strategy: String = ""
    @JvmField var resolve_route_only: Boolean = false

    fun copy(): RouteRule {
        val c = RouteRule()
        c.name = name
        c.type = type
        c.disabled = disabled
        c.remote = remote
        c.sniffers = ArrayList(sniffers)
        for (attr in ATTRIBUTES) attr.set(c, attr.get(this).let { if (it is List<*>) ArrayList(it) else it })
        return c
    }

    /** Whether the rule sends traffic to [outbound_id]: a leftover id on a reject or sniff rule requires no server. */
    fun usesOutbound(): Boolean =
        type != RuleType.ENDPOINT_PREFERRED_BY.id && effectiveAction().let { it == "route" || it == "bypass" }

    /** RouteRule::effective_action: the action get_rule_json emits, a route to -3 is a reject and a route to -4 a DNS hijack. */
    fun effectiveAction(): String {
        if (action != "route") return action
        return when (outbound_id) {
            OutboundIds.BLOCK -> "reject"
            OutboundIds.HIJACK_DNS -> "hijack-dns"
            else -> action
        }
    }

    /**
     * get_rule_json (RouteRule.cpp) without its side effect on [action]. The view form names the outbound
     * (proxy, direct, block, warp-bypass or the server's display name from [profileName]) and is empty when that
     * server is missing; the config form uses [outboundTag], else the bare id like the desktop.
     */
    fun toRuleJson(forView: Boolean, outboundTag: String? = null, profileName: (Long) -> String? = { null }): JsonObject {
        if (type == RuleType.ENDPOINT_PREFERRED_BY.id) {
            val tag = if (forView) profileName(outbound_id) else outboundTag
            if (tag.isNullOrEmpty()) return JsonObject()
            return JsonObject().also {
                it["preferred_by"] = JsonArray.of(tag)
                it["action"] = "route"
                it["outbound"] = tag
            }
        }

        val act = effectiveAction()
        val obj = jsonObjectOf("action" to act)
        for (attr in ATTRIBUTES) if (attr.appliesTo(act)) attr.toJson(this, forView)?.let { obj[attr.key] = it }
        // the core reads the delay only for segment and refuses a spoof method without a spoof
        if (obj["tls_fragment"] != TLS_FRAGMENT_SEGMENT) obj.remove("tls_fragment_fallback_delay")
        if (!obj.contains("tls_spoof")) obj.remove("tls_spoof_method")
        if (act == "reject") {
            // the core fails on an unknown method and on no_drop alongside drop
            val method = reject_method.trim().lowercase()
            if (method in REJECT_METHODS) obj["method"] = method
            if (no_drop && method != "drop") obj["no_drop"] = true
        }
        if (act == "route" || act == "bypass") {
            if (forView) {
                val target = when (outbound_id) {
                    OutboundIds.PROXY, OutboundIds.DIRECT, OutboundIds.BLOCK, OutboundIds.WARP_BYPASS -> OutboundIds.toName(outbound_id)
                    else -> if (outbound_id > 0) profileName(outbound_id) else null
                } ?: return JsonObject()
                obj["outbound"] = target
            } else if (!outboundTag.isNullOrEmpty()) {
                obj["outbound"] = outboundTag
            } else {
                obj["outbound"] = outbound_id
            }
        }
        return obj
    }

    /**
     * The rule as the core takes it. Apps and package regexes are one condition, any of them matching, where sing-box
     * would require both package_name and package_name_regex; and it cannot match "no identified app", which becomes
     * an inverted `.*` package_name_regex (true only while no package is known). So a rule with both, or with
     * [UNKNOWN_PACKAGE] in Apps, becomes a logical `or` of those parts and-ed with the rule's other conditions;
     * invert then applies to the whole.
     */
    fun toConfigJson(outboundTag: String?): JsonObject {
        val flat = toRuleJson(false, outboundTag)
        val apps = (flat["package_name"] as? JsonArray)?.strings().orEmpty()
        val regexes = (flat["package_name_regex"] as? JsonArray)?.strings().orEmpty()
        val packages = apps.filter { it != UNKNOWN_PACKAGE }
        val unknown = UNKNOWN_PACKAGE in apps
        if (!unknown && (packages.isEmpty() || regexes.isEmpty())) return flat
        flat.remove("package_name")
        flat.remove("package_name_regex")
        val invert = flat.remove("invert") == true
        val logical = jsonObjectOf("type" to "logical", "mode" to "and")
        val own = JsonObject()
        for ((key, value) in flat) if (attribute(key)?.isMatch == true) own[key] = value else logical[key] = value
        val appRules = JsonArray()
        if (packages.isNotEmpty()) appRules.add(jsonObjectOf("package_name" to JsonValues.stringArray(packages)))
        if (regexes.isNotEmpty()) appRules.add(jsonObjectOf("package_name_regex" to JsonValues.stringArray(regexes)))
        if (unknown) appRules.add(jsonObjectOf("package_name_regex" to JsonArray.of(".*"), "invert" to true))
        val appMatch = if (appRules.size == 1) appRules[0] else jsonObjectOf("type" to "logical", "mode" to "or", "rules" to appRules)
        val rules = JsonArray()
        if (own.isNotEmpty()) rules.add(own)
        rules.add(appMatch)
        logical["rules"] = rules
        if (invert) logical["invert"] = true
        return logical
    }

    /** Whether the match depends on the connection's app or process, which DNS rules and tun routes cannot follow. */
    fun matchesByApp(): Boolean = !blank(process_name) || !blank(process_path) || !blank(process_path_regex) ||
        !blank(package_name) || !blank(package_name_regex)

    /**
     * matches_by_destination_only: takes all traffic to the destinations it names, which sing-box ORs, and changes nothing
     * about it. A rule-set of several rules is ANDed instead, and a downloaded one may be that.
     */
    fun matchesByDestinationOnly(): Boolean = !hasDownloadedList() && nonDefaultAttributes().all { it in DESTINATION_ATTRIBUTES }

    fun namesDestination(): Boolean = nonDefaultAttributes().any { it in DESTINATION_ATTRIBUTES }

    /** Whether a rule-set comes from a link instead of the known lists, so nothing here can tell what it holds. */
    fun hasDownloadedList(): Boolean = rule_set.any { it.isNotBlank() && !it.trim().startsWith("geosite-") && !it.trim().startsWith("geoip-") }

    /** The ranges the rule names, for ip_is_private those the core takes for private. */
    fun ranges(): List<String> = if (ip_is_private) ip_cidr + GeneratorSettings.DEFAULT_PRIVATE_RANGES else ip_cidr

    /** Whether the rule does anything with its traffic but let it out directly as it is. */
    fun diverts(): Boolean = type != RuleType.ENDPOINT_PREFERRED_BY.id && !isEmpty() && when (effectiveAction()) {
        "sniff", "resolve", "direct" -> false
        "route", "bypass" -> outbound_id != OutboundIds.DIRECT || hasRouteOptions()
        else -> true
    }

    /** The conditions on the current network (type, metering, Wi-Fi, gateway) as rule keys; DNS rules take the same keys. */
    fun networkConditions(): JsonObject = JsonObject().also { obj ->
        for (name in NETWORK_ATTRIBUTES) attribute(name)?.toJson(this, false)?.let { obj[name] = it }
    }

    /**
     * RouteRule::isEmpty (RouteRule.cpp:285-303) on the effective action, judged by match conditions where the desktop
     * counts JSON keys: a route or bypass rule always carries its outbound, so the count never found one empty, and
     * one without conditions would catch all traffic. Without conditions a route-options rule still applies its
     * options to all traffic, so it is empty only when it has no options either.
     */
    fun isEmpty(): Boolean {
        val t = RuleType.ofId(type)
        if (t == RuleType.ENDPOINT_PREFERRED_BY) return false
        if (t != RuleType.CUSTOM) return nonDefaultAttributes().none { it in simpleAttributes(t) }
        return when (effectiveAction()) {
            "route", "bypass", "hijack-dns" -> !hasMatchConditions()
            "route-options" -> !hasMatchConditions() && !hasRouteOptions()
            else -> false
        }
    }

    /** Whether a route-options rule sets anything the core takes; it refuses one without ("empty route option action"). */
    private fun hasRouteOptions(): Boolean = override_address.isNotBlank() || QtStrings.toInt(override_port) > 0 ||
        tls_fragment.isNotBlank() || tls_spoof.isNotBlank()

    /** The attributes that are not at their default, by member name; `action` and the outbound are not included. */
    fun nonDefaultAttributes(): List<String> =
        ATTRIBUTES.filter { it.name != "action" && it.name != "outbound_id" && !it.isDefault(this) }.map { it.name }

    /**
     * D11: whether the rule may keep the simple type [t] after an edit: its effective action and outbound still
     * match the type's fixed target and every set attribute is one the desktop lets that type edit (canEditAttr).
     */
    fun fitsType(t: RuleType): Boolean {
        if (t == RuleType.CUSTOM) return true
        val target = t.simpleOutbound ?: return false
        val act = effectiveAction()
        val targetFits = if (target == OutboundIds.BLOCK) act == "reject" else act == "route" && outbound_id == target
        return targetFits && nonDefaultAttributes().all { it in simpleAttributes(t) }
    }

    /** get_current_value_string by member name. */
    fun currentValues(attr: String): List<String> = attribute(attr)?.values(this).orEmpty()

    /** RouteRule::has_match_conditions: whether anything narrows which connections the rule applies to. */
    fun hasMatchConditions(): Boolean = ATTRIBUTES.any { it.isMatch && it.name != "invert" && !it.isDefault(this) }

    /**
     * RouteRule::validate: every problem the core would refuse at start, or that leaves the rule not doing what it
     * says. TLS spoof is never emitted on Android (D8), so its values and its pairing with an action go unreported.
     */
    @JvmOverloads
    fun validate(env: RuleEnv = RuleEnv()): List<RuleIssue> {
        val out = ArrayList<RuleIssue>()
        if (type == RuleType.ENDPOINT_PREFERRED_BY.id) return out
        val act = effectiveAction()
        fun add(severity: Severity, attr: String, message: String, related: String = "") {
            out.add(RuleIssue(severity, attr, message, "", related))
        }

        for (attr in ATTRIBUTES) {
            if (attr.name == "outbound_id" || attr.label == 0 || !attr.appliesTo(act)) continue
            // The editor hides the delay without segment and nothing emits it then.
            if (attr.name == "tls_fragment_fallback_delay" && tls_fragment.trim() != TLS_FRAGMENT_SEGMENT) continue
            for (item in attr.values(this)) checkValue(attr.name, item, env.catalog)?.let { out.add(it) }
        }

        if (act == "route" || act == "bypass") {
            if (outbound_id >= 0) env.profiles?.routeOutboundProblem(outbound_id)?.let {
                // Imports rewrite a rule with an error; the group's proxies are not the rule's to fix.
                add(if (it.fault == Fault.Profile) Severity.Error else Severity.Warning, "outbound_id", it.text)
            } else if (outbound_id != OutboundIds.PROXY && outbound_id != OutboundIds.DIRECT && outbound_id != OutboundIds.WARP_BYPASS) {
                add(Severity.Error, "outbound_id", vtr(R.string.validation_route_outbound_invalid))
            }
            if (tls_fragment.trim() == TLS_FRAGMENT_DISORDER && !directOutbound(outbound_id, env.profiles)) {
                add(Severity.Warning, "tls_fragment", vtr(R.string.validation_route_disorder_proxied), "outbound_id")
            }
        }
        // The core's RouteOptionsActionOptions.UnmarshalJSON check; without conditions either, the rule is dropped at save.
        if (act == "route-options" && !hasRouteOptions() && hasMatchConditions()) {
            add(Severity.Error, "action", vtr(R.string.validation_route_options_empty))
        }
        if (act in ROUTE_LIKE && tls_fragment_fallback_delay.isNotBlank() && tls_fragment.trim() != TLS_FRAGMENT_SEGMENT) {
            add(Severity.Warning, "tls_fragment_fallback_delay", vtr(R.string.validation_route_fallback_delay_unused), "tls_fragment")
        }
        if (act == "reject" && no_drop && reject_method.trim().lowercase() == "drop") {
            add(Severity.Warning, "no_drop", vtr(R.string.validation_route_no_drop_unused), "reject_method")
        }

        for (attr in ATTRIBUTES) {
            if (attr.appliesTo(act) || attr.label == 0 || attr.isDefault(this)) continue
            // The block or dns_out outbound is what makes a route rule a reject or hijack-dns one.
            if (attr.name == "outbound_id" && action == "route") continue
            add(Severity.Warning, attr.name, vtr(R.string.validation_route_ignored_by_action, act, attr.scope.joinToString(", ")), "action")
        }

        if (type == RuleType.CUSTOM.id && (act == "route" || act == "bypass" || act == "reject") && !hasMatchConditions()) {
            add(Severity.Warning, "action", vtr(R.string.validation_route_matches_all))
        }
        return out
    }

    /**
     * RuleProblems (RouteEditorCommon.cpp), what the editors check: [validate], plus an error for an enabled custom
     * rule that has no conditions yet ends the match (anything but sniff, resolve and route-options), while a disabled
     * rule only warns.
     */
    @JvmOverloads
    fun editorIssues(env: RuleEnv = RuleEnv()): List<RuleIssue> {
        val catchAll = type == RuleType.CUSTOM.id && effectiveAction() !in NON_FINAL_ACTIONS && !hasMatchConditions()
        val out = ArrayList<RuleIssue>()
        for (issue in validate(env)) {
            // The error below replaces validate's own catch-all warning.
            if (catchAll && issue.attr == "action" && issue.severity == Severity.Warning && issue.related.isEmpty()) continue
            out.add(if (disabled) issue.copy(severity = Severity.Warning) else issue)
        }
        if (catchAll && !disabled) out.add(0, RuleIssue(Severity.Error, "action", vtr(R.string.validation_route_catch_all)))
        return out
    }

    companion object {
        /** The package_name entry for connections whose app is not identified (no owner, or a uid without a package). */
        const val UNKNOWN_PACKAGE = "unknown"

        /** sing-box's network_type values (constant/network.go). */
        val NETWORK_TYPES = listOf("wifi", "cellular", "ethernet", "other")

        /** The actions after which matching goes on with the next rule. */
        private val NON_FINAL_ACTIONS = setOf("sniff", "resolve", "route-options")

        private val ADDRESS_ATTRIBUTES = setOf("domain", "domain_suffix", "domain_keyword", "domain_regex", "rule_set", "ip_cidr")
        private val DESTINATION_ATTRIBUTES = ADDRESS_ATTRIBUTES + "ip_is_private"
        private val PROCESS_ATTRIBUTES = setOf("process_path", "process_name")
        private val NETWORK_ATTRIBUTES = listOf("network_type", "network_is_expensive", "wifi_ssid", "wifi_bssid", "gateway_mac_address")

        /** SingboxOptions::rejectMethods (Const.hpp). */
        private val REJECT_METHODS = listOf("default", "drop", "reply")

        private val ROUTE_LIKE = listOf("route", "route-options", "bypass")

        /**
         * attribute_table, plus Android's package_name_regex, network_type and network_is_expensive. A new member needs
         * a line here, a column in RouteRuleEntity and a row in route_rule_preferences.xml.
         */
        val ATTRIBUTES: List<RuleAttribute> = listOf(
            RuleAttribute(RouteRule::ip_version, R.string.route_rule_ip_version, json = Json.Number),
            RuleAttribute(RouteRule::network, R.string.route_rule_network),
            RuleAttribute(RouteRule::protocol, R.string.route_rule_protocol),
            RuleAttribute(RouteRule::inbound, R.string.route_rule_inbound),
            RuleAttribute(RouteRule::domain, R.string.route_rule_domain),
            RuleAttribute(RouteRule::domain_suffix, R.string.route_rule_domain_suffix),
            RuleAttribute(RouteRule::domain_keyword, R.string.route_rule_domain_keyword),
            RuleAttribute(RouteRule::domain_regex, R.string.route_rule_domain_regex),
            RuleAttribute(RouteRule::source_ip_cidr, R.string.route_rule_source_ip_cidr),
            RuleAttribute(RouteRule::source_ip_is_private, R.string.route_rule_source_ip_is_private),
            RuleAttribute(RouteRule::ip_cidr, R.string.route_rule_ip_cidr),
            RuleAttribute(RouteRule::ip_is_private, R.string.route_rule_ip_is_private),
            RuleAttribute(RouteRule::source_port, R.string.route_rule_source_port, json = Json.Number),
            RuleAttribute(RouteRule::source_port_range, R.string.route_rule_source_port_range),
            RuleAttribute(RouteRule::port, R.string.route_rule_port, json = Json.Number),
            RuleAttribute(RouteRule::port_range, R.string.route_rule_port_range),
            RuleAttribute(RouteRule::process_name, R.string.route_rule_process_name),
            RuleAttribute(RouteRule::process_path, R.string.route_rule_process_path),
            RuleAttribute(RouteRule::process_path_regex, R.string.route_rule_process_path_regex),
            RuleAttribute(RouteRule::package_name, R.string.route_rule_apps),
            RuleAttribute(RouteRule::package_name_regex, R.string.route_rule_package_name_regex),
            RuleAttribute(RouteRule::network_type, R.string.route_rule_network_type),
            RuleAttribute(RouteRule::network_is_expensive, R.string.route_rule_network_is_expensive),
            RuleAttribute(RouteRule::wifi_ssid, R.string.route_rule_wifi_ssid),
            RuleAttribute(RouteRule::wifi_bssid, R.string.route_rule_wifi_bssid),
            RuleAttribute(RouteRule::gateway_mac_address, R.string.route_rule_gateway_mac),
            RuleAttribute(RouteRule::rule_set, R.string.route_rule_rule_sets, json = Json.RuleSets),
            RuleAttribute(RouteRule::invert, R.string.route_rule_invert),
            RuleAttribute(RouteRule::action, R.string.route_rule_action, json = Json.ByHand),
            RuleAttribute(RouteRule::outbound_id, R.string.route_rule_outbound, listOf("route", "bypass"), Json.ByHand, "outbound"),
            RuleAttribute(RouteRule::override_address, R.string.route_rule_override_address, ROUTE_LIKE),
            RuleAttribute(RouteRule::override_port, R.string.route_rule_override_port, ROUTE_LIKE, Json.PositiveNumber),
            RuleAttribute(RouteRule::tls_fragment, R.string.route_rule_tls_fragment, ROUTE_LIKE),
            RuleAttribute(RouteRule::tls_fragment_fallback_delay, R.string.route_rule_tls_fragment_fallback_delay, ROUTE_LIKE),
            // Android has no TLS spoof (D8): the two are kept for the desktop and never reported.
            RuleAttribute(RouteRule::tls_spoof, 0, ROUTE_LIKE),
            RuleAttribute(RouteRule::tls_spoof_method, 0, ROUTE_LIKE),
            RuleAttribute(RouteRule::reject_method, R.string.route_rule_reject_method, listOf("reject"), Json.ByHand, "method"),
            RuleAttribute(RouteRule::no_drop, R.string.route_rule_no_drop, listOf("reject"), Json.ByHand),
            RuleAttribute(RouteRule::sniff_override_dest, R.string.route_rule_override_destination, listOf("sniff"), key = "override_destination"),
            RuleAttribute(RouteRule::strategy, R.string.route_rule_strategy, listOf("resolve")),
            RuleAttribute(RouteRule::resolve_route_only, R.string.route_rule_route_only, listOf("resolve"), key = "route_only"),
        )

        private val BY_NAME = ATTRIBUTES.associateBy { it.name }

        fun attribute(name: String): RuleAttribute? = BY_NAME[name]

        /** canEditAttr: what a simple rule of type [t] is made of. */
        private fun simpleAttributes(t: RuleType): Set<String> = if (t.isSimpleAddress) ADDRESS_ATTRIBUTES else PROCESS_ATTRIBUTES

        private val PORT_RANGE_STYLE = Validation.PortRangeStyle(
            Validation.RangeSep.Colon, allowSingle = false, allowOpenEnds = true, checkOrder = false,
        )

        private fun blank(list: List<String>): Boolean = list.none { it.isNotBlank() }

        /**
         * RouteRule::check_value: one list item or scalar value of [attr] on its own, null when acceptable; the outbound
         * and the cross-field rules are [validate]'s. Rule-set names are judged only against a non-empty [catalog].
         */
        @JvmStatic
        @JvmOverloads
        fun checkValue(attr: String, raw: String, catalog: RuleSetCatalog? = null): RuleIssue? {
            val value = raw.trim()
            if (value.isEmpty()) return null
            var severity = Severity.Error
            val message = when (attr) {
                "domain", "domain_suffix", "domain_keyword" -> {
                    severity = Severity.Warning
                    domainProblem(value)
                }

                "domain_regex", "process_path_regex", "package_name_regex" -> {
                    severity = Severity.Warning
                    Validation.goRegex(value)
                }

                "ip_cidr", "source_ip_cidr" -> Validation.cidr(value, Family.Any, allowBareIp = true)
                "port", "source_port" -> when {
                    value.contains(':') || value.contains('-') -> vtr(
                        if (attr == "port") R.string.validation_route_port_range_field else R.string.validation_route_source_port_range_field
                    )
                    // Listable[uint16] in the core, so 0 is accepted.
                    value != "0" -> Validation.port(value)
                    else -> ""
                }

                "port_range", "source_port_range" -> Validation.portRange(value, PORT_RANGE_STYLE).ifEmpty {
                    severity = Severity.Warning
                    Validation.portRangeOrder(value, PORT_RANGE_STYLE)
                }

                "process_name" -> {
                    severity = Severity.Warning
                    if (value.contains('/') || value.contains('\\')) vtr(R.string.validation_route_process_name_path) else ""
                }

                "process_path" -> {
                    severity = Severity.Warning
                    if (absolutePath(value)) "" else vtr(R.string.validation_route_process_path_absolute)
                }

                "rule_set" -> ruleSetProblem(value, catalog)
                "override_address" -> overrideAddressProblem(value)
                "override_port" -> if (value != "0") Validation.port(value) else ""
                "tls_fragment" -> Validation.oneOf(value, TLS_FRAGMENT_METHODS)
                "tls_fragment_fallback_delay" -> Validation.duration(value)
                "ip_version" -> Validation.oneOf(value, listOf("4", "6"))
                "network" -> Validation.oneOf(value, listOf("tcp", "udp", "icmp"))
                "protocol" -> Validation.oneOf(value, SNIFF_PROTOCOLS)
                "action" -> Validation.oneOf(
                    value, listOf("route", "route-options", "direct", "bypass", "reject", "hijack-dns", "sniff", "resolve")
                )
                // get_rule_json lowercases it.
                "reject_method" -> Validation.oneOf(value.lowercase(), REJECT_METHODS)
                "strategy" -> Validation.oneOf(value, listOf("as_is", "prefer_ipv4", "prefer_ipv6", "ipv4_only", "ipv6_only"))
                // The core's InterfaceType refuses any other name.
                "network_type" -> Validation.oneOf(value, NETWORK_TYPES)
                else -> ""
            }
            if (message.isEmpty()) return null
            return RuleIssue(severity, attr, message, if (attribute(attr)?.isList == true) value else "")
        }

        /** RouteRule::cross_checks: the (attr, related, severity) shapes [validate] reports cross-field problems in. */
        @JvmStatic
        fun crossChecks(): List<RuleIssue> = listOf(
            RuleIssue(Severity.Warning, "tls_fragment", "", "", "outbound_id"),
            RuleIssue(Severity.Warning, "tls_fragment_fallback_delay", "", "", "tls_fragment"),
            RuleIssue(Severity.Warning, "no_drop", "", "", "reject_method"),
        ) + ATTRIBUTES.filter { it.scope.isNotEmpty() && it.label != 0 }.map { RuleIssue(Severity.Warning, it.name, "", "", "action") }

        /** routeRuleDirectOutbound: without [profiles] a server counts as a proxy, like a missing one. */
        private fun directOutbound(id: Long, profiles: ProfileProvider?): Boolean =
            id == OutboundIds.DIRECT || id > 0 && profiles?.get(id)?.type == "direct"

        /** SingboxOptions::SniffProtocols (Const.hpp), with ntp. */
        val SNIFF_PROTOCOLS = listOf(
            "tls", "http", "quic", "dns", "stun", "wireguard", "tailscale-disco", "bittorrent", "dtls", "ssh", "rdp", "ntp",
        )

        /** "host:1234", not an IPv6 address. */
        private fun hasPortSuffix(text: String): Boolean {
            val colon = text.lastIndexOf(':')
            if (colon <= 0 || text.indexOf(':') != colon) return false
            val port = text.substring(colon + 1)
            return port.isNotEmpty() && port.all { it in '0'..'9' }
        }

        /** Shared profiles travel between systems, so both path styles count. */
        private fun absolutePath(text: String): Boolean {
            if (text.startsWith('/') || text.startsWith('\\')) return true
            return text.length >= 3 && text[0].isLetter() && text[1] == ':' && (text[2] == '\\' || text[2] == '/')
        }

        /** The core accepts any non-empty item; these just never match. */
        private fun domainProblem(value: String): String = when {
            value.contains("://") -> vtr(R.string.validation_route_domain_scheme)
            value.any { it.isWhitespace() } -> vtr(R.string.validation_route_domain_spaces)
            value.contains('/') -> vtr(R.string.validation_route_domain_path)
            value.contains(':') -> vtr(R.string.validation_route_domain_port)
            value != value.lowercase() -> vtr(R.string.validation_route_domain_lowercase)
            else -> ""
        }

        /** ParseSocksaddrHostPort unwraps one pair of brackets around the whole value. */
        private fun overrideAddressProblem(value: String): String {
            if (value.startsWith('[')) {
                if (value.length > 2 && value.endsWith(']')) return Validation.ip(value.substring(1, value.length - 1))
                return vtr(R.string.validation_route_override_address_brackets)
            }
            if (Validation.ip(value).isEmpty()) return ""
            if (hasPortSuffix(value)) return vtr(R.string.validation_route_override_address_port)
            return Validation.host(value)
        }

        /**
         * A name the catalog knows, or an http(s) URL naming a .srs/.json file, the only kind of download that can
         * succeed. Without a catalog only what looks like a URL is judged.
         */
        private fun ruleSetProblem(value: String, catalog: RuleSetCatalog?): String {
            if (RuleSets.isUrl(value) && UrlText.parse(value)?.host?.isNotEmpty() == true) return ""
            if (catalog != null && catalog.size > 0) {
                if (catalog.urlOf(value) != null) return ""
            } else if (!value.contains("://")) {
                return ""
            }
            return vtr(R.string.validation_route_rule_set_unknown)
        }
    }
}
