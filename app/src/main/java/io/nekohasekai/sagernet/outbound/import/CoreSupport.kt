package io.nekohasekai.sagernet.outbound.import

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.common.Transport
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.types.Custom
import io.nekohasekai.sagernet.validation.vtr

/**
 * Issue #63 (Android only): a node the core it would run in rejects, or that the parse silently turned into plain
 * TCP, is not imported. Each check returns the reason for the import log, or null when the core can run the node;
 * what the profile's own validation already reports is not checked again. The sets follow the pinned cores: sing-box
 * constant/v2ray.go, Xray infra/conf/xray.go and infra/conf/transport_internet.go.
 */
internal object CoreSupport {

    /** sing-box's V2Ray transports; empty and "tcp" mean none. */
    private val SING_BOX_TRANSPORTS = setOf("", "tcp", "http", "ws", "quic", "grpc", "httpupgrade")

    /** The Clash networks Transport.parseFromClash maps, to the transport types each may become. */
    private val CLASH_NETWORKS = mapOf(
        "ws" to setOf("ws", "httpupgrade"),
        "h2" to setOf("http"),
        "http" to setOf("http"),
        "grpc" to setOf("grpc"),
    )

    /** outboundConfigLoader; Xray matches protocols lower-cased. */
    private val XRAY_PROTOCOLS = setOf(
        "block", "blackhole", "loopback", "direct", "freedom", "http", "shadowsocks", "socks", "vless", "vmess",
        "trojan", "hysteria", "masque", "dns", "wireguard",
    )

    /** TransportProtocol.Build: h2, h3, http and quic are removed, anything else unknown (custom Xray outbounds). */
    private val XRAY_NETWORKS = setOf(
        "raw", "tcp", "xhttp", "splithttp", "kcp", "mkcp", "grpc", "ws", "websocket", "httpupgrade", "hysteria", "masque",
        "xdrive",
    )

    /** StreamConfig.Build: REALITY only over RAW, XHTTP and gRPC. */
    private val XRAY_REALITY_NETWORKS = setOf("raw", "tcp", "xhttp", "splithttp", "grpc")

    /**
     * Why the core [outbound] would run in cannot run it; null when it can. Only what [Outbound.validate] leaves
     * out: it already reports the Xray stream's network and security, the Shadowsocks plugin, the transport type and
     * QUIC without TLS.
     */
    fun problem(outbound: Outbound): String? = when {
        outbound is Custom -> customProblem(outbound)
        outbound.hasTransport() && !outbound.isXray() -> transportProblem(outbound.getTransport(), outbound.getTls().enabled)
        else -> null
    }

    /**
     * What the Clash entry asked for that its parse dropped without a trace; null when nothing was lost. An
     * unsupported Shadowsocks plugin is reported by Shadowsocks.parseFromClash itself.
     */
    fun clashProblem(proxy: ClashProxy, outbound: Outbound): String? {
        if (outbound.isXray() || !outbound.hasTransport()) return null
        val network = proxy.network
        if (network.isEmpty() || network == "tcp") return null
        if (CLASH_NETWORKS[network]?.contains(outbound.getTransport().type) == true) return null
        return transportTypeProblem(network) ?: vtr(R.string.validation_import_core_clash_network, network)
    }

    private fun transportProblem(transport: Transport, tls: Boolean): String? {
        // with TLS on, sing-box's http transport speaks HTTP/2 (v2rayhttp/client.go), which a raw-header server does not
        if (transport.type == "http" && transport.rawHttpHeader && tls) return vtr(R.string.validation_import_core_http_header_tls)
        return null
    }

    private fun transportTypeProblem(type: String): String? = when {
        type in SING_BOX_TRANSPORTS -> null
        type == "xhttp" || type == "splithttp" -> vtr(R.string.validation_import_core_xhttp)
        else -> vtr(R.string.validation_import_core_singbox_transport, type)
    }

    private fun customProblem(custom: Custom): String? = when (custom.subtype) {
        Custom.CUSTOM_OUTBOUND -> custom.configObject().let {
            if (it.string("type") == "shadowsocksr") vtr(R.string.validation_import_singbox_unsupported, "shadowsocksr")
            else transportTypeProblem(it.obj("transport").string("type"))
        }
        Custom.CUSTOM_XRAY_OUTBOUND -> xrayOutboundProblem(custom.configObject())
        // Xray refuses the whole config when one outbound does not build
        Custom.CUSTOM_XRAY_FULL_CONFIG -> custom.configObject().array("outbounds").withIndex().firstNotNullOfOrNull { (i, o) ->
            val out = o as? JsonObject ?: return@firstNotNullOfOrNull null
            xrayOutboundProblem(out)?.let { vtr(R.string.validation_import_core_xray_config_outbound, out.string("tag").ifEmpty { "#${i + 1}" }, it) }
        }
        else -> null
    }

    private fun xrayOutboundProblem(out: JsonObject): String? {
        val protocol = out.string("protocol")
        if (protocol.lowercase() !in XRAY_PROTOCOLS) return vtr(R.string.validation_import_core_xray_protocol, protocol)
        val stream = out.obj("streamSettings")
        // `method` overrides `network`
        val network = (if (stream.contains("method")) stream.string("method") else stream.string("network"))
            .lowercase().ifEmpty { "raw" }
        if (network !in XRAY_NETWORKS) return vtr(R.string.validation_import_core_xray_transport, network)
        xraySecurityProblem(stream.string("security"), network)?.let { return it }
        // xray.go: only the masque outbound builds over the masque transport
        if (network == "masque" && protocol.lowercase() != "masque") return vtr(R.string.validation_import_core_xray_masque)
        return null
    }

    private fun xraySecurityProblem(security: String, network: String): String? = when (security.lowercase()) {
        "", "none", "tls" -> null
        "reality" -> if (network.lowercase() in XRAY_REALITY_NETWORKS) null else vtr(R.string.validation_import_core_xray_reality)
        else -> vtr(R.string.validation_import_core_xray_security, security)
    }
}
