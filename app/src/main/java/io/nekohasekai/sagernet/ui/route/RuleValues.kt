package io.nekohasekai.sagernet.ui.route

import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.route.RuleSetCatalog
import io.nekohasekai.sagernet.route.RuleSets
import io.nekohasekai.sagernet.route.UrlText
import io.nekohasekai.sagernet.ui.json.engine.JsonTree
import io.nekohasekai.sagernet.ui.json.engine.JsonType
import io.nekohasekai.sagernet.ui.json.engine.JsonValue
import kotlin.math.abs
import kotlin.math.floor

/**
 * RouteEditorCommon's value parsing (SplitValues, ShapeAttr, TidyValue and their helpers): what a typed or pasted
 * text holds for a rule attribute, and which attribute each value belongs in by its shape.
 */
internal object RuleValues {

    private enum class SplitMode { WORDS, COMMAS, LINES }

    // package_name_regex is Android's own; a regex keeps its commas and spaces like domain_regex.
    private val LINE_ATTRS = setOf("domain_regex", "process_path", "process_path_regex", "wifi_ssid", "package_name_regex")
    private val DOMAIN_ATTRS = setOf("domain", "domain_suffix", "domain_keyword")
    private val RANGE_ATTRS = setOf("port_range", "source_port_range")
    private val HOSTS_ADDRESSES = setOf("0.0.0.0", "127.0.0.1", "::", "::1")

    private val BREAKS = Regex("[\\r\\n\\u2028\\u2029]")
    private val BULLET = Regex("^[-*+\\u2022]\\s+")
    private val WORD_SEPARATORS = Regex("[,;\\s]+")
    private val COMMA_SEPARATORS = Regex("[,;\\t]+")
    private val JSON_KEY = Regex("^\"[^\"]*\"\\s*:$")
    private val CLASH_RULE = Regex(
        "^(DOMAIN(?:-SUFFIX|-KEYWORD|-REGEX)?|IP-CIDR6?|SRC-IP-CIDR|DST-PORT|SRC-PORT|PROCESS-NAME|PROCESS-PATH)\\s*,\\s*([^,]+)",
        RegexOption.IGNORE_CASE,
    )
    private val HOST_PORT = Regex("^([^:/]+):\\d+(?:/.*)?$")
    private val SINGLE_PORT = Regex("^\\d+$")
    private val PORT_RANGE = Regex("^(?=.*\\d)\\d*[-:]\\d*$")

    private fun splitModeOf(attr: String): SplitMode = when {
        attr in LINE_ATTRS -> SplitMode.LINES
        attr == "process_name" -> SplitMode.COMMAS
        else -> SplitMode.WORDS
    }

    private fun isQuote(c: Char) = c == '"' || c == '\'' || c == '`'

    /** Text lines, trimmed, without blank lines, comment lines (#, !, //) and list bullets. */
    fun valueLines(text: String): List<String> = text.split(BREAKS).mapNotNull { raw ->
        val line = raw.trim()
        if (line.startsWith('#') || line.startsWith('!') || line.startsWith("//")) return@mapNotNull null
        line.replaceFirst(BULLET, "").trim().ifEmpty { null }
    }

    /** A line cut at commas, semicolons and whitespace, each piece without quotes or brackets; a '#' ends the line. */
    fun splitWords(line: String): MutableList<String> {
        val words = ArrayList<String>()
        for (piece in line.substringBefore('#').split(WORD_SEPARATORS)) {
            if (piece.isEmpty() || piece.contains('{') || piece.contains('}') || JSON_KEY.matches(piece)) continue
            val word = unquote(piece, true)
            if (word.isNotEmpty()) words.add(word)
        }
        return words
    }

    private fun splitCommas(line: String): MutableList<String> =
        line.split(COMMA_SEPARATORS).map { unquote(it, true) }.filterTo(ArrayList()) { it.isNotEmpty() }

    /** Drops the address before the name of a hosts file line, such as 0.0.0.0 in "0.0.0.0 ads.example". */
    fun dropHostsAddress(words: MutableList<String>) {
        if (words.size < 2 || hostSuffix(words[1]).isEmpty()) return
        if (words[0] in HOSTS_ADDRESSES) words.removeAt(0)
    }

    /** Drops wrapping quotes, decoding a JSON string; [brackets] also drops leading '[' and trailing ']'. */
    fun unquote(text: String, brackets: Boolean): String {
        var t = text.trim()
        if (brackets) t = t.trimStart('[').trimEnd(']').trim()
        if (t.length >= 3 && t.endsWith(',') && isQuote(t[0]) && t[t.length - 2] == t[0]) t = t.dropLast(1)
        if (t.length < 2 || !isQuote(t[0]) || t.last() != t[0]) return t
        val inner = t.substring(1, t.length - 1)
        if (t[0] == '"' && jsonEscaped(inner)) {
            val root = JsonTree.parse("[$t]").root
            val item = root?.elements?.singleOrNull()
            if (item != null && item.type == JsonType.String) return item.string.trim()
        }
        return inner.trim()
    }

    // Only \\, \", \/ and \uXXXX count: \n, \t or \b are as likely to be a Windows path such as C:\new\bin.
    private fun jsonEscaped(inner: String): Boolean {
        var escaped = false
        var i = 0
        while (i < inner.length) {
            if (inner[i] != '\\') {
                i++
                continue
            }
            val next = inner.getOrNull(i + 1)
            val hex = next == 'u' && i + 5 < inner.length &&
                inner.substring(i + 2, i + 6).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            when {
                next == '\\' || next == '"' || next == '/' -> i++
                hex -> i += 5
                else -> return false
            }
            escaped = true
            i++
        }
        return escaped
    }

    /** The value of a Clash rule line such as DOMAIN-SUFFIX,example.com,PROXY; "" when the line is not one. */
    fun clashRuleValue(line: String): String {
        val match = CLASH_RULE.find(line) ?: CLASH_RULE.find(unquote(line, false)) ?: return ""
        return unquote(match.groupValues[2], false)
    }

    /** The values a typed or pasted text holds for [attr], tidied as [attr] stores them, without duplicates. */
    fun splitValues(attr: String, text: String): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        fun add(raw: String) {
            val value = tidyValue(attr, raw)
            if (value.isNotEmpty() && seen.add(value)) out.add(value)
        }
        val whole = text.trim()
        if (whole.startsWith('[') || whole.startsWith('{')) {
            val root = JsonTree.parse(whole).root
            val field = if (root != null && root.type == JsonType.Object) root.member(attr) else root
            val items: List<JsonValue> = when {
                field == null -> emptyList()
                field.type == JsonType.Array -> field.elements
                field.type == JsonType.String || field.type == JsonType.Number -> listOf(field)
                else -> emptyList()
            }
            for (item in items) {
                if (item.type == JsonType.String) add(item.string)
                else if (item.type == JsonType.Number && item.number == floor(item.number) && abs(item.number) < 9.0e18) {
                    add(item.number.toLong().toString())
                }
            }
            if (out.isNotEmpty()) return out
        }
        val mode = splitModeOf(attr)
        // The row is re-read whole on every edit, so an SSID, path or regex starting with '#' or "- " must survive.
        val lines = if (mode == SplitMode.LINES) text.split(BREAKS).map { it.trim() }.filter { it.isNotEmpty() } else valueLines(text)
        for (line in lines) {
            val clash = clashRuleValue(line)
            if (clash.isNotEmpty()) {
                add(clash)
                continue
            }
            if (mode == SplitMode.LINES) {
                add(unquote(line, false))
                continue
            }
            val words = if (mode == SplitMode.WORDS) splitWords(line) else splitCommas(line)
            dropHostsAddress(words)
            words.forEach(::add)
        }
        return out
    }

    /** [value] as [attr] stores it: a domain lowercased in ACE form without scheme or wildcard, a port range with ':'. */
    fun tidyValue(attr: String, value: String): String {
        var v = value.trim()
        if (attr in RANGE_ATTRS) return v.replace('-', ':')
        if (attr !in DOMAIN_ATTRS) return v
        if (v.startsWith("||")) v = v.substring(2)
        if (v.endsWith('^')) v = v.dropLast(1)
        if (v.contains("://")) {
            val host = UrlText.parse(v)?.host?.removePrefix("[")?.removeSuffix("]").orEmpty()
            if (host.isNotEmpty()) v = host
        }
        // Left whole for shapeAttr, which sends it to ip_cidr.
        if (ipShape(v)) return v
        val hostPort = HOST_PORT.find(v)
        if (hostPort != null) v = hostPort.groupValues[1]
        else if (v.contains('/')) v = v.substringBefore('/')
        if (attr == "domain_suffix") {
            if (v.startsWith("+.")) v = v.substring(2)
            else if (v.startsWith("*.")) v = v.substring(1)
        }
        if (v.length > 1 && v.endsWith('.')) v = v.dropLast(1)
        if (attr != "domain_keyword") v = aceDomain(v)
        return v.lowercase()
    }

    // Hosts.toAce is the QUrl::toAce port (UTS #46 mapping, not java.net.IDN's IDNA2003); "" keeps the input.
    private fun aceDomain(domain: String): String {
        if (domain.all { it.code < 0x80 }) return domain
        val dot = if (domain.startsWith('.')) 1 else 0
        val ace = Hosts.toAce(domain.substring(dot))
        return if (ace.isEmpty()) domain else domain.take(dot) + ace
    }

    /**
     * The attribute of [attr]'s OR box that [value] belongs in by its shape, such as ip_cidr for an address among
     * domains; [attr] when none.
     */
    fun shapeAttr(attr: String, value: String, catalog: RuleSetCatalog?): String {
        val domains = attr == "domain" || attr == "domain_suffix"
        val ruleSet = attr == "rule_set"
        val ips = attr == "ip_cidr"
        if ((domains || ruleSet) && ipShape(value)) return "ip_cidr"
        if ((domains || ips) && ruleSetShape(value, catalog)) return "rule_set"
        if (attr == "domain" && (value.startsWith("*.") || value.startsWith("+."))) return "domain_suffix"
        if ((ips || ruleSet) && !ruleSetShape(value, catalog)) {
            val host = tidyValue("domain_suffix", value)
            if (!ipShape(host) && hostSuffix(host).isNotEmpty()) return "domain_suffix"
        }
        return when {
            attr == "port" && PORT_RANGE.matches(value) -> "port_range"
            attr == "source_port" && PORT_RANGE.matches(value) -> "source_port_range"
            attr == "port_range" && SINGLE_PORT.matches(value) -> "port"
            attr == "source_port_range" && SINGLE_PORT.matches(value) -> "source_port"
            else -> attr
        }
    }

    /** An IPv4/IPv6 address or CIDR, without resolving anything. */
    fun ipShape(text: String): Boolean {
        val address = text.substringBefore('/')
        // Hosts.parseIpv4 (like QHostAddress) also reads shorthands such as 10.1, which the core does not.
        if (!address.contains(':') && address.count { it == '.' } != 3) return false
        if (address.contains(':')) {
            val scope = address.lastIndexOf('%')
            if (Hosts.parseIpv6(if (scope >= 0) address.substring(0, scope) else address) != null) return true
        }
        return Hosts.parseIpv4(address) != null
    }

    /**
     * A rule-set name [catalog] knows or an http(s) URL of a .srs or .json file. Without a catalog checkValue takes any name,
     * so only a URL counts then.
     */
    fun ruleSetShape(text: String, catalog: RuleSetCatalog?): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if ((catalog == null || catalog.size == 0) && !RuleSets.isUrl(t)) return false
        return RouteRule.checkValue("rule_set", t, catalog) == null
    }

    /** The domain suffix a host name stands for, lowercased, "*.x" as ".x"; "" when [text] is not one. */
    fun hostSuffix(text: String): String {
        val host = if (text.startsWith("*.")) text.substring(1) else text
        if (!host.contains('.')) return ""
        var named = false
        for (c in host) {
            if (c.isLetterOrDigit()) named = true
            else if (c != '-' && c != '_' && c != '.') return ""
        }
        return if (named) host.lowercase() else ""
    }
}
