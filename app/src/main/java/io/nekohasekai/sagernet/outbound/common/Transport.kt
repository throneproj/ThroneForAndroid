package io.nekohasekai.sagernet.outbound.common

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import io.nekohasekai.sagernet.outbound.link.LinkQuery
import io.nekohasekai.sagernet.outbound.link.ParsedLink
import io.nekohasekai.sagernet.outbound.link.readLinkHeaders
import io.nekohasekai.sagernet.outbound.link.readQueryFlag
import io.nekohasekai.sagernet.validation.CommonChecks
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.readChecked
import io.nekohasekai.sagernet.validation.readQueryChecked
import io.nekohasekai.sagernet.validation.readQueryInt
import io.nekohasekai.sagernet.validation.vtr

/** singBoxTransports (transport.h): sing-box V2RayTransportOptions types; tcp (or empty) means no transport. */
val SING_BOX_TRANSPORTS = listOf("tcp", "ws", "httpupgrade", "http", "grpc", "quic")

/** SingBoxTransportType (transport.h): sing-box matches types exactly in lower case; websocket is Xray's alias, which share links and v2rayN JSON carry too. */
fun singBoxTransportType(type: String): String {
    val t = QtStrings.trimmed(type).lowercase()
    return if (t == "websocket") "ws" else t
}

/**
 * TlsForTransport (transport.cpp): sing-quic dials the quic transport with a std TLS config, which a uTLS one
 * refuses, so uTLS is dropped there. REALITY keeps it, since it cannot run without uTLS; validate refuses that profile.
 */
fun tlsForTransport(tls: JsonObject, transportType: String): JsonObject {
    if (transportType != "quic" || tls.contains("reality") || !tls.contains("utls")) return tls
    return tls.copy().also { it.remove("utls") }
}

/**
 * TransportForTls (transport.cpp): the built transport for the built TLS; sing-box ws sends the server address as the
 * Host, Xray the SNI. REALITY's server name is the camouflage target, which Xray never sends as the Host.
 */
fun transportForTls(transport: JsonObject, tls: JsonObject): JsonObject {
    val serverName = tls.string("server_name")
    if (transport.string("type") != "ws" || !tls.bool("enabled") || tls.contains("reality") || serverName.isEmpty()) return transport
    val headers = transport.obj("headers").copy()
    if (headers.keys().any { it.equals("Host", ignoreCase = true) }) return transport
    headers["Host"] = serverName
    return transport.copy().also { it["headers"] = headers }
}

/** ReportGrpcCustomPath (transport.cpp): Xray and mihomo dial a service name that starts with / as the request path, which sing-box cannot. */
fun reportGrpcCustomPath(serviceName: String, field: String) {
    if (!serviceName.startsWith('/')) return
    ParseDiag.warn(field, vtr(R.string.validation_transport_grpc_custom_path), serviceName)
}

/** outboundNetworks (transport.h): sing-box's network restriction on VMess, VLESS and Trojan; empty carries both TCP and UDP. */
val OUTBOUND_NETWORKS = listOf("", "tcp", "udp")

/** ImportOutboundNetwork (transport.cpp): a sing-box network (tcp, udp, or a list of them) as an [OUTBOUND_NETWORKS] item; an unknown one is reported. */
fun importOutboundNetwork(value: Any?): String {
    val raw = if (value is JsonArray) value.map { it as? String ?: "" } else listOf(value as? String ?: "")
    val items = Validation.items(raw.joinToString(",").lowercase(), Validation.Split.Comma)
    if (items.all { it == "tcp" || it == "udp" }) return if ("tcp" in items && "udp" in items) "" else items.firstOrNull() ?: ""
    ParseDiag.warn("network", vtr(R.string.validation_snell_network_unknown), items.joinToString(","))
    return ""
}

/** kXrayEarlyDataHeader (utils.h): the only header Xray sends ws early data in; sing-box and mihomo can also send it in another one or in the path. */
internal const val XRAY_EARLY_DATA_HEADER = "Sec-WebSocket-Protocol"

/** Whether [item] of a path's query is its ed, which may be percent-encoded. */
internal fun isEarlyDataItem(item: String): Boolean = LinkCodec.decodeFully(item.substringBefore('=')) == "ed"

/**
 * TakePathEarlyData (utils.cpp), Xray's rule for a ws or httpupgrade path: the first ed item is the early data length,
 * and the path is sent without any ed item. Null when there is none or the first is empty.
 */
internal fun takePathEarlyData(path: String): Pair<String, Int>? {
    val mark = path.indexOf('?')
    if (mark < 0) return null
    val kept = ArrayList<String>()
    var value: String? = null
    // Older rows hold ed behind a second '?', as in /ws?x=y?ed=2048.
    for (item in QtStrings.splitSkipEmpty(path.substring(mark + 1).replace("?ed=", "&ed="), "&")) {
        if (!isEarlyDataItem(item)) kept.add(item)
        else if (value == null) value = LinkCodec.decodeFully(item.substringAfter('=', ""))
    }
    if (value.isNullOrEmpty()) return null
    val rest = if (kept.isEmpty()) path.substring(0, mark) else path.substring(0, mark + 1) + kept.joinToString("&")
    return rest to maxOf(0, QtStrings.toInt(value))
}

/**
 * MoveHostHeader (utils.cpp): drops the Host headers and returns the host, from the exact name before other letter case;
 * a [host] with a value outranks them.
 */
internal fun moveHostHeader(headers: MutableList<String>, host: String): String {
    var result = host
    // Older versions stored the host field as Host, even beside a header in other letter case.
    for (ignoreCase in listOf(false, true)) {
        var i = 0
        while (i + 1 < headers.size) {
            if (!QtStrings.trimmed(headers[i]).equals("Host", ignoreCase)) {
                i += 2
                continue
            }
            if (result.isEmpty()) result = Hosts.toAceHost(QtStrings.trimmed(headers[i + 1]))
            headers.subList(i, i + 2).clear()
        }
    }
    return result
}

/** ReadClashWsHeaders (utils.cpp): mihomo sends the ws-opts Host header as the HTTP Host and uses servername only for the SNI. */
internal fun readClashWsHeaders(proxy: ClashProxy, headers: MutableList<String>): String {
    for ((key, value) in proxy.obj("ws-opts").stringMap("headers")) headers += listOf(key, value)
    return moveHostHeader(headers, "").ifEmpty { QtStrings.trimmed(proxy.string("servername")) }
}

/** ClashTlsName (utils.cpp), mihomo's TLS name: servername, for VMess and VLESS over [network] ws the Host header, then the server. */
internal fun clashTlsName(proxy: ClashProxy, network: String): String {
    var name = QtStrings.trimmed(proxy.string("servername")).ifEmpty { QtStrings.trimmed(proxy.string("sni")) }
    if (name.isEmpty() && (proxy.type == "vmess" || proxy.type == "vless") && network == "ws" &&
        proxy.obj("reality-opts").string("public-key").isEmpty()
    ) {
        name = tlsNameFromHost(ParseDiag.scoped(ArrayList()) { readClashWsHeaders(proxy, ArrayList()) })
    }
    return name.ifEmpty { QtStrings.trimmed(proxy.string("server")) }
}

/** TlsNameFromHost (utils.cpp): the first host of a Host value without its port, empty unless that is a domain name. */
private fun tlsNameFromHost(host: String): String {
    val first = Validation.items(host, Validation.Split.Comma).firstOrNull() ?: return ""
    val name = if (first.count { it == ':' } == 1 && '/' !in first) first.substringBefore(':') else first
    return if (name.isEmpty() || Hosts.isIpAddress(name) || Validation.host(name).isNotEmpty()) "" else Hosts.toAceHost(name)
}

/**
 * LinkTlsName (utils.cpp): the TLS name a share link without one takes from its [host]; empty also when the server
 * address is that name already. [ipServerOnly]: a link format whose missing name means the server address, so only an
 * IP address gives way.
 */
internal fun linkTlsName(server: String, host: String, ipServerOnly: Boolean): String {
    if (ipServerOnly && !Hosts.isIpAddress(server)) return ""
    return tlsNameFromHost(host).takeUnless { it.equals(server, ignoreCase = true) }.orEmpty()
}

/** The core decodes each type strictly, so a key kept from another type in the editor would refuse to start. */
private val TRANSPORT_KEYS = mapOf(
    "http" to listOf("host", "path", "method", "headers", "idle_timeout", "ping_timeout"),
    "ws" to listOf("path", "headers", "max_early_data", "early_data_header_name"),
    "quic" to emptyList(),
    "grpc" to listOf("service_name", "idle_timeout", "ping_timeout", "permit_without_stream"),
    "httpupgrade" to listOf("host", "path", "headers"),
)

/** What a stored [transport] keeps from another type; [Transport.build] drops it. */
fun foreignTransportKeys(transport: JsonObject): List<String> {
    val own = TRANSPORT_KEYS[transport.string("type")] ?: return emptyList()
    return transport.keys().filter { it != "type" && it !in own }
}

/** The Checks of transport.h. */
object TransportChecks {
    @JvmStatic
    fun transportType(type: String): String {
        val t = QtStrings.trimmed(type)
        if (t.isEmpty() || t in SING_BOX_TRANSPORTS) return ""
        return vtr(R.string.validation_transport_type, t)
    }

    /** A warning: the Host header may carry a port; http takes a comma list. */
    @JvmStatic
    fun transportHost(host: String, type: String): String = CommonChecks.hostHeader(host, type == "http")

    /** [tls]: TLS is on; [reality]: the Reality key is set. [utls] is not an error: see [quicTransportUtls]. */
    @Suppress("UNUSED_PARAMETER")
    @JvmStatic
    fun quicTransport(tls: Boolean, utls: Boolean, reality: Boolean): String = when {
        !tls -> vtr(R.string.validation_transport_quic_tls)
        reality -> vtr(R.string.validation_transport_quic_reality)
        else -> ""
    }

    /** A warning: [utls] is the profile's own fingerprint (not unsafe), which [tlsForTransport] drops. */
    @JvmStatic
    fun quicTransportUtls(utls: Boolean): String = if (utls) vtr(R.string.validation_transport_quic_utls) else ""
}

/** clashNetwork (transport.cpp), for sing-box only: a node that names no network gets the one whose options it holds. */
internal fun clashNetwork(proxy: ClashProxy): String {
    return when {
        proxy.network.isNotEmpty() -> proxy.network
        proxy.obj("ws-opts").string("path").isNotEmpty() -> "ws"
        proxy.obj("grpc-opts").string("grpc-service-name").isNotEmpty() -> "grpc"
        proxy.obj("h2-opts").string("path").isNotEmpty() -> "h2"
        proxy.obj("http-opts").string("method").isNotEmpty() -> "http"
        else -> "tcp"
    }
}

/** IsRawHttpLink (transport.cpp): a link that asks for Xray's raw TCP HTTP header, which sing-box can only imitate in plaintext. */
fun isRawHttpLink(query: LinkQuery): Boolean =
    singBoxTransportType(query.valueFully("type")).let { it.isEmpty() || it == "tcp" || it == "raw" } && query.valueFully("headerType") == "http"

/** Transport (include/configs/common/transport.h, src/configs/common/transport.cpp): the sing-box V2Ray transport. */
class Transport {
    @JvmField var type: String = ""
    @JvmField var host: String = ""
    @JvmField var path: String = ""
    @JvmField var method: String = ""
    @JvmField var headers: MutableList<String> = ArrayList()
    @JvmField var idle_timeout: String = ""
    @JvmField var ping_timeout: String = ""
    @JvmField var max_early_data: Int = 0
    @JvmField var early_data_header_name: String = ""
    @JvmField var service_name: String = ""
    @JvmField var permit_without_stream: Boolean = false

    /** Never persisted: the parsed source asked for the raw TCP HTTP header, which sing-box reproduces only without TLS. */
    @JvmField var rawHttpHeader: Boolean = false

    /**
     * Transport::TakeWsEarlyData (transport.cpp): moves Xray's early data, an ed item anywhere in a ws or httpupgrade
     * path's query, into max_early_data; sing-box would send the item escaped inside the path, which an Xray server refuses.
     */
    fun takeWsEarlyData() {
        if (type != "ws" && type != "httpupgrade") return
        val (rest, length) = takePathEarlyData(path) ?: return
        path = rest
        max_early_data = length
        if (length > 0) early_data_header_name = XRAY_EARLY_DATA_HEADER
    }

    /** Transport::SentHost (transport.cpp): the host that ws, httpupgrade and http send; empty for the other types. */
    fun sentHost(): String = when (type) {
        // An edited profile keeps a Host typed among the headers there until it is loaded again.
        "ws" -> moveHostHeader(ArrayList(headers), host)
        "httpupgrade", "http" -> host
        else -> ""
    }

    /** Transport::LinkHost (transport.cpp): the same for the link it was read from; for gRPC the authority, which sing-box cannot send. */
    fun linkHost(query: LinkQuery): String = if (type == "grpc") query.valueFully("authority") else sentHost()

    /** Transport::ParseFromLink (transport.cpp). */
    fun parseFromLink(url: ParsedLink): Boolean {
        if (!url.isValid) return false
        val q = url.query
        val linkType = singBoxTransportType(q.valueFully("type"))
        val rawHttp = isRawHttpLink(q)
        if (q.has("type")) type = if (linkType == "raw") "tcp" else linkType
        if (rawHttp || type == "h2") {
            type = "http"
            method = "GET"
        }
        // a link naming no transport (the throneExtra of a V2RayN link) keeps what the first parse found
        if (q.has("type") || rawHttp) rawHttpHeader = rawHttp
        if (q.has("host")) host = QtStrings.trimmed(q.valueFully("host"))
        if (q.has("path")) path = q.valueFully("path")
        // the raw header's server accepts any of its comma-listed paths, while sing-box sends exactly one
        if (rawHttp) path = QtStrings.trimmed(QtStrings.sectionFirstSkipEmpty(path, ','))
        method = readQueryChecked(q, "method", method) { Validation.httpToken(it) }
        if (q.has("headers")) headers = readLinkHeaders(q)
        if (type == "ws") host = moveHostHeader(headers, host)
        idle_timeout = readQueryChecked(q, "idle_timeout", idle_timeout) { Validation.duration(it) }
        ping_timeout = readQueryChecked(q, "ping_timeout", ping_timeout) { Validation.duration(it) }
        max_early_data = readQueryInt(q, "max_early_data", max_early_data)
        if (q.has("early_data_header_name")) early_data_header_name = q.valueFully("early_data_header_name")
        if (type == "ws" || type == "httpupgrade") {
            // Older Throne links of Xray profiles carry the length under this key; other clients can name another header beside it.
            val xrayLength = readQueryInt(q, "ed", 0)
            if (xrayLength > 0) {
                max_early_data = xrayLength
                early_data_header_name = QtStrings.trimmed(q.valueFully("eh")).ifEmpty { XRAY_EARLY_DATA_HEADER }
            }
        }
        if (q.has("serviceName")) service_name = q.valueFully("serviceName")
        permit_without_stream = readQueryFlag(q, "permit_without_stream", permit_without_stream)
        takeWsEarlyData()
        if (type == "grpc") reportGrpcCustomPath(service_name, "serviceName")
        return true
    }

    /** Transport::ParseFromJson (transport.cpp); also the DB loader, so only an import ([ParseDiag.active]) drops values. */
    fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty()) return false
        if (obj.contains("type")) type = singBoxTransportType(obj.string("type"))
        if (obj.contains("host")) {
            host = QtStrings.trimmed(if (obj.isArray("host")) obj.array("host").strings().joinToString(",") else obj.string("host"))
        }
        if (obj.contains("path")) path = obj.string("path")
        method = readChecked(obj, "method", method, "transport.") { Validation.httpToken(it) }
        if (obj.contains("headers") && obj.isObject("headers")) {
            headers = JsonValues.objectToPairList(obj.obj("headers"))
            if (type == "ws") host = moveHostHeader(headers, host)
        }
        idle_timeout = readChecked(obj, "idle_timeout", idle_timeout, "transport.") { Validation.duration(it) }
        ping_timeout = readChecked(obj, "ping_timeout", ping_timeout, "transport.") { Validation.duration(it) }
        if (obj.contains("max_early_data")) max_early_data = obj.int("max_early_data")
        if (obj.contains("early_data_header_name")) early_data_header_name = obj.string("early_data_header_name")
        if (obj.contains("service_name")) service_name = obj.string("service_name")
        if (obj.contains("permit_without_stream")) permit_without_stream = obj.bool("permit_without_stream")
        takeWsEarlyData()
        return true
    }

    /**
     * Transport::ParseFromClash (transport.cpp): the options of the node's [clashNetwork]; false for tcp and, with a
     * Warning, for an unknown network.
     */
    fun parseFromClash(proxy: ClashProxy): Boolean {
        val network = clashNetwork(proxy)
        if (network == "ws") {
            val ws = proxy.obj("ws-opts")
            if (ws.bool("v2ray-http-upgrade")) {
                type = "httpupgrade"
            } else {
                type = "ws"
                early_data_header_name = ws.string("early-data-header-name")
                max_early_data = ws.int("max-early-data")
            }
            host = readClashWsHeaders(proxy, headers)
            path = ws.string("path")
            takeWsEarlyData()
            return true
        }
        if (network == "grpc") {
            type = "grpc"
            // mihomo dials /GunService/Tun without a name, sing-box would dial //Tun.
            service_name = proxy.obj("grpc-opts").string("grpc-service-name").ifEmpty { "GunService" }
            reportGrpcCustomPath(service_name, "grpc-opts.grpc-service-name")
            return true
        }
        if (network == "h2") {
            val h2 = proxy.obj("h2-opts")
            type = "http"
            h2.strings("host").firstOrNull()?.let { host = QtStrings.trimmed(it) }
            path = h2.string("path")
            return true
        }
        if (network == "http") {
            val http = proxy.obj("http-opts")
            type = "http"
            for ((key, values) in http.stringListMap("headers")) {
                if (host.isEmpty() && key.equals("host", ignoreCase = true)) host = QtStrings.trimmed(values.firstOrNull() ?: "")
            }
            http.strings("path").firstOrNull()?.let { path = it }
            // mihomo sends GET without a method, sing-box would send PUT.
            method = QtStrings.trimmed(http.string("method")).ifEmpty { "GET" }
            rawHttpHeader = true
            return true
        }
        if (network != "tcp") ParseDiag.warn("network", vtr(R.string.validation_transport_clash_network), network)
        return false
    }

    /**
     * Transport::ExportToLink (transport.cpp). In plaintext the http transport is the raw HTTP header, which other
     * clients spell type=tcp&headerType=http.
     */
    fun exportToLink(tlsEnabled: Boolean): List<Pair<String, String>> {
        if (type.isEmpty() || type == "tcp") return emptyList()
        val q = ArrayList<Pair<String, String>>()
        if (type == "http" && !tlsEnabled) {
            q.add("type" to "tcp")
            q.add("headerType" to "http")
        } else {
            q.add("type" to type)
        }
        if (host.isNotEmpty()) q.add("host" to host)
        if (path.isNotEmpty()) q.add("path" to path)
        if (method.isNotEmpty()) q.add("method" to method)
        if (headers.isNotEmpty()) q.add("headers" to headers.joinToString("|"))
        if (idle_timeout.isNotEmpty()) q.add("idle_timeout" to idle_timeout)
        if (ping_timeout.isNotEmpty()) q.add("ping_timeout" to ping_timeout)
        if (max_early_data > 0) q.add("max_early_data" to max_early_data.toString())
        if (early_data_header_name.isNotEmpty()) q.add("early_data_header_name" to early_data_header_name)
        if (service_name.isNotEmpty()) q.add("serviceName" to service_name)
        if (permit_without_stream) q.add("permit_without_stream" to "true")
        return q
    }

    /** Transport::ExportToJson (transport.cpp). */
    fun exportToJson(): JsonObject {
        val obj = JsonObject()
        if (type.isEmpty() || type == "tcp") return obj
        obj["type"] = type
        // A path typed in the editor may still carry the ed item.
        val taken = if (type == "ws" || type == "httpupgrade") takePathEarlyData(path) else null
        val exportPath = taken?.first ?: path
        val earlyData = taken?.second ?: max_early_data
        val earlyDataHeader = if (taken != null && earlyData > 0) XRAY_EARLY_DATA_HEADER else early_data_header_name
        if (exportPath.isNotEmpty()) obj["path"] = exportPath
        if (earlyData > 0) obj["max_early_data"] = earlyData
        if (earlyDataHeader.isNotEmpty()) obj["early_data_header_name"] = earlyDataHeader
        if (method.isNotEmpty()) obj["method"] = method
        if (headers.isNotEmpty()) obj["headers"] = JsonValues.pairListToObject(headers)
        if (host.isNotEmpty()) {
            if (type == "http" || type == "httpupgrade") obj["host"] = Hosts.toAceHost(host)
            if (type == "ws") {
                val headersObj = obj["headers"] as? JsonObject ?: JsonObject()
                headersObj["Host"] = Hosts.toAceHost(host)
                obj["headers"] = headersObj
            }
        }
        if (idle_timeout.isNotEmpty()) obj["idle_timeout"] = idle_timeout
        if (ping_timeout.isNotEmpty()) obj["ping_timeout"] = ping_timeout
        if (service_name.isNotEmpty()) obj["service_name"] = service_name
        if (permit_without_stream) obj["permit_without_stream"] = true
        return obj
    }

    /** Transport::ExportIdentity (transport.cpp). */
    fun exportIdentity(): JsonObject {
        val obj = JsonObject()
        if (type.isEmpty() || type == "tcp") return obj
        obj["type"] = type
        return obj
    }

    /** Transport::Build (transport.cpp): a comma list of http hosts becomes an array of trimmed hosts; keys of other types are dropped. */
    fun build(ctx: BuildContext): JsonObject {
        val obj = exportToJson()
        val exported = obj.string("host")
        if (type == "http" && exported.contains(',')) {
            val hosts = QtStrings.splitSkipEmpty(exported, ",").map { QtStrings.trimmed(it) }
            obj["host"] = JsonValues.stringArray(hosts)
        }
        for (key in foreignTransportKeys(obj)) obj.remove(key)
        return obj
    }

    /** Transport::Validate (transport.cpp); see [TransportChecks.quicTransport] for the flags. */
    fun validate(issues: MutableList<Issue>, tls: Boolean, utls: Boolean, reality: Boolean) {
        issues.addIssue(Severity.Error, "transport.type", TransportChecks.transportType(type), type)
        if (type == "http" || type == "ws" || type == "httpupgrade") {
            issues.addIssue(Severity.Warning, "transport.host", TransportChecks.transportHost(host, type), host)
        }
        if (type == "http") issues.addIssue(Severity.Warning, "transport.method", Validation.httpToken(method), method)
        if (type == "http" || type == "grpc") {
            issues.addIssue(Severity.Error, "transport.idle_timeout", Validation.duration(idle_timeout), idle_timeout)
            issues.addIssue(Severity.Error, "transport.ping_timeout", Validation.duration(ping_timeout), ping_timeout)
        }
        if (type == "quic") {
            issues.addIssue(Severity.Error, "transport.type", TransportChecks.quicTransport(tls, utls, reality))
            if (tls && !reality) issues.addIssue(Severity.Warning, "tls.utls.fingerprint", TransportChecks.quicTransportUtls(utls))
        }
    }
}
