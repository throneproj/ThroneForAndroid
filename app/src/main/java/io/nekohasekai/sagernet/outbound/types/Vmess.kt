package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.SecurityLevel
import io.nekohasekai.sagernet.outbound.vPacketEncoding
import io.nekohasekai.sagernet.outbound.common.Multiplex
import io.nekohasekai.sagernet.outbound.common.OUTBOUND_NETWORKS
import io.nekohasekai.sagernet.outbound.common.Tls
import io.nekohasekai.sagernet.outbound.common.Transport
import io.nekohasekai.sagernet.outbound.common.importOutboundNetwork
import io.nekohasekai.sagernet.outbound.common.reportGrpcCustomPath
import io.nekohasekai.sagernet.outbound.common.singBoxTransportType
import io.nekohasekai.sagernet.outbound.common.tlsForTransport
import io.nekohasekai.sagernet.outbound.common.transportForTls
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.link.LinkBuilder
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.link.LinkQuery
import io.nekohasekai.sagernet.outbound.link.XrayOnlyLinkLayer
import io.nekohasekai.sagernet.outbound.link.reportXrayOnlyLinkKeys
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.vtr

/** vmessSecurity (vmess.h). */
val vmessSecurity = listOf("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305", "aes-128-cfb")

/** The core matches security names exactly. */
private fun vmessImportSecurity(raw: String): String {
    val value = QtStrings.trimmed(raw).lowercase()
    if (value.isEmpty()) return "auto"
    if (value in vmessSecurity) return value
    ParseDiag.warn("security", vtr(R.string.validation_vmess_security_unknown), QtStrings.trimmed(raw))
    return "auto"
}

/** Throne's own links write none for the empty encoding. */
private fun vmessImportPacketEncoding(raw: String): String {
    val value = QtStrings.trimmed(raw)
    if (value == "none") return ""
    if (value in vPacketEncoding) return value
    ParseDiag.warn("packet_encoding", vtr(R.string.validation_vmess_packet_encoding_unknown), value)
    return ""
}

/** The entry's `tls` for TLS::ParseFromClash's tlsOn, read without a report: the TLS parse reports a malformed value itself. */
internal fun clashTlsOn(proxy: ClashProxy): Boolean = ParseDiag.scoped(ArrayList()) { proxy.bool("tls") }

/** The [Tls.exportToLink] items the V2RayN fields already carry; the rest travels in `throneExtra`. */
private val V2RAYN_TLS_KEYS = setOf("security", "sni", "allowInsecure", "alpn", "cs", "fp")

/** Panels write these V2RayN keys with their share-link spelling and meaning. */
private val V2RAYN_LINK_TLS_KEYS = listOf("sni", "alpn", "fp", "cs", "pcs", "pinSHA256", "ech", "pbk", "sid")

/**
 * A link that sets REALITY's ML-DSA-65 key (pqv), for a protocol Throne runs only on sing-box, which cannot check it:
 * reported, and true when the import must stop.
 */
internal fun refuseRealityPqv(query: LinkQuery, protocol: String): Boolean {
    if (!query.has("pbk") || QtStrings.trimmed(query.valueFully("pqv")).isEmpty()) return false
    reportRealityPqv(protocol)
    return true
}

private fun reportRealityPqv(protocol: String) {
    ParseDiag.error("pqv", vtr(R.string.validation_reality_pqv_singbox, protocol))
}

/** v2rayNText: generators write some V2RayN values as numbers, lists or (fm) objects. */
private fun v2rayNText(value: Any?): String = when (value) {
    is JsonObject -> value.toCompact()
    is JsonArray -> value.joinToString(",") { QtStrings.trimmed(JsonValues.variantToString(it)) }
    else -> QtStrings.trimmed(JsonValues.variantToString(value))
}

/** QUrlQuery::toString(FullyEncoded) of items added through queryLiteral: each value reads back exactly. */
private fun literalQuery(items: List<Pair<String, String>>): String =
    items.joinToString("&") { (k, v) -> LinkCodec.encodeQueryPart(k) + "=" + LinkCodec.encodeQueryPart(v).replace("+", "%2B") }

/** vmess (include/configs/outbounds/vmess.h, src/configs/outbounds/vmess.cpp). */
class Vmess : Outbound("vmess") {
    @JvmField var uuid: String = ""
    @JvmField var security: String = "auto"
    @JvmField var alter_id: Int = 0
    @JvmField var global_padding: Boolean = false
    @JvmField var authenticated_length: Boolean = false
    @JvmField var tls: Tls = Tls()
    @JvmField var packet_encoding: String = "xudp"

    /** tcp or udp restricts the outbound to that network; empty carries both. */
    @JvmField var network: String = ""
    @JvmField var transport: Transport = Transport()
    @JvmField var multiplex: Multiplex = Multiplex()

    override fun hasTls(): Boolean = true
    override fun hasMux(): Boolean = true
    override fun hasTransport(): Boolean = true
    override fun getTls(): Tls = tls
    override fun getMux(): Multiplex = multiplex
    override fun getTransport(): Transport = transport

    /**
     * vmess::ParseFromLink (vmess.cpp): the V2RayN base64 JSON form first (some generators append #name or use the
     * URL-safe alphabet), then the URL form.
     */
    override fun parseFromLink(link: String): Boolean {
        val payload = QtStrings.substrBefore(QtStrings.substrAfter(link, "vmess://"), "#")
        val linkN = Base64Strict.decodeToString(payload).ifEmpty { Base64Strict.decodeToString(payload, urlSafe = true) }
        if (linkN.isNotEmpty()) {
            val objN = JsonInput.parseObject(linkN)
            if (objN.isNotEmpty()) return parseV2RayN(objN)
        }

        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        val q = url.query
        super.parseFromLink(url)
        uuid = url.userName
        if (serverPort == 0) serverPort = 443
        security = vmessImportSecurity(q.valueFully("encryption"))
        transport.parseFromLink(url)
        if (refuseRealityPqv(q, "VMess")) return false
        tls.parseFromLink(url)
        multiplex.parseFromLink(url)
        // Xray reads vcn only under TLS.
        reportXrayOnlyLinkKeys(q, XrayOnlyLinkLayer.Tcp, if (tls.enabled && !tls.reality.enabled) emptyList() else listOf("vcn"))
        if (q.has("alterId")) alter_id = QtStrings.toInt(q.valueFully("alterId"))
        if (q.has("globalPadding")) global_padding = q.valueFully("globalPadding") == "true"
        if (q.has("authenticatedLength")) authenticated_length = q.valueFully("authenticatedLength") == "true"
        if (q.has("packetEncoding")) packet_encoding = vmessImportPacketEncoding(q.valueFully("packetEncoding"))
        return !(uuid.isEmpty() || server.isEmpty())
    }

    /** The V2RayN object of vmess::ParseFromLink: no base parse, so the dial fields come from `throneExtra` only. */
    private fun parseV2RayN(objN: JsonObject): Boolean {
        uuid = objN.string("id")
        server = Hosts.toAceHost(objN.string("add"))
        serverPort = objN.variantInt("port")
        name = objN.string("ps")
        alter_id = objN.variantInt("aid")

        var net = singBoxTransportType(objN.string("net"))
        if (net == "raw") net = "tcp"
        val rawHttp = (net.isEmpty() || net == "tcp") && objN.string("type") == "http"
        if (net == "h2" || rawHttp) net = "http"
        transport.type = net
        transport.host = objN.string("host")
        if (net == "grpc") transport.service_name = objN.string("path") else transport.path = objN.string("path")
        if (rawHttp) {
            transport.method = "GET"
            transport.path = QtStrings.trimmed(QtStrings.sectionFirstSkipEmpty(transport.path, ','))
        }
        transport.rawHttpHeader = rawHttp
        transport.takeWsEarlyData()

        val scy = objN.string("scy")
        if (scy.isNotEmpty()) security = vmessImportSecurity(scy)

        val tlsMode = QtStrings.trimmed(objN.string("tls")).lowercase()
        val reality = tlsMode == "reality"
        if (tlsMode.isNotEmpty() && tlsMode != "tls" && tlsMode != "none" && !reality) {
            ParseDiag.error("tls", vtr(R.string.validation_vmess_tls_mode), QtStrings.trimmed(objN.string("tls")))
        }
        if (tlsMode == "tls" || reality) {
            if (reality && v2rayNText(objN["pbk"]).isNotEmpty() && v2rayNText(objN["pqv"]).isNotEmpty()) {
                reportRealityPqv("VMess")
                return false
            }
            val tlsQuery = arrayListOf("security" to if (reality) "reality" else "tls")
            for (key in V2RAYN_LINK_TLS_KEYS) {
                val value = v2rayNText(objN[key])
                if (value.isNotEmpty()) tlsQuery.add(key to value)
            }
            val insecure = v2rayNText(if (objN.contains("insecure")) objN["insecure"] else objN["allowInsecure"])
            if (insecure == "1" || insecure == "true") tlsQuery.add("allowInsecure" to "1")
            tls.parseFromLink(LinkParser.parse("vmess://x@127.0.0.1:1?" + literalQuery(tlsQuery)))
        }
        val xrayOnlyQuery = ArrayList<Pair<String, String>>()
        for (key in listOf("fm", "finalmask", "vcn")) {
            // Xray checks certificate names only under TLS.
            if (key == "vcn" && tlsMode != "tls") continue
            val value = v2rayNText(objN[key])
            if (value.isNotEmpty()) xrayOnlyQuery.add(key to value)
        }
        reportXrayOnlyLinkKeys(LinkParser.parseQuery(literalQuery(xrayOnlyQuery)), XrayOnlyLinkLayer.Tcp)

        // throneExtra holds what the V2RayN schema cannot; the dummy authority only satisfies the URL parser
        val extra = objN.string("throneExtra")
        val extraQuery = LinkParser.parseQuery(extra)
        if (extra.isNotEmpty()) {
            val extraLink = LinkParser.parse("vmess://x@127.0.0.1:1?$extra")
            transport.parseFromLink(extraLink)
            multiplex.parseFromLink(extraLink)
            // Only under the V2RayN tls switch, so the extra never turns TLS on by itself.
            if (tls.enabled) tls.parseFromLink(extraLink)
            dial.parseFromLink(extraLink)
            if (extraQuery.has("globalPadding")) global_padding = extraQuery.valueFully("globalPadding") == "true"
            if (extraQuery.has("authenticatedLength")) authenticated_length = extraQuery.valueFully("authenticatedLength") == "true"
            if (extraQuery.has("packetEncoding")) packet_encoding = vmessImportPacketEncoding(extraQuery.valueFully("packetEncoding"))
        }
        // The extra's own serviceName was reported by its parse.
        if (transport.type == "grpc" && !extraQuery.has("serviceName")) reportGrpcCustomPath(transport.service_name, "path")

        return !(uuid.isEmpty() || server.isEmpty())
    }

    /** vmess::ParseFromClash (vmess.cpp): `packet-encoding` is copied even when absent, like the desktop. */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "vmess" || proxy.reportTlsWrapper("VMess")) return false
        baseParseFromClash(proxy)
        uuid = proxy.string("uuid")
        val cipher = proxy.string("cipher")
        if (cipher.isNotEmpty()) security = vmessImportSecurity(cipher)
        alter_id = proxy.int("alterId")
        global_padding = proxy.bool("global-padding")
        authenticated_length = proxy.bool("authenticated-length")
        // mihomo: xudp, from the flag or the encoding, wins over packetaddr, from the packet-addr flag, packetaddr or packet.
        val encoding = QtStrings.trimmed(proxy.string("packet-encoding"))
        packet_encoding = when {
            proxy.bool("xudp") || encoding == "xudp" -> "xudp"
            proxy.bool("packet-addr") || encoding == "packetaddr" || encoding == "packet" -> "packetaddr"
            else -> vmessImportPacketEncoding(encoding)
        }
        // Only an explicit udp: false turns UDP off; see ClashProxy.hasUdp.
        if (proxy.hasUdp && !proxy.bool("udp")) network = "tcp"
        tls.parseFromClash(node, clashTlsOn(proxy))
        transport.parseFromClash(proxy)
        multiplex.parseFromClash(proxy)
        return true
    }

    /** vmess::ParseFromJson (vmess.cpp): also the DB loader, so only an import normalizes security and packet encoding. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "vmess") return false
        super.parseFromJson(obj)
        if (obj.contains("uuid")) uuid = obj.string("uuid")
        if (obj.contains("security")) security = obj.string("security")
        if (obj.contains("alter_id")) alter_id = obj.int("alter_id")
        if (obj.contains("alter-id")) alter_id = obj.int("alter-id")
        if (obj.contains("global_padding")) global_padding = obj.bool("global_padding")
        if (obj.contains("global-padding")) global_padding = obj.bool("global-padding")
        if (obj.contains("authenticated_length")) authenticated_length = obj.bool("authenticated_length")
        if (obj.contains("packet_encoding")) packet_encoding = obj.string("packet_encoding")
        if (obj.contains("network")) network = if (ParseDiag.active()) importOutboundNetwork(obj["network"]) else obj.string("network")
        if (obj.contains("tls")) tls.parseFromJson(obj.obj("tls"))
        if (obj.contains("transport")) transport.parseFromJson(obj.obj("transport"))
        if (obj.contains("multiplex")) multiplex.parseFromJson(obj.obj("multiplex"))
        if (ParseDiag.active()) {
            security = vmessImportSecurity(security)
            packet_encoding = vmessImportPacketEncoding(packet_encoding)
        }
        return true
    }

    /** vmess::ExportToLink (vmess.cpp): always the V2RayN form; what that schema has no room for travels in `throneExtra`. */
    override fun exportToLink(): String {
        val rawHttp = transport.type == "http" && !tls.enabled
        val network = when {
            transport.type.isEmpty() || transport.type == "tcp" || rawHttp -> "tcp"
            transport.type == "http" -> "h2"
            else -> transport.type
        }
        val path = if (network == "grpc") transport.service_name else transport.path

        val extra = ArrayList<Pair<String, String>>()
        extra.addAll(transport.exportToLink(tls.enabled))
        extra.addAll(multiplex.exportToLink())
        if (global_padding) extra.add("globalPadding" to "true")
        if (authenticated_length) extra.add("authenticatedLength" to "true")
        if (packet_encoding != "xudp") extra.add("packetEncoding" to packet_encoding.ifEmpty { "none" })
        extra.addAll(tls.exportToLink().filter { it.first !in V2RAYN_TLS_KEYS })
        extra.addAll(baseLinkQuery())

        val obj = JsonObject()
        obj["v"] = "2"
        obj["ps"] = name
        obj["add"] = server
        obj["port"] = serverPort.toString()
        obj["id"] = uuid
        obj["aid"] = alter_id.toString()
        obj["scy"] = security.ifEmpty { "auto" }
        obj["net"] = network
        obj["type"] = if (rawHttp) "http" else "none"
        obj["host"] = transport.host
        obj["path"] = path
        obj["tls"] = if (tls.enabled) "tls" else ""
        obj["sni"] = tls.server_name
        obj["alpn"] = tls.alpn.joinToString(",")
        obj["fp"] = tls.utls.fingerPrint
        if (tls.cipher_suites.isNotEmpty()) obj["cs"] = tls.cipher_suites.joinToString(":")
        if (tls.insecure) obj["allowInsecure"] = "1"
        if (extra.isNotEmpty()) obj["throneExtra"] = LinkBuilder.formatQuery(extra)
        return "vmess://" + Base64Strict.encode(obj.toCompact())
    }

    /** vmess::ExportToJson (vmess.cpp): `packet_encoding` is always written, `security` only when it is not the default. */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "vmess"
        obj.merge(baseExportToJson())
        if (uuid.isNotEmpty()) obj["uuid"] = uuid
        if (security != "auto") obj["security"] = security
        if (alter_id > 0) obj["alter_id"] = alter_id
        if (global_padding) obj["global_padding"] = global_padding
        if (authenticated_length) obj["authenticated_length"] = authenticated_length
        obj["packet_encoding"] = packet_encoding
        if (network.isNotEmpty()) obj["network"] = network
        val tlsObj = tls.exportToJson()
        if (tlsObj.isNotEmpty()) obj["tls"] = tlsObj
        val transportObj = transport.exportToJson()
        if (transportObj.isNotEmpty()) obj["transport"] = transportObj
        val muxObj = multiplex.exportToJson()
        if (muxObj.isNotEmpty()) obj["multiplex"] = muxObj
        return obj
    }

    /** vmess::Build (vmess.cpp): the quic transport drops uTLS ([tlsForTransport]). */
    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "vmess"
        obj.merge(baseBuild(ctx))
        if (uuid.isNotEmpty()) obj["uuid"] = uuid
        if (security != "auto") obj["security"] = security
        if (alter_id > 0) obj["alter_id"] = alter_id
        if (global_padding) obj["global_padding"] = global_padding
        if (authenticated_length) obj["authenticated_length"] = authenticated_length
        obj["packet_encoding"] = packet_encoding
        if (network.isNotEmpty()) obj["network"] = network
        val tlsObj = tls.build(ctx)
        if (tlsObj.isNotEmpty()) obj["tls"] = tlsForTransport(tlsObj, transport.type)
        val transportObj = transport.build(ctx)
        if (transportObj.isNotEmpty()) obj["transport"] = transportForTls(transportObj, tlsObj)
        val muxObj = multiplex.build(ctx)
        if (muxObj.isNotEmpty()) obj["multiplex"] = muxObj
        return BuildResult(obj)
    }

    /** vmess::DisplayType (vmess.cpp). */
    override fun displayType(): String = "VMess"

    /** vmess::Validate (vmess.cpp). */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Error, "uuid", Validation.required(uuid))
        issues.addIssue(Severity.Error, "security", Validation.oneOf(security, vmessSecurity), security)
        issues.addIssue(Severity.Error, "packet_encoding", Validation.oneOf(packet_encoding, vPacketEncoding), packet_encoding)
        issues.addIssue(Severity.Error, "network", Validation.oneOf(network, OUTBOUND_NETWORKS), network)
    }

    /** vmess::GetSecurity (vmess.cpp): encrypted, but VMess without TLS still counts as insecure; a no-op cipher stays Raw. */
    override fun security(): SecurityInfo {
        val info = super.security()
        if (info.level == SecurityLevel.None && security != "none" && security != "zero") {
            return info.copy(label = "Insecure", level = SecurityLevel.Weak)
        }
        return info
    }
}
