package io.nekohasekai.sagernet.outbound.common

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import io.nekohasekai.sagernet.scan.IpListEntry
import io.nekohasekai.sagernet.scan.IpListsRepo
import io.nekohasekai.sagernet.validation.Empty
import io.nekohasekai.sagernet.validation.Family
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.acceptOptional
import io.nekohasekai.sagernet.validation.vplural
import io.nekohasekai.sagernet.validation.vtr

/**
 * Configs::ResolverSource (include/configs/common/ResolverSource.h): typed resolver lines plus the id of a resolver IP
 * list (`resolver_list`). The list is read when a config is built, never stored in it.
 */
data class ResolverSource(
    @JvmField var lines: List<String> = emptyList(),
    @JvmField var ipListId: Int = -1,
) {
    /** Only blank and # lines, and no IP list. */
    fun isEmpty(): Boolean = ipListId < 0 && lines.all { raw -> QtStrings.trimmed(raw).let { it.isEmpty() || it.startsWith('#') } }

    fun hasIpList(): Boolean = ipListId >= 0
}

enum class ResolverFlavor {
    Dnstt,

    /** Dnstt resolvers for both VayDNS modes, under a lower limit. */
    VayDns,
    MasterDns,

    /** Lines become xdns mask addresses: no scheme means udp://, no udp or tcp port means 53. */
    Xdns,
}

/** [skipped]: the addresses past [ResolverSources.limit], left out by the build or, for MasterDns, by the core. */
class ResolverBuild(@JvmField val resolvers: JsonArray, @JvmField val error: String, @JvmField val skipped: Long = 0)

/** DnsttResolverObjectLine's results: [line] is "" when the object is unusable, [why] explains it (or a dropped part). */
class DnsttResolverLine(@JvmField val line: String, @JvmField val tcpFallback: Boolean, @JvmField val why: String)

/** The resolver grammar of src/configs/common/ResolverSource.cpp, with its IP list reader and the reader's cache. */
object ResolverSources {

    private const val DNSTT_RANGE_HOSTS = 256L
    private const val MASTERDNS_RANGE_HOSTS = 65536L
    private const val MAX_EXPANDED = 4096

    // VayDNS runs up to 100 exchange workers per UDP resolver.
    private const val MAX_VAYDNS = 256

    // Xray's xdns client opens a socket and a reader goroutine per resolver when it starts.
    private const val MAX_XDNS = 256

    // The core's cap on domain and resolver pairs, each a connection of its balancer.
    private const val MAX_MASTERDNS_PAIRS = 65536
    private const val MAX_LIST_ENTRIES = 65536
    private const val MAX_IMPORT_LINES = 4096

    private class ListRead(
        @JvmField val missing: Boolean,
        @JvmField val truncated: Boolean,
        @JvmField val name: String,
        @JvmField val entries: List<IpListEntry>,
    )

    private class Cache {
        @JvmField val lists = HashMap<Int, ListRead>()
        @JvmField val logged = HashSet<Int>()
    }

    private val cache = ThreadLocal<Cache?>()

    /**
     * ResolverSourceScope: the builds [block] runs on this thread read each resolver IP list once and log its problems
     * once. Nested scopes share the outermost; without one every build reads its lists afresh and logs nothing.
     */
    @JvmStatic
    fun <T> scope(block: () -> T): T {
        if (cache.get() != null) return block()
        cache.set(Cache())
        try {
            return block()
        } finally {
            cache.remove()
        }
    }

    private fun readList(id: Int): ListRead {
        val scoped = cache.get()
        scoped?.lists?.get(id)?.let { return it }
        var list = ListRead(missing = true, truncated = false, name = "", entries = emptyList())
        val header = IpListsRepo.getIpListHeader(id.toLong())
        if (header != null && !header.isHidden) {
            val entries = IpListsRepo.getEntries(id.toLong(), 0, MAX_LIST_ENTRIES + 1)
            val truncated = entries.size > MAX_LIST_ENTRIES
            list = ListRead(false, truncated, header.name, if (truncated) entries.subList(0, MAX_LIST_ENTRIES) else entries)
        }
        scoped?.lists?.put(id, list)
        return list
    }

    private fun logOnce(listId: Int, line: String) {
        val scoped = cache.get() ?: return
        if (scoped.logged.add(listId)) Logs.w(line)
    }

    private val URL_SCHEMES = listOf("udp", "tcp", "tls", "https")

    private val TLS_OPTION_KEYS = listOf("sni", "insecure", "fp", "alpn")

    private enum class Kind { Skip, System, Host, Range, Url }

    private class Line {
        var kind = Kind.Skip
        var scheme = ""
        var host = ""
        var port = 0
        var path = ""
        var bits = 0
        var v6 = false
        var serverName = ""
        var insecure = false
        var fingerprint = ""
        var alpn = ArrayList<String>()
        var error = ""
    }

    private fun failed(message: String) = Line().also { it.error = message }

    private fun isDnstt(flavor: ResolverFlavor) = flavor == ResolverFlavor.Dnstt || flavor == ResolverFlavor.VayDns

    private fun shapeMessage(flavor: ResolverFlavor): String = vtr(
        when (flavor) {
            ResolverFlavor.Dnstt, ResolverFlavor.VayDns -> R.string.validation_resolver_shape_dnstt
            ResolverFlavor.MasterDns -> R.string.validation_resolver_shape_masterdns
            ResolverFlavor.Xdns -> R.string.validation_resolver_shape_xdns
        }
    )

    /** QHostAddress(ip).toString(), or [ip] itself when it is no address. */
    private fun canonicalIp(ip: String): String {
        if (ip.contains(':')) return Hosts.parseIpv6(ip)?.let { Hosts.formatIpv6(it) } ?: ip
        return Hosts.parseIpv4(ip)?.let { Hosts.formatIpv4(it) } ?: ip
    }

    private fun target(text: String, line: Line): Boolean {
        if (text.contains('/')) {
            if (Validation.cidr(text).isNotEmpty()) return false
            val slash = text.lastIndexOf('/')
            line.kind = Kind.Range
            line.host = canonicalIp(text.substring(0, slash))
            line.bits = text.substring(slash + 1).toInt()
        } else {
            if (Validation.ip(text).isNotEmpty()) return false
            line.kind = Kind.Host
            line.host = canonicalIp(text)
        }
        line.v6 = line.host.contains(':')
        return true
    }

    // "custom" needs the padding settings of a whole TLS profile.
    private fun usableFingerprint(fingerprint: String): Boolean =
        fingerprint != "custom" && TlsChecks.singBoxFingerprint(fingerprint).isEmpty()

    /** resolverSourceTlsOptions: the options of a tls:// or https:// dnstt line, named as in share links. */
    private fun tlsOptions(query: String, line: Line): String {
        val seen = HashSet<String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = QtStrings.trimmed(LinkCodec.decodeFully(if (eq < 0) pair else pair.substring(0, eq))).lowercase()
            val raw = if (eq < 0) "" else pair.substring(eq + 1)
            val value = QtStrings.trimmed(LinkCodec.decodeFully(raw))
            if (key !in TLS_OPTION_KEYS) return vtr(R.string.validation_resolver_option_unknown, key)
            if (!seen.add(key)) return vtr(R.string.validation_resolver_option_repeated, key)
            when (key) {
                "sni" -> {
                    Validation.host(value, Empty.Allowed).let { if (it.isNotEmpty()) return it }
                    line.serverName = Hosts.toAceHost(value)
                    if (line.serverName.startsWith('[')) line.serverName = line.serverName.substring(1, line.serverName.length - 1)
                }
                "insecure" -> {
                    val flag = value.lowercase()
                    if (flag == "1" || flag == "true") line.insecure = true
                    else if (flag.isNotEmpty() && flag != "0" && flag != "false") return vtr(R.string.validation_use_true_false)
                }
                "fp" -> {
                    if (!usableFingerprint(value.lowercase())) return vtr(R.string.validation_tls_fingerprint_unknown, value)
                    line.fingerprint = value.lowercase()
                }
                else -> {
                    // Split before decoding, so an escaped comma stays inside its protocol.
                    for (item in raw.split(',')) {
                        val protocol = QtStrings.trimmed(LinkCodec.decodeFully(item))
                        if (protocol.isNotEmpty()) line.alpn.add(protocol)
                    }
                }
            }
        }
        return ""
    }

    private fun parseUrl(text: String, flavor: ResolverFlavor): Line {
        val invalid = { failed(shapeMessage(flavor)) }
        val sep = text.indexOf("://")
        val scheme = text.substring(0, sep).lowercase()
        if (scheme !in URL_SCHEMES || (flavor == ResolverFlavor.Xdns && scheme == "tls")) return invalid()
        var authority = text.substring(sep + 3)
        var options = ""
        val mark = if (isDnstt(flavor)) authority.indexOf('?') else -1
        if (mark >= 0) {
            options = authority.substring(mark + 1)
            authority = authority.substring(0, mark)
        }
        var path = ""
        val slash = authority.indexOf('/')
        if (slash >= 0) {
            path = authority.substring(slash)
            authority = authority.substring(0, slash)
        }
        val bad = { c: Char -> QtStrings.isSpace(c) || c == '?' || c == '#' || c == '@' }
        if (authority.isEmpty() || authority.any(bad) || path.any(bad) || options.any(bad)) return invalid()
        if (path.isNotEmpty() && path != "/" && scheme != "https") return failed(vtr(R.string.validation_resolver_path))
        var host = authority
        var port: String? = null
        if (authority.startsWith('[')) {
            val close = authority.indexOf(']')
            if (close < 0) return invalid()
            host = authority.substring(1, close)
            val after = authority.substring(close + 1)
            if (after.isNotEmpty()) {
                if (!after.startsWith(':')) return invalid()
                port = after.substring(1)
            }
            if (Validation.ip(host, Family.V6).isNotEmpty()) return invalid()
        } else {
            val colon = authority.lastIndexOf(':')
            if (colon >= 0) {
                if (authority.indexOf(':') != colon) return invalid()
                host = authority.substring(0, colon)
                port = authority.substring(colon + 1)
            }
        }
        Validation.host(host).let { if (it.isNotEmpty()) return failed(it) }
        val line = Line()
        if (port != null) {
            if (port.isEmpty()) return invalid()
            Validation.port(port).let { if (it.isNotEmpty()) return failed(it) }
            line.port = Validation.toInt(port)?.toInt() ?: 0
        }
        line.kind = Kind.Url
        line.scheme = scheme
        line.host = if (Validation.ip(host).isEmpty()) canonicalIp(host) else Hosts.toAceHost(host)
        line.v6 = host.contains(':')
        line.path = if (path == "/") "" else path
        if (mark >= 0) {
            line.error = if (scheme != "tls" && scheme != "https") vtr(R.string.validation_resolver_options_tls_only) else tlsOptions(options, line)
        }
        return line
    }

    // MasterDnsVPN config/client_resolvers.go parseResolverEntry: the bare form first, then host and port split at "]:" or the last ':'.
    private fun parse(raw: String, flavor: ResolverFlavor): Line {
        val text = QtStrings.trimmed(raw)
        if (text.isEmpty() || text.startsWith('#')) return Line()
        if (text.equals("system", ignoreCase = true)) return Line().also { it.kind = Kind.System }
        if (text.contains("://")) {
            return if (isDnstt(flavor)) parseUrl(text, flavor) else failed(shapeMessage(flavor))
        }
        Line().let { if (target(text, it)) return it }
        var hostPart = ""
        var portPart = ""
        if (text.startsWith('[')) {
            val close = text.indexOf(']')
            if (close > 0 && text.getOrNull(close + 1) == ':') {
                hostPart = QtStrings.trimmed(text.substring(1, close))
                portPart = QtStrings.trimmed(text.substring(close + 2))
            }
        } else {
            val colon = text.lastIndexOf(':')
            if (colon > 0) {
                hostPart = QtStrings.trimmed(text.substring(0, colon))
                portPart = QtStrings.trimmed(text.substring(colon + 1))
            }
        }
        val line = Line()
        if (hostPart.isEmpty() || portPart.isEmpty() || !target(hostPart, line)) return failed(shapeMessage(flavor))
        Validation.port(portPart).let { if (it.isNotEmpty()) return failed(it) }
        line.port = Validation.toInt(portPart)?.toInt() ?: 0
        return line
    }

    // Xray's xdns mask reads an address without a scheme as udp://, and Go's URL parser splits a bare IPv6 at its last colon.
    private fun parseXdns(raw: String): Line {
        val text = QtStrings.trimmed(raw)
        if (text.isEmpty() || text.startsWith('#')) return Line()
        if (text.contains("://")) return parseUrl(text, ResolverFlavor.Xdns)
        if (text.equals("system", ignoreCase = true)) return failed(vtr(R.string.validation_resolver_xdns_system))
        val slash = text.indexOf('/')
        if (slash >= 0) {
            val head = text.substring(0, slash).replace("[", "")
            return failed(
                if (Validation.ip(head).isEmpty()) vtr(R.string.validation_resolver_xdns_range)
                else shapeMessage(ResolverFlavor.Xdns)
            )
        }
        if (Validation.ip(text, Family.V6).isEmpty()) return failed(vtr(R.string.validation_resolver_xdns_ipv6))
        val line = parseUrl("udp://$text", ResolverFlavor.Xdns)
        if (line.error.isEmpty() && Validation.ip(line.host).isNotEmpty()) return failed(shapeMessage(ResolverFlavor.Xdns))
        return line
    }

    // Usable addresses as MasterDnsVPN counts them: an IPv4 range below /31 loses its network and broadcast addresses, IPv6 below /127 the first.
    private fun rangeHosts(line: Line): Long {
        val hostBits = (if (line.v6) 128 else 32) - line.bits
        if (hostBits > 40) return Long.MAX_VALUE
        val total = 1L shl hostBits
        if (!line.v6) return if (line.bits < 31) total - 2 else total
        return if (line.bits < 127) total - 1 else total
    }

    // A MasterDns line's addresses as the core walks them. IPv4 sits in the IPv4-mapped space, as the core unmaps it.
    private class Span(val high: ULong, val first: ULong, val last: ULong)

    private fun span(line: Line): Span? {
        val hostBits = if (line.kind == Kind.Range) (if (line.v6) 128 else 32) - line.bits else 0
        if (hostBits !in 0..16) return null
        var high = 0uL
        var low = 0uL
        val v4: Boolean
        if (line.v6) {
            val bytes = Hosts.parseIpv6(line.host) ?: return null
            for (i in 0 until 8) high = high shl 8 or (bytes[i].toULong() and 0xFFuL)
            for (i in 8 until 16) low = low shl 8 or (bytes[i].toULong() and 0xFFuL)
            v4 = high == 0uL && low shr 32 == 0xFFFFuL
        } else {
            low = 0xFFFFuL shl 32 or (Hosts.parseIpv4(line.host) ?: return null).toULong()
            v4 = true
        }
        val hostMask = (1uL shl hostBits) - 1uL
        var first = low and hostMask.inv()
        var last = first or hostMask
        if (hostBits > 1) {
            first++
            if (v4) last--
        }
        return Span(high, first, last)
    }

    // The core keeps the first resolvers by IP, whatever their port, so overlaps count once.
    private fun distinct(spans: MutableList<Span>): Long {
        spans.sortWith(compareBy<Span>({ it.high }, { it.first }))
        var count = 0L
        var i = 0
        while (i < spans.size) {
            val high = spans[i].high
            val first = spans[i].first
            var last = spans[i].last
            i++
            while (i < spans.size && spans[i].high == high && spans[i].first <= last) {
                last = maxOf(last, spans[i].last)
                i++
            }
            count += (last - first).toLong() + 1
        }
        return count
    }

    private fun rangeLimit(line: Line, limit: Long): String {
        if (line.kind != Kind.Range || rangeHosts(line) <= limit) return ""
        val small = limit <= DNSTT_RANGE_HOSTS
        return vtr(R.string.validation_resolver_range_limit, limit.toString(), if (small) "24" else "16", if (small) "120" else "112")
    }

    // Only for ranges within DNSTT_RANGE_HOSTS, whose host bits all sit in the last byte.
    private fun rangeAddresses(line: Line): List<String> {
        val hostBits = (if (line.v6) 128 else 32) - line.bits
        if (hostBits !in 0..8) return emptyList()
        val count = 1 shl hostBits
        val dropFirst = if (line.v6) line.bits < 127 else line.bits < 31
        val dropLast = !line.v6 && line.bits < 31
        val out = ArrayList<String>()
        if (line.v6) {
            val bytes = Hosts.parseIpv6(line.host) ?: return emptyList()
            val network = bytes[15].toInt() and (0xFF shl hostBits) and 0xFF
            for (i in (if (dropFirst) 1 else 0) until count) {
                bytes[15] = (network or i).toByte()
                out.add(Hosts.formatIpv6(bytes))
            }
        } else {
            val base = Hosts.parseIpv4(line.host) ?: return emptyList()
            val network = base and (count - 1).toLong().inv() and 0xFFFFFFFFL
            for (i in (if (dropFirst) 1 else 0) until (if (dropLast) count - 1 else count)) out.add(Hosts.formatIpv4(network + i))
        }
        return out
    }

    private fun hostPort(host: String, v6: Boolean, port: Int): String {
        if (port <= 0) return host
        return (if (v6) "[$host]" else host) + ":" + port
    }

    private fun xdnsText(line: Line): String {
        val host = line.host.lowercase()
        if (line.scheme != "https") return line.scheme + "://" + hostPort(host, line.v6, if (line.port > 0) line.port else 53)
        val authority = if (line.v6) "[$host]" else host
        return "https://" + (if (line.port > 0) "$authority:${line.port}" else authority) + line.path
    }

    private fun udpObject(host: String, port: Int): JsonObject {
        val obj = jsonObjectOf("type" to "udp", "server" to host)
        if (port > 0) obj["server_port"] = port
        return obj
    }

    private fun urlObject(line: Line, utlsFingerprint: String): JsonObject {
        val obj = jsonObjectOf("type" to line.scheme, "server" to line.host)
        if (line.port > 0) obj["server_port"] = line.port
        if (line.scheme == "https" && line.path.isNotEmpty()) obj["path"] = line.path
        if (line.scheme == "tls" || line.scheme == "https") {
            val tls = jsonObjectOf("enabled" to true)
            if (line.serverName.isNotEmpty()) tls["server_name"] = line.serverName
            else if (Validation.ip(line.host).isNotEmpty()) tls["server_name"] = line.host
            if (line.insecure) tls["insecure"] = true
            if (line.alpn.isNotEmpty()) tls["alpn"] = JsonValues.stringArray(line.alpn)
            // uTLS::Build's rule: the line's fingerprint, else the global one, never "unsafe".
            val fingerprint = line.fingerprint.ifEmpty { QtStrings.trimmed(utlsFingerprint) }
            if (fingerprint.isNotEmpty() && fingerprint != TLS_UNSAFE_FINGERPRINT) {
                tls["utls"] = jsonObjectOf("enabled" to true, "fingerprint" to fingerprint)
            }
            obj["tls"] = tls
        }
        return obj
    }

    private fun key(obj: JsonObject): String {
        val key = "${obj.string("type")}|${obj.string("server")}|${obj.int("server_port")}|${obj.string("path")}"
        return if (obj.isObject("tls")) key + "|" + obj.obj("tls").toCompact() else key
    }

    /** resolverSourceJsonSet: whether a sing-box TLS value is set to something a resolver line would lose. */
    private fun jsonSet(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Long -> value != 0L
        is Double -> value != 0.0
        is String -> QtStrings.trimmed(value).isNotEmpty()
        is JsonArray -> value.isNotEmpty()
        is JsonObject -> if (value.contains("enabled")) value.bool("enabled") else value.isNotEmpty()
        else -> false
    }

    private val TLS_LINE_KEPT = listOf("enabled", "server_name", "insecure", "utls", "alpn")

    /** resolverSourceTlsLine: a sing-box resolver's TLS settings as line options; set ones a line cannot carry go to [dropped]. */
    private fun tlsLine(tls: JsonObject, server: String, dropped: MutableList<String>): String {
        val options = ArrayList<String>()
        val name = Hosts.toAceHost(QtStrings.trimmed(tls.string("server_name")))
        if (name.isNotEmpty() && !name.equals(server, ignoreCase = true)) {
            if (Validation.host(name).isEmpty()) options.add("sni=" + LinkCodec.percentEncodeAll(name)) else dropped.add("server_name")
        }
        if (tls.bool("insecure")) options.add("insecure=1")
        val utls = tls.obj("utls")
        if (utls.bool("enabled")) {
            // sing-box's own default when uTLS is on without a fingerprint.
            val fingerprint = QtStrings.trimmed(utls.string("fingerprint")).lowercase().ifEmpty { "chrome" }
            if (usableFingerprint(fingerprint)) options.add("fp=$fingerprint") else dropped.add("utls")
        }
        val alpn = tls["alpn"]
        val protocols = (if (alpn is JsonArray) alpn.toList() else listOf(alpn)).mapNotNull { item ->
            QtStrings.trimmed(item as? String ?: "").takeIf { it.isNotEmpty() }?.let { LinkCodec.percentEncodeAll(it).replace("%2F", "/") }
        }
        if (protocols.isNotEmpty()) options.add("alpn=" + protocols.joinToString(","))
        for (key in tls.sortedKeys()) {
            if (key !in TLS_LINE_KEPT && jsonSet(tls[key])) dropped.add(key)
        }
        return options.joinToString("&")
    }

    /** ResolverLimit: the most resolvers used, typed lines first, then the IP list; MasterDns shares its pair limit among the [domains]. */
    @JvmStatic
    @JvmOverloads
    fun limit(flavor: ResolverFlavor, domains: Int = 1): Int = when (flavor) {
        ResolverFlavor.Dnstt -> MAX_EXPANDED
        ResolverFlavor.VayDns -> MAX_VAYDNS
        ResolverFlavor.MasterDns -> maxOf(MAX_MASTERDNS_PAIRS / maxOf(domains, 1), 1)
        ResolverFlavor.Xdns -> MAX_XDNS
    }

    /**
     * BuildResolvers: the lines, then the IP list's entries. An empty source builds as system, except for Xdns, which
     * builds as empty. Blocking when the source names an IP list.
     */
    @JvmStatic
    @JvmOverloads
    fun build(
        source: ResolverSource,
        flavor: ResolverFlavor,
        owner: String,
        ctx: BuildContext = BuildContext.DEFAULT,
        domains: Int = 1,
    ): ResolverBuild {
        val resolvers = JsonArray()
        val seen = HashSet<String>()
        val masterDns = flavor == ResolverFlavor.MasterDns
        // MasterDns gets its ranges whole and the core keeps the first resolvers, so its build only counts them.
        val cap = if (masterDns) 0 else limit(flavor)
        val dnstt = isDnstt(flavor)
        var pastLimit = 0L
        val masterDnsSpans = ArrayList<Span>()
        fun full() = cap > 0 && resolvers.size >= cap
        fun add(value: Any, key: String): Boolean {
            if (key in seen) return true
            if (full()) {
                pastLimit++
                return false
            }
            seen.add(key)
            resolvers.add(value)
            return true
        }

        fun addMasterDns(line: Line) {
            val target = if (line.kind == Kind.Range) "${line.host}/${line.bits}" else line.host
            val text = hostPort(target, line.v6, line.port)
            if (text in seen) return
            add(text, text)
            span(line)?.let { masterDnsSpans.add(it) }
        }

        fun invalid(raw: String, error: String) = ResolverBuild(resolvers, "$owner: the resolver \"${QtStrings.trimmed(raw)}\" is invalid: $error")

        for (raw in source.lines) {
            if (flavor == ResolverFlavor.Xdns) {
                val line = parseXdns(raw)
                if (line.error.isNotEmpty()) return invalid(raw, line.error)
                if (line.kind == Kind.Url) xdnsText(line).let { add(it, it) }
                continue
            }
            val line = parse(raw, flavor)
            val error = line.error.ifEmpty { rangeLimit(line, if (dnstt) DNSTT_RANGE_HOSTS else MASTERDNS_RANGE_HOSTS) }
            if (error.isNotEmpty()) return invalid(raw, error)
            when (line.kind) {
                Kind.Skip -> {}
                Kind.System -> if (dnstt) add(jsonObjectOf("type" to "system"), "system") else add("system", "system")
                Kind.Url -> urlObject(line, ctx.utlsFingerprint).let { add(it, key(it)) }
                Kind.Host, Kind.Range -> when {
                    !dnstt -> addMasterDns(line)
                    line.kind == Kind.Host -> udpObject(line.host, line.port).let { add(it, key(it)) }
                    full() -> {
                        pastLimit += rangeHosts(line)
                    }
                    else -> for (address in rangeAddresses(line)) udpObject(address, line.port).let { add(it, key(it)) }
                }
            }
        }

        if (source.ipListId >= 0) {
            val list = readList(source.ipListId)
            var skipped = 0
            for (entry in list.entries) {
                val line = Line()
                if (!target(QtStrings.trimmed(entry.cidr), line)) {
                    skipped++
                    continue
                }
                line.port = if (entry.port in 1..65535) entry.port else 0
                if (masterDns) {
                    if (rangeLimit(line, MASTERDNS_RANGE_HOSTS).isNotEmpty()) {
                        skipped++
                        continue
                    }
                    addMasterDns(line)
                    continue
                }
                if (rangeLimit(line, DNSTT_RANGE_HOSTS).isNotEmpty()) {
                    skipped++
                    continue
                }
                if (line.kind == Kind.Range && full()) {
                    val hosts = rangeHosts(line)
                    pastLimit += hosts
                    skipped += hosts.toInt()
                    continue
                }
                val addresses = if (line.kind == Kind.Range) rangeAddresses(line) else listOf(line.host)
                for (address in addresses) {
                    val kept = if (dnstt) {
                        udpObject(address, line.port).let { add(it, key(it)) }
                    } else {
                        ("udp://" + hostPort(address, line.v6, if (line.port > 0) line.port else 53)).let { add(it, it) }
                    }
                    if (!kept) skipped++
                }
            }
            val problem = when {
                list.missing -> vtr(R.string.resolver_iplist_gone)
                list.entries.isEmpty() -> vtr(R.string.resolver_iplist_empty, list.name)
                list.truncated -> vtr(R.string.resolver_iplist_truncated, list.name, MAX_LIST_ENTRIES.toString())
                skipped > 0 -> vplural(R.plurals.resolver_iplist_skipped, skipped, skipped, list.name)
                else -> ""
            }
            if (problem.isNotEmpty()) logOnce(source.ipListId, "$owner: $problem")
        }

        if (masterDns) pastLimit = maxOf(distinct(masterDnsSpans) - limit(flavor, domains), 0L)
        if (resolvers.isEmpty() && flavor != ResolverFlavor.Xdns) {
            if (dnstt) resolvers.add(jsonObjectOf("type" to "system")) else resolvers.add("system")
        }
        return ResolverBuild(resolvers, "", pastLimit)
    }

    /** DnsttResolverObjectLine: one sing-box dnstt resolver object as a resolver line. */
    @JvmStatic
    fun dnsttObjectLine(obj: JsonObject): DnsttResolverLine {
        val type = QtStrings.trimmed(obj.string("type")).lowercase()
        if (type == "system") return DnsttResolverLine("system", false, "")
        val server = Hosts.toAceHost(QtStrings.trimmed(obj.string("server")))
        if (type !in URL_SCHEMES || server.isEmpty()) return DnsttResolverLine("", false, vtr(R.string.validation_resolver_object))
        val tcpFallback = type == "udp" && obj.bool("tcp_fallback")
        val port = obj.int("server_port")
        val v6 = server.contains(':')
        var line: String
        if (type == "udp" && Validation.ip(server).isEmpty()) {
            line = hostPort(server, v6, port)
        } else {
            line = type + "://" + hostPort(if (v6) "[$server]" else server, false, port)
            val path = QtStrings.trimmed(obj.string("path"))
            if (type == "https" && path.isNotEmpty()) line += if (path.startsWith('/')) path else "/$path"
        }
        var why = ""
        if (type == "tls" || type == "https") {
            val dropped = ArrayList<String>()
            val options = tlsLine(obj.obj("tls"), server, dropped)
            if (options.isNotEmpty()) line += "?$options"
            if (dropped.isNotEmpty()) why = vtr(R.string.validation_resolver_tls_dropped, dropped.joinToString(", "))
        }
        return DnsttResolverLine(line, tcpFallback, why)
    }

    /** ImportResolverLines: under an import scope the lines are trimmed, checked and capped; otherwise kept as they are. */
    @JvmStatic
    fun importLines(lines: List<String>, flavor: ResolverFlavor, field: String): List<String> {
        if (!ParseDiag.active()) return lines
        val kept = ArrayList<String>()
        var truncated = false
        for (raw in lines) {
            val line = QtStrings.trimmed(raw)
            if (line.isEmpty()) continue
            if (kept.size >= MAX_IMPORT_LINES) {
                truncated = true
                break
            }
            val message = when (flavor) {
                ResolverFlavor.Dnstt, ResolverFlavor.VayDns -> ResolverChecks.dnsttLine(line)
                ResolverFlavor.MasterDns -> ResolverChecks.masterDnsLine(line)
                ResolverFlavor.Xdns -> ResolverChecks.xdnsLine(line)
            }
            if (acceptOptional(field, message, line)) kept.add(line)
        }
        if (truncated) ParseDiag.warn(field, vtr(R.string.validation_resolver_import_limit, MAX_IMPORT_LINES.toString()))
        return kept
    }

    /** XdnsResolverAddress: the address [build] gives an Xdns line; "" when the line adds none. */
    @JvmStatic
    fun xdnsAddress(line: String): String {
        val parsed = parseXdns(line)
        if (parsed.error.isNotEmpty() || parsed.kind != Kind.Url) return ""
        return xdnsText(parsed)
    }

    internal fun dnsttLineError(line: String): String {
        val parsed = parse(line, ResolverFlavor.Dnstt)
        return parsed.error.ifEmpty { rangeLimit(parsed, DNSTT_RANGE_HOSTS) }
    }

    internal fun masterDnsLineError(line: String): String {
        val parsed = parse(line, ResolverFlavor.MasterDns)
        return parsed.error.ifEmpty { rangeLimit(parsed, MASTERDNS_RANGE_HOSTS) }
    }

    internal fun xdnsLineError(line: String): String = parseXdns(line).error
}

/** The resolver Checks of ResolverSource.h: "" for a usable line, otherwise one translated sentence. */
object ResolverChecks {
    @JvmStatic
    fun dnsttLine(line: String): String = ResolverSources.dnsttLineError(line)

    @JvmStatic
    fun masterDnsLine(line: String): String = ResolverSources.masterDnsLineError(line)

    @JvmStatic
    fun xdnsLine(line: String): String = ResolverSources.xdnsLineError(line)
}
