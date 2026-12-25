package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.Multiplex
import io.nekohasekai.sagernet.outbound.common.OUTBOUND_NETWORKS
import io.nekohasekai.sagernet.outbound.common.Tls
import io.nekohasekai.sagernet.outbound.common.Transport
import io.nekohasekai.sagernet.outbound.common.importOutboundNetwork
import io.nekohasekai.sagernet.outbound.common.moveHostHeader
import io.nekohasekai.sagernet.outbound.common.tlsForTransport
import io.nekohasekai.sagernet.outbound.common.transportForTls
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.link.LinkBuilder
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.link.XrayOnlyLinkLayer
import io.nekohasekai.sagernet.outbound.link.isLinkFlagOn
import io.nekohasekai.sagernet.outbound.link.reportXrayOnlyLinkKeys
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.addIssue

/** Trojan (include/configs/outbounds/trojan.h, src/configs/outbounds/trojan.cpp). */
class Trojan : Outbound("trojan") {
    @JvmField var password: String = ""

    /** tcp or udp restricts the outbound to that network; empty carries both. */
    @JvmField var network: String = ""
    @JvmField var tls: Tls = Tls()
    @JvmField var multiplex: Multiplex = Multiplex()
    @JvmField var transport: Transport = Transport()

    override fun hasTls(): Boolean = true
    override fun hasMux(): Boolean = true
    override fun hasTransport(): Boolean = true
    override fun getTls(): Tls = tls
    override fun getMux(): Multiplex = multiplex
    override fun getTransport(): Transport = transport

    /** Trojan::ParseFromLink (trojan.cpp): port 443 and TLS by default, always true for a parsable URL. */
    override fun parseFromLink(link: String): Boolean {
        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        val q = url.query
        super.parseFromLink(url)
        // subconverter writes the password unescaped, so the parser splits it at its first ':'
        password = if (url.password.isEmpty()) url.userName else url.userName + ":" + url.password
        if (serverPort == 0) serverPort = 443
        tls.parseFromLink(url)
        // subconverter and trojan-gfw links leave security out; the core then takes the server address as the SNI
        if (!tls.enabled && QtStrings.trimmed(q.valueFully("security")).isEmpty()) tls.enabled = true
        transport.parseFromLink(url)
        // subconverter's only WebSocket marker; mihomo sends the SNI as the Host, the core the server address
        if (!q.has("type") && isLinkFlagOn(q.valueFully("ws"))) {
            transport.type = "ws"
            if (q.has("wspath")) transport.path = q.valueFully("wspath")
            transport.host = moveHostHeader(transport.headers, transport.host)
            if (!q.has("host") && transport.host.isEmpty()) transport.host = tls.server_name
            transport.takeWsEarlyData()
        }
        tls.nameFromLinkHost(server, transport.linkHost(q), true).let { if (it.isNotEmpty()) tls.server_name = it }
        multiplex.parseFromLink(url)
        // Xray reads vcn only under TLS.
        reportXrayOnlyLinkKeys(q, XrayOnlyLinkLayer.Tcp, if (tls.enabled && !tls.reality.enabled) emptyList() else listOf("vcn"))
        return true
    }

    /** Trojan::ParseFromClash (trojan.cpp). */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "trojan" || proxy.reportTlsWrapper("Trojan")) return false
        baseParseFromClash(proxy)
        password = proxy.string("password")
        if (proxy.tcpOnly) network = "tcp"
        tls.parseFromClash(proxy)
        tls.enabled = true
        transport.parseFromClash(proxy)
        multiplex.parseFromClash(proxy)
        return true
    }

    /** Trojan::ParseFromJson (trojan.cpp). */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "trojan") return false
        super.parseFromJson(obj)
        if (obj.contains("password")) password = obj.string("password")
        if (obj.contains("network")) network = importOutboundNetwork(obj["network"])
        if (obj.contains("tls")) tls.parseFromJson(obj.obj("tls"))
        if (obj.contains("transport")) transport.parseFromJson(obj.obj("transport"))
        if (obj.contains("multiplex")) multiplex.parseFromJson(obj.obj("multiplex"))
        return true
    }

    /** Trojan::ExportToLink (trojan.cpp): an explicit multiplex Off goes out as mux=false. */
    override fun exportToLink(): String {
        val url = LinkBuilder("trojan")
        url.host = server
        url.port = serverPort
        if (name.isNotEmpty()) url.fragment = name
        // a password missing from the link or JSON is a null QString on the desktop, which adds no user-info
        if (password.isNotEmpty()) url.setUserName(password)
        // a link without security comes back with TLS on
        if (tls.enabled) url.addQueryItems(tls.exportToLink()) else url.addQueryItem("security", "none")
        // Without a name parseFromLink would take the host, while this profile uses the server address.
        if (tls.nameFromLinkHost(server, transport.sentHost(), true).isNotEmpty()) url.addQueryItem("sni", server)
        if (transport.type.isNotEmpty()) url.addQueryItems(transport.exportToLink(tls.enabled))
        url.addQueryItems(multiplex.exportToLink())
        url.addQueryItems(baseLinkQuery())
        return url.build()
    }

    /** Trojan::ExportToJson (trojan.cpp). */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "trojan"
        obj.merge(baseExportToJson())
        if (password.isNotEmpty()) obj["password"] = password
        if (network.isNotEmpty()) obj["network"] = network
        val tlsObj = tls.exportToJson()
        if (tlsObj.isNotEmpty()) obj["tls"] = tlsObj
        val transportObj = transport.exportToJson()
        if (transportObj.isNotEmpty()) obj["transport"] = transportObj
        val muxObj = multiplex.exportToJson()
        if (muxObj.isNotEmpty()) obj["multiplex"] = muxObj
        return obj
    }

    /** Trojan::Build (trojan.cpp): the quic transport drops uTLS ([tlsForTransport]). */
    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "trojan"
        obj.merge(baseBuild(ctx))
        if (password.isNotEmpty()) obj["password"] = password
        if (network.isNotEmpty()) obj["network"] = network
        val tlsObj = tls.build(ctx)
        if (tlsObj.isNotEmpty()) obj["tls"] = tlsForTransport(tlsObj, transport.type)
        val transportObj = transport.build(ctx)
        if (transportObj.isNotEmpty()) obj["transport"] = transportForTls(transportObj, tlsObj)
        val muxObj = multiplex.build(ctx)
        if (muxObj.isNotEmpty()) obj["multiplex"] = muxObj
        return BuildResult(obj)
    }

    /** Trojan::DisplayType (trojan.cpp). */
    override fun displayType(): String = "Trojan"

    /** Trojan::Validate (trojan.cpp). */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Error, "password", Validation.required(password))
        issues.addIssue(Severity.Error, "network", Validation.oneOf(network, OUTBOUND_NETWORKS), network)
    }
}
