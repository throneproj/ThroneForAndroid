package io.nekohasekai.sagernet.route

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_RECORD
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_SEGMENT
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.JsonWriter
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.vtr

/** The desktop's route share formats (RouteProfile.cpp). */
object RouteShare {
    const val ROUTE_LINK_PREFIX = "throne://route/"
    const val REMOTE_ROUTE_LINK_PREFIX = "throne://remoteroute/"
    private const val KIND = "throne-route-profile"

    /** The keys a rule object may carry; only older builds wrote the last three besides the attributes. */
    private val RULE_KEYS = setOf("name", "type", "disabled", "sniffers", "reject_method", "tls_record_fragment") +
        RouteRule.ATTRIBUTES.map { it.key }

    /** [endpoints]: what the profile's endpoint rules name, until [SharedEndpoints.adopt] gives it to the profile; null for none. */
    class Imported(
        val profile: RouteProfile?, val fatal: String, val warnings: List<String>, val legacyArray: Boolean,
        val endpoints: SharedEndpoints? = null,
    )

    /** The [rules] of a JSON array, or why there are none in [fatal]. */
    class ImportedRules(val rules: List<RouteRule>, val fatal: String, val warnings: List<String>)

    class RemoteEntry(val url: String, val name: String)

    /**
     * ToShareObject for a structured profile with [endpoints], see [RouteEndpointShare.export]; rules whose server or
     * endpoint is missing are left out.
     */
    fun toShareObject(p: RouteProfile, endpoints: JsonArray, profileName: (Long) -> String?): JsonObject {
        val root = JsonObject()
        root["kind"] = KIND
        root["v"] = 1
        root["name"] = p.name
        p.activeDns()?.let { root["dns"] = it.toJson() }
        root["default_outbound"] = OutboundIds.toName(p.default_outbound_id)
        if (endpoints.isNotEmpty()) root["endpoints"] = endpoints
        val endpointTargets = RouteEndpointShare.ruleTargets(endpoints)
        val rules = JsonArray()
        for (rule in p.rules) {
            val type = RuleType.ofId(rule.type)
            if (type == RuleType.ENDPOINT_PREFERRED_BY) {
                if (rule.outbound_id !in endpointTargets) continue
                rules.add(jsonObjectOf("name" to rule.name, "type" to type.token, "outbound" to rule.outbound_id))
                continue
            }
            if (type != RuleType.CUSTOM && rule.isEmpty()) continue
            ruleObject(rule, profileName)?.let { rules.add(it) }
        }
        root["rules"] = rules
        return root
    }

    /** RouteRule::to_share_json for a rule that is not an endpoint's; null when its server is missing. */
    fun ruleObject(rule: RouteRule, profileName: (Long) -> String?): JsonObject? {
        val obj = rule.toRuleJson(true, null, profileName)
        if (obj.isEmpty()) return null
        obj["name"] = rule.name
        obj["type"] = RuleType.ofId(rule.type).token
        if (rule.disabled) obj["disabled"] = true
        return obj
    }

    /** ToShareLink: compact key-sorted JSON, base64url without padding. */
    fun toShareLink(p: RouteProfile, endpoints: JsonArray, profileName: (Long) -> String?): String =
        ROUTE_LINK_PREFIX + Base64Strict.encode(JsonWriter.write(toShareObject(p, endpoints, profileName)), urlSafe = true, padding = false)

    /**
     * FromShareInput: a throne://route link (any case), share JSON, base64url or standard base64 of it with or without
     * padding, or a legacy rule array. Raw profiles are refused; rules with fields Android does not support are dropped
     * with a warning ([parseRuleObject]); a root `dns` object is adopted as the profile's own DNS when the core could use
     * it ([adoptDns]). Rule outbound names resolve through [profileIdByName]; [env] gives the rule-set list and the
     * profiles the rules are validated against (the default reads them, so call this off the main thread). Endpoints and
     * their rules are left out unless [adoptEndpoints]: only an import the user confirms may add profiles.
     */
    fun fromShareInput(
        text: String, profileIdByName: (String) -> Long?, env: RuleEnv = RuleEnv.stored(), adoptEndpoints: Boolean = false,
    ): Imported {
        var input = text.trim()
        if (input.isEmpty()) return failure("Empty input")
        if (input.startsWith(ROUTE_LINK_PREFIX, ignoreCase = true)) {
            input = UrlText.deepLinkPayload(input, ROUTE_LINK_PREFIX.length)
            if (input.isEmpty()) return failure("Deep link has no data")
        }
        val doc = parseDocument(input)
            ?: parseDocument(String(Base64Strict.decodeLenient(input, urlSafe = true), Charsets.UTF_8))
            ?: parseDocument(String(Base64Strict.decodeLenient(input, urlSafe = false), Charsets.UTF_8))
            ?: return failure("Input is not valid JSON, base64, or a Throne route link")
        val warnings = ArrayList<String>()
        return when (doc) {
            is JsonObject -> fromObject(doc, warnings, profileIdByName, env, adoptEndpoints)
            is JsonArray -> fromLegacyArray(doc, profileIdByName, env)
            else -> failure("Unsupported input")
        }
    }

    /**
     * FromRemoteRoutesLink: null when [text] is not a throne://remoteroute link; for an invalid one an
     * [IllegalArgumentException] carries the desktop's error text, so a returned list is never empty.
     */
    fun fromRemoteRoutesLink(text: String): List<RemoteEntry>? {
        val input = text.trim()
        if (!input.startsWith(REMOTE_ROUTE_LINK_PREFIX, ignoreCase = true)) return null
        val base64 = UrlText.deepLinkPayload(input, REMOTE_ROUTE_LINK_PREFIX.length)
        if (base64.isEmpty()) throw IllegalArgumentException("Deep link has no data")
        val data = Base64Strict.decodeAny(base64)?.toString(Charsets.UTF_8).orEmpty()
        if (data.isEmpty()) throw IllegalArgumentException("Base64 is invalid.")
        val out = ArrayList<RemoteEntry>()
        for (line in data.split('\n')) {
            val entry = line.trim()
            if (!entry.startsWith("http://", ignoreCase = true) && !entry.startsWith("https://", ignoreCase = true)) continue
            val hash = entry.indexOf('#')
            val url = if (hash >= 0) entry.substring(0, hash) else entry
            val host = UrlText.parse(url)?.host.orEmpty()
            if (host.isEmpty()) continue
            val name = if (hash >= 0) UrlText.percentDecode(entry.substring(hash + 1)) else ""
            out.add(RemoteEntry(url, name.ifEmpty { host }))
        }
        if (out.isEmpty()) throw IllegalArgumentException("The link did not contain any valid http(s) routing profile URLs.")
        return out
    }

    fun failure(fatal: String) = Imported(null, fatal, emptyList(), false)

    private fun parseDocument(text: String): Any? {
        if (text.isBlank()) return null
        val value = JsonInput.parseValue(text)
        return if (value is JsonObject || value is JsonArray) value else null
    }

    private fun fromObject(
        root: JsonObject, warnings: MutableList<String>, profileIdByName: (String) -> Long?, env: RuleEnv, adoptEndpoints: Boolean,
    ): Imported {
        if (root.string("kind") != KIND) return failure("Unrecognized route object")
        if (root.bool("raw")) return failure("raw routing profiles are not supported on Android")
        val profile = RouteProfile()
        profile.name = root.string("name")
        val defaultOutbound = root.string("default_outbound")
        profile.default_outbound_id = OutboundIds.fromName(defaultOutbound) ?: OutboundIds.PROXY
        if (defaultOutbound.isNotEmpty() && OutboundIds.toName(profile.default_outbound_id) != defaultOutbound) {
            warnings.add(vtr(R.string.validation_route_default_outbound, defaultOutbound))
        }
        val entries = root.array("endpoints")
        val endpoints = if (adoptEndpoints && entries.isNotEmpty()) SharedEndpoints(entries, warnings) else null
        var fallbackNum = 1
        for ((i, value) in root.array("rules").withIndex()) {
            if (value !is JsonObject) {
                warnings.add(vtr(R.string.validation_route_rule_not_object, (i + 1).toString()))
                continue
            }
            val type = RuleType.ofToken(value.string("type"))
            val name = value.string("name")
            if (type == RuleType.ENDPOINT_PREFERRED_BY) {
                val target = endpoints?.ruleTarget(value.integer("outbound")) ?: continue
                profile.rules.add(RouteRule().apply {
                    this.type = type.id
                    this.name = name
                    outbound_id = target
                })
                continue
            }
            val rule = parseRuleObject(value, name.ifEmpty { "#${i + 1}" }, warnings, profileIdByName, env) ?: continue
            rule.name = name.ifEmpty { "rule_" + fallbackNum++ }
            profile.rules.add(rule)
        }
        RouteProfile.uniqueNames(profile.rules)
        adoptDns(profile, root, warnings)
        return Imported(profile, "", warnings, false, endpoints)
    }

    /** routeProfileAdoptDns: a usable `dns` object becomes the profile's own DNS; another is dropped with a warning. */
    private fun adoptDns(profile: RouteProfile, root: JsonObject, warnings: MutableList<String>) {
        if (!root.isObject("dns")) return
        val dns = RouteDns.fromJson(root.obj("dns"))
        val problem = dns.problem()
        if (problem.isNotEmpty()) {
            warnings.add(vtr(R.string.validation_route_dns_dropped, problem))
            return
        }
        profile.custom_dns = true
        profile.dns = dns
    }

    /** The legacy bare rule array as a profile without a name. */
    private fun fromLegacyArray(arr: JsonArray, profileIdByName: (String) -> Long?, env: RuleEnv): Imported {
        val imported = parseRuleArray(arr, profileIdByName, env)
        if (imported.rules.isEmpty()) return failure(imported.fatal)
        val profile = RouteProfile()
        profile.rules.addAll(imported.rules)
        RouteProfile.uniqueNames(profile.rules)
        return Imported(profile, "", imported.warnings, true)
    }

    /**
     * parseJsonArray. An array is nothing but its rules, so one whose rules are all dropped fails like an empty one. The
     * default [env] reads the rule-set list and the profiles, so call this off the main thread.
     */
    fun parseRuleArray(arr: JsonArray, profileIdByName: (String) -> Long?, env: RuleEnv = RuleEnv.stored()): ImportedRules {
        fun failed(why: String) = ImportedRules(emptyList(), why, emptyList())
        if (arr.isEmpty()) return failed("Input is not a valid json array")
        val rules = ArrayList<RouteRule>()
        val warnings = ArrayList<String>()
        var ruleId = 1
        for ((i, item) in arr.withIndex()) {
            if (item !is JsonObject) return failed("expected array of json objects but have member of type '${qtJsonType(item)}'")
            val name = item.string("name")
            val rule = parseRuleObject(item, name.ifEmpty { "#${i + 1}" }, warnings, profileIdByName, env) ?: continue
            rule.name = name.ifEmpty { "imported rule #" + ruleId++ }
            rules.add(rule)
        }
        if (rules.isEmpty()) return failed("No rule in the array can be imported:\n" + warnings.joinToString("\n"))
        return ImportedRules(rules, "", warnings)
    }

    /**
     * parse_rule_object plus the D12 fixes: warp-bypass/block names, reject_method. A rule with a key outside
     * [RULE_KEYS] is dropped whole, with a warning naming it by [label], and null returned: importing it without that
     * field would widen its match. The parsed rule is then validated ([checkImportedRule]).
     */
    private fun parseRuleObject(
        obj: JsonObject,
        label: String,
        warnings: MutableList<String>,
        profileIdByName: (String) -> Long?,
        env: RuleEnv,
    ): RouteRule? {
        val keys = obj.sortedKeys()
        keys.firstOrNull { it !in RULE_KEYS }?.let {
            warnings.add("rule \"$label\" dropped: unsupported field \"$it\"")
            return null
        }
        val rule = RouteRule()
        val type = RuleType.ofToken(obj.string("type"))
        rule.type = type.id
        // A quick-list rule that names no outbound does what its list says, unless it names another action.
        val listed = if ("outbound" in keys) null else type.simpleOutbound
        if (listed == OutboundIds.BLOCK) rule.action = "reject"
        for (key in keys) {
            if (key == "name" || key == "type") continue
            val value = obj[key]
            // QJsonValue::toBool: anything but a JSON true leaves the rule enabled; an endpoint rule cannot be disabled.
            if (key == "disabled") {
                rule.disabled = value == true && rule.type != RuleType.ENDPOINT_PREFERRED_BY.id
                continue
            }
            if (key == "outbound") {
                rule.outbound_id = when (value) {
                    is Long, is Double -> when (val id = JsonValues.toInt(value).toLong()) {
                        OutboundIds.PROXY, OutboundIds.DIRECT, OutboundIds.BLOCK, OutboundIds.WARP_BYPASS -> id
                        else -> {
                            warnings.add("outbound id $id not found, using proxy")
                            OutboundIds.PROXY
                        }
                    }

                    is String -> OutboundIds.fromName(value) ?: profileIdByName(value) ?: run {
                        warnings.add("outbound \"$value\" not found, using proxy")
                        OutboundIds.PROXY
                    }

                    else -> {
                        warnings.add(vtr(R.string.validation_route_rule_outbound_type, label))
                        OutboundIds.PROXY
                    }
                }
                continue
            }
            val items = ArrayList<String>()
            var usable = true
            if (value is JsonArray) {
                for (item in value) {
                    val text = scalarText(item)
                    if (text == null) {
                        usable = false
                        break
                    }
                    items.add(text)
                }
            } else {
                val text = scalarText(value)
                if (text == null) usable = false else items.add(text)
            }
            val attr = RouteRule.ATTRIBUTES.firstOrNull { it.key == key || it.name == key }
            if (!usable) {
                if (attr?.isMatch == true) {
                    warnings.add(vtr(R.string.validation_route_rule_dropped_type, label, key))
                    return null
                }
                warnings.add(vtr(R.string.validation_route_rule_ignored_type, label, key))
                continue
            }
            if (items.size > 1 && attr?.isList != true && key != "sniffers") {
                warnings.add(vtr(R.string.validation_route_rule_single_value, label, key, items.first()))
            }
            setField(rule, key, attr, items)
        }
        if (listed != null && listed != OutboundIds.BLOCK && rule.usesOutbound()) rule.outbound_id = listed
        if (obj["tls_fragment"] == true && obj["tls_record_fragment"] == true) {
            warnings.add(vtr(R.string.validation_route_rule_record_ignored, label))
        }
        if (!checkImportedRule(rule, label, warnings, env)) return null
        return rule
    }

    /**
     * routeProfileCheckImportedRule: a bad condition drops the rule, which would otherwise match more; a bad option
     * is cleared to the core's default.
     */
    private fun checkImportedRule(rule: RouteRule, label: String, warnings: MutableList<String>, env: RuleEnv): Boolean {
        // Each pass repairs one error, and every repair removes it.
        for (pass in 0 until 64) {
            val issues = rule.validate(env)
            val error = issues.firstOrNull { it.severity == Severity.Error }
            if (error == null) {
                for (issue in issues) warnings.add(vtr(R.string.validation_route_rule_warning, label, issueText(issue)))
                return true
            }
            val attr = RouteRule.attribute(error.attr) ?: return false
            // Without invert one item less only narrows the rule; a custom rule whose condition loses every item would match more.
            if (!rule.invert && attr.isList && error.value.isNotEmpty()) {
                val kept = ArrayList<String>()
                val removed = ArrayList<RuleIssue>()
                for (item in attr.values(rule)) {
                    val issue = RouteRule.checkValue(error.attr, item, env.catalog)
                    if (issue == null || issue.severity != Severity.Error) kept.add(item) else removed.add(issue)
                }
                if (kept.isEmpty() && rule.type == RuleType.CUSTOM.id && attr.isMatch) {
                    warnings.add(vtr(R.string.validation_route_rule_dropped, label, issueText(error)))
                    return false
                }
                for (issue in removed) warnings.add(vtr(R.string.validation_route_rule_item_removed, label, issueText(issue)))
                attr.setValues(rule, kept)
                continue
            }
            if (error.attr == "action" || attr.isMatch) {
                warnings.add(vtr(R.string.validation_route_rule_dropped, label, issueText(error)))
                return false
            }
            if (error.attr == "outbound_id") {
                rule.outbound_id = OutboundIds.PROXY
                warnings.add(vtr(R.string.validation_route_rule_proxy, label, error.message))
            } else {
                attr.setValues(rule, emptyList())
                warnings.add(vtr(R.string.validation_route_rule_cleared, label, attr.key, error.message))
            }
        }
        return false
    }

    /** routeProfileIssueText, naming the attribute by its share key. */
    private fun issueText(issue: RuleIssue): String {
        if (issue.value.isEmpty()) return vtr(R.string.validation_route_issue, shareKey(issue.attr), issue.message)
        val value = if (issue.value.length > 60) issue.value.take(59) + "…" else issue.value
        return vtr(R.string.validation_route_issue_value, shareKey(issue.attr), value, issue.message)
    }

    /** The share key of a member, as the imported JSON names it. */
    private fun shareKey(attr: String): String = RouteRule.attribute(attr)?.key ?: attr

    /** routeProfileScalarText: objects and null carry no value a rule field can hold. */
    private fun scalarText(value: Any?): String? = when (value) {
        is Boolean -> if (value) "true" else "false"
        is String -> value
        is Long -> value.toString()
        is Double -> JsonWriter.formatDouble(value)
        else -> null
    }

    /** set_field_value: the values go to [attr], [key]'s attribute, but for what older builds wrote. */
    private fun setField(rule: RouteRule, key: String, attr: RuleAttribute?, values: List<String>) {
        val scalar = values.firstOrNull()?.trim().orEmpty()
        when (key) {
            "sniffers" -> rule.sniffers = values.map { it.trim() }.filterTo(ArrayList()) { it.isNotEmpty() }
            // The core reads an empty action as route, which get_rule_json would emit without its outbound.
            "action" -> rule.action = scalar.ifEmpty { "route" }
            // Before sing-box 1.15 tls_fragment was a flag and tls_record_fragment its record twin; keys come sorted, so
            // both on keep segment.
            "tls_fragment" -> rule.tls_fragment = when (scalar) {
                "true" -> TLS_FRAGMENT_SEGMENT
                "false" -> ""
                else -> scalar
            }
            "tls_record_fragment" -> if (scalar == "true" && rule.tls_fragment.isEmpty()) rule.tls_fragment = TLS_FRAGMENT_RECORD
            else -> attr?.setValues(rule, values)
        }
    }

    /** QJsonValue::Type as the desktop prints it in the legacy-array error. */
    private fun qtJsonType(value: Any?): Int = when (value) {
        is Boolean -> 0x1
        is Long, is Double -> 0x2
        is String -> 0x3
        is JsonArray -> 0x4
        is JsonObject -> 0x5
        else -> 0x0
    }
}
