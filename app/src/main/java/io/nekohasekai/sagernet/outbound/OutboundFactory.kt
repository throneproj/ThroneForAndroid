package io.nekohasekai.sagernet.outbound

import io.nekohasekai.sagernet.outbound.common.XrayChecks
import io.nekohasekai.sagernet.outbound.common.isRawHttpLink
import io.nekohasekai.sagernet.outbound.common.normalizeXrayNetwork
import io.nekohasekai.sagernet.outbound.common.xrayNetworks
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.link.readLinkSecurity

/**
 * NewOutboundByType (src/configs/common/Protocols.cpp) and useXrayVless (src/configs/common/utils.cpp:50-72).
 */
object OutboundFactory {

    /** Const.hpp:70-74 Xray::XrayVlessPreference; the default is SettingsRepo.h:303. */
    enum class XrayVlessPreference { XhttpOnly, XhttpAndReality, AllVLESS }

    @JvmField
    val DEFAULT_XRAY_VLESS_PREFERENCE: XrayVlessPreference = XrayVlessPreference.XhttpAndReality

    /** NewOutboundByType: an [InvalidOutbound] (invalid=true) for unknown and unsupported types. */
    @JvmStatic
    fun newByType(type: String): Outbound = Protocols.find(type)?.create?.invoke() ?: InvalidOutbound(type)

    /** VlessTraits (utils.h): what the choice between sing-box and Xray VLESS reads, from a link or any other import format. */
    class VlessTraits(
        /** An [xrayNetworks] name, else the format's own spelling; empty for the default. */
        @JvmField val transport: String = "",
        @JvmField val reality: Boolean = false,
        /** Carries a value only Xray runs. */
        @JvmField val xrayOnly: Boolean = false,
        @JvmField val rawHttpOverTls: Boolean = false,
    )

    /** useXrayVless(VlessTraits) (utils.cpp): whether a VLESS profile needs the Xray core. */
    @JvmStatic
    @JvmOverloads
    fun useXrayVless(traits: VlessTraits, preference: XrayVlessPreference = DEFAULT_XRAY_VLESS_PREFERENCE): Boolean {
        val transport = traits.transport
        // Throne's Xray stream refuses any other network, which sing-box VLESS may still carry (http, quic), but it would drop the Xray-only values.
        if (transport.isNotEmpty() && transport !in xrayNetworks) return traits.xrayOnly
        // sing-box has no mKCP, so even a profile Xray refuses goes there to get Xray's reason.
        if (transport == "kcp") return true
        // Xray refuses REALITY over ws and httpupgrade, which sing-box carries.
        if (!traits.xrayOnly && traits.reality && XrayChecks.xrayRealityNetwork("reality", transport).isNotEmpty()) return false
        return traits.xrayOnly ||
            preference == XrayVlessPreference.AllVLESS ||
            traits.rawHttpOverTls ||
            transport == "xhttp" ||
            transport == "xdrive" ||
            (traits.reality && preference == XrayVlessPreference.XhttpAndReality)
    }

    /** useXrayVless (utils.cpp): whether a vless:// link needs the Xray core. */
    @JvmStatic
    @JvmOverloads
    fun useXrayVless(link: String, preference: XrayVlessPreference = DEFAULT_XRAY_VLESS_PREFERENCE): Boolean {
        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        val query = url.query
        val transport = normalizeXrayNetwork(QtStrings.trimmed(query.valueFully("type")))
        val encryption = query.valueFully("encryption")
        val tls = readLinkSecurity(query)
        val reality = tls.security == "reality"
        val xrayOnly = query.has("fm") ||
            query.has("finalmask") ||
            // sing-box has no counterpart to verifyPeerCertByName
            query.has("vcn") ||
            // sing-box rejects the CBC suites `cs` is used for; Xray accepts them with fp=unsafe
            query.has("cs") ||
            // sing-box VLESS takes only "" and xtls-rprx-vision
            QtStrings.trimmed(query.valueFully("flow")).lowercase() == "xtls-rprx-vision-udp443" ||
            (encryption.isNotEmpty() && encryption != "none") ||
            query.valueFully("extra").isNotEmpty() ||
            // sing-box REALITY cannot verify the ML-DSA-65 signature
            (reality && QtStrings.trimmed(query.valueFully("pqv")).isNotEmpty()) ||
            // sing-box's gRPC escapes a custom path (a service name starting with '/'), which Xray dials
            (transport == "grpc" && query.valueFully("serviceName").startsWith('/'))
        // sing-box's http transport speaks the raw HTTP header only in plaintext; TLS (which a bare sni also enables) turns it into h2
        val rawHttpOverTls = isRawHttpLink(query) && tls.enablesTls
        return useXrayVless(VlessTraits(transport, reality, xrayOnly, rawHttpOverTls), preference)
    }
}
