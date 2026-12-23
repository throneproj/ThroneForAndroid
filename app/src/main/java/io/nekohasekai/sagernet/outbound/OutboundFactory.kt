package io.nekohasekai.sagernet.outbound

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.common.DnsTunnels
import io.nekohasekai.sagernet.outbound.common.XrayChecks
import io.nekohasekai.sagernet.outbound.common.normalizeXrayNetwork
import io.nekohasekai.sagernet.outbound.common.xrayNetworks
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.link.LinkQuery
import io.nekohasekai.sagernet.outbound.types.Http
import io.nekohasekai.sagernet.outbound.types.MasqueClient
import io.nekohasekai.sagernet.outbound.types.Shadowsocks
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.validation.vtr
import java.util.concurrent.ConcurrentHashMap

/**
 * NewOutboundByType (src/configs/common/OutboundFactory.cpp:33-65), the link scheme table and link dispatch of
 * src/configs/sub/SubscriptionParser.cpp:48-67 / 510-559, and useXrayVless (src/configs/common/utils.cpp:50-72).
 *
 * Extension point for the per-type work packages: a new type lives in one file,
 * `io.nekohasekai.sagernet.outbound.types.<ClassName>` with a public no-argument constructor, where ClassName is
 * the entry of [CONVENTION_CLASSES] for its factory string. [newByType] finds it by name, so the factory itself
 * never changes; [register] can override any entry explicitly (an app initialiser may do that to avoid reflection
 * once every type exists). Release builds shrink with R8, so a keep rule for that package is required.
 */
object OutboundFactory {

    /** Const.hpp:70-74 Xray::XrayVlessPreference; the default is SettingsRepo.h:303. */
    enum class XrayVlessPreference { XhttpOnly, XhttpAndReality, AllVLESS }

    @JvmField
    val DEFAULT_XRAY_VLESS_PREFERENCE: XrayVlessPreference = XrayVlessPreference.XhttpAndReality

    /** Every factory string of OutboundFactory.cpp:35-61 (R2 §A). */
    @JvmField
    val ALL_TYPES: List<String> = listOf(
        "socks", "http", "shadowsocks", "chain", "autoselector", "vmess", "trojan", "vless", "xrayvless", "hysteria",
        "tuic", "trusttunnel", "anytls", "mieru", "snell", "shadowtls", "wireguard", "masque", "masque-client",
        "openvpn", "openconnect", "ikev2", "sstp", "tailscale", "ssh", "custom", "extracore", "naive", "direct", "dnstt",
        "masterdns",
    )

    /** The aliases of the Protocols registry (Protocols.cpp): hysteria2, openvpn-client, ikev2-client and sstp-client. */
    private val TYPE_ALIASES = mapOf(
        "hysteria2" to "hysteria", "openvpn-client" to "openvpn", "ikev2-client" to "ikev2", "sstp-client" to "sstp",
    )

    /** The VpnEndpoint flag of the Protocols registry: endpoints with a handshake, pushed routes and tunnel DNS. */
    @JvmField
    val VPN_ENDPOINT_TYPES: Set<String> = setOf("openvpn", "openconnect", "ikev2", "sstp")

    /** Protocols::Is(type, VpnEndpoint). */
    @JvmStatic
    fun isVpnEndpoint(type: String): Boolean = canonicalType(type) in VPN_ENDPOINT_TYPES

    /**
     * Not ported (tailscale), desktop-only (extracore) or retired (tor, psiphon, juicity); always an [InvalidOutbound].
     * The retired ones stay out of [ALL_TYPES] so their stored rows count as unsupported, not malformed.
     */
    @JvmField
    val UNSUPPORTED_TYPES: Set<String> = setOf("tailscale", "extracore", "tor", "psiphon", "juicity")

    /** Factory string to the class expected in io.nekohasekai.sagernet.outbound.types for the types other packages add. */
    @JvmField
    val CONVENTION_CLASSES: Map<String, String> = mapOf(
        "vmess" to "Vmess", "trojan" to "Trojan", "vless" to "Vless", "xrayvless" to "XrayVless",
        "hysteria" to "Hysteria", "tuic" to "Tuic", "trusttunnel" to "TrustTunnel",
        "anytls" to "AnyTls", "mieru" to "Mieru", "snell" to "Snell", "shadowtls" to "ShadowTls",
        "wireguard" to "WireGuard", "masque" to "Masque", "masque-client" to "MasqueClient",
        "openvpn" to "OpenVpn", "openconnect" to "OpenConnect",
        "ikev2" to "Ikev2", "sstp" to "Sstp", "ssh" to "Ssh", "custom" to "Custom", "naive" to "Naive", "direct" to "Direct",
        "chain" to "Chain", "autoselector" to "AutoSelector", "dnstt" to "Dnstt", "masterdns" to "MasterDns",
    )

    private const val TYPES_PACKAGE = "io.nekohasekai.sagernet.outbound.types."

    private val builtin: Map<String, () -> Outbound> = mapOf<String, () -> Outbound>(
        "socks" to { Socks() },
        "http" to { Http() },
        "shadowsocks" to { Shadowsocks() },
    )

    private val registry = ConcurrentHashMap<String, () -> Outbound>()

    @JvmStatic
    fun register(type: String, constructor: () -> Outbound) {
        registry[canonicalType(type)] = constructor
    }

    @JvmStatic
    fun canonicalType(type: String): String = TYPE_ALIASES[type] ?: type

    /** NewOutboundByType: an [InvalidOutbound] (invalid=true) for unknown, unsupported or not yet ported types. */
    @JvmStatic
    fun newByType(type: String): Outbound {
        val canonical = canonicalType(type)
        registry[canonical]?.let { return it() }
        builtin[canonical]?.let { return it() }
        if (canonical !in UNSUPPORTED_TYPES) {
            CONVENTION_CLASSES[canonical]?.let { className -> instantiateByName(className)?.let { return it } }
        }
        return InvalidOutbound(canonical)
    }

    /** RefusedForeignType (OutboundFactory.cpp): the reason for types that must never come from links, subscriptions or shared route profiles. */
    @JvmStatic
    fun refusedForeignType(type: String): String = when (type) {
        "extracore" -> vtr(R.string.validation_refused_extracore)
        "chain" -> vtr(R.string.validation_refused_chain)
        "autoselector" -> vtr(R.string.validation_refused_autoselector)
        else -> ""
    }

    private fun instantiateByName(className: String): Outbound? = try {
        Class.forName(TYPES_PACKAGE + className).getDeclaredConstructor().newInstance() as? Outbound
    } catch (e: Throwable) {
        null
    }

    /** One row of kProtocols (SubscriptionParser.cpp:41-67). */
    class Protocol(
        @JvmField val type: String,
        @JvmField val schemes: List<String>,
        @JvmField val singbox: List<String>,
        @JvmField val clash: List<String>,
    )

    @JvmField
    val PROTOCOLS: List<Protocol> = listOf(
        Protocol("socks", listOf("socks5://", "socks4://", "socks4a://", "socks://"), listOf("socks"), listOf("socks5")),
        Protocol("http", listOf("http://", "https://"), listOf("http"), listOf("http")),
        Protocol("shadowsocks", listOf("ss://"), listOf("shadowsocks"), listOf("ss")),
        Protocol("vmess", listOf("vmess://"), listOf("vmess"), listOf("vmess")),
        Protocol("vless", listOf("vless://"), listOf("vless"), listOf("vless")),
        Protocol("trojan", listOf("trojan://"), listOf("trojan"), listOf("trojan")),
        Protocol("anytls", listOf("anytls://"), listOf("anytls"), listOf("anytls")),
        Protocol("mieru", listOf("mierus://", "mieru://"), listOf("mieru"), listOf("mieru")),
        Protocol("snell", listOf("snell://"), listOf("snell"), listOf("snell")),
        Protocol(
            "hysteria",
            listOf("hysteria://", "hysteria2://", "hy2://", "hysteria2+realm://", "hy2+realm://", "hysteria2+realm+http://", "hy2+realm+http://"),
            listOf("hysteria", "hysteria2"), listOf("hysteria", "hysteria2"),
        ),
        Protocol("tuic", listOf("tuic://"), listOf("tuic"), listOf("tuic")),
        Protocol("trusttunnel", listOf("tt://"), listOf("trusttunnel"), listOf("trusttunnel")),
        Protocol("shadowtls", listOf("shadowtls://"), listOf("shadowtls"), emptyList()),
        Protocol("wireguard", listOf("awg://", "amneziawg://", "wg://", "wireguard://", "warp://"), listOf("wireguard", "awg"), listOf("wireguard")),
        // masque:// links with Basic sign-in go to masque-client, see parseLink.
        Protocol("masque", listOf("masque://"), listOf("masque"), listOf("masque")),
        Protocol("masque-client", emptyList(), listOf("masque-client"), emptyList()),
        Protocol("openvpn", emptyList(), listOf("openvpn-client"), listOf("openvpn")),
        Protocol("openconnect", emptyList(), listOf("openconnect"), emptyList()),
        Protocol("ikev2", emptyList(), listOf("ikev2-client"), emptyList()),
        Protocol("sstp", emptyList(), listOf("sstp-client"), emptyList()),
        Protocol("ssh", listOf("ssh://"), listOf("ssh"), listOf("ssh")),
        Protocol("naive", listOf("naive+https://", "naive+quic://"), listOf("naive"), emptyList()),
        // dnst:// links of the masterdns transport go to masterdns, see parseLink.
        Protocol("dnstt", listOf("dnst://", "slipnet://", "slipnet-enc://", "slipnet-bundle-enc://"), listOf("dnstt"), emptyList()),
        Protocol("masterdns", listOf("masterdns://", "stormdns://"), listOf("masterdns"), emptyList()),
    )

    /** typeForScheme (SubscriptionParser.cpp:69-76): case-sensitive prefix match. */
    @JvmStatic
    fun typeForScheme(link: String): String? {
        for (p in PROTOCOLS) for (scheme in p.schemes) if (link.startsWith(scheme)) return p.type
        return null
    }

    /** typeForSingBox (SubscriptionParser.cpp:78-85): the factory string for a sing-box outbound `type`. */
    @JvmStatic
    fun typeForSingBox(type: String): String? {
        for (p in PROTOCOLS) for (name in p.singbox) if (type == name) return p.type
        return null
    }

    /** typeForClash (SubscriptionParser.cpp:87-94): the factory string for a Clash proxy `type`. */
    @JvmStatic
    fun typeForClash(type: String): String? {
        for (p in PROTOCOLS) for (name in p.clash) if (type == name) return p.type
        return null
    }

    /** linkEnablesTls (utils.cpp): the Tls.parseFromLink rule, a known security value, else an sni/peer unless security is explicitly off. */
    private fun linkEnablesTls(query: LinkQuery): Boolean {
        val security = QtStrings.trimmed(query.valueFully("security")).lowercase()
        if (security == "tls" || security == "true" || security == "1" || security == "reality") return true
        if (security == "none" || security == "false" || security == "0") return false
        // parseFromLink reads sni first and lets peer overwrite it.
        val serverName = QtStrings.trimmed(query.valueFully(if (query.has("peer")) "peer" else "sni"))
        return serverName.isNotEmpty()
    }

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
        val reality = QtStrings.trimmed(query.valueFully("security")).lowercase() == "reality"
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
        val rawHttpOverTls = (transport.isEmpty() || transport == "raw") &&
            query.valueFully("headerType") == "http" &&
            linkEnablesTls(query)
        return useXrayVless(VlessTraits(transport, reality, xrayOnly, rawHttpOverTls), preference)
    }

    /**
     * The type resolution of Parser::jsonLink (SubscriptionParser.cpp:550-559): an object with `protocol` is an
     * Xray outbound ("xray" + protocol), otherwise `type` with the hysteria2 alias. Null for an invalid type. The
     * data is parsed into the result; like the desktop, the parse result itself does not reject the profile.
     */
    @JvmStatic
    fun fromJson(data: JsonObject): Outbound? {
        val outbound = if (data.contains("protocol")) newByType("xray" + data.string("protocol"))
        else newByType(data.string("type"))
        if (outbound.invalid) return null
        outbound.parseFromJson(data)
        return outbound
    }

    /** Parser::jsonLink (SubscriptionParser.cpp:539-560): `throne://add/<base64 of ExportToJson>` or `json://#<base64url>`. */
    @JvmStatic
    fun parseJsonLink(link: String, throneAdd: Boolean): Outbound? {
        val url = LinkParser.parse(link)
        if (!url.isValid) return null
        var dataBytes = if (throneAdd) Base64Strict.decode(url.path.drop(1)) else Base64Strict.decode(url.fragment ?: "", urlSafe = true)
        // ExportJsonLink emits the url-safe alphabet, which the standard decoder rejects whenever '-' or '_' occurs
        if ((dataBytes == null || dataBytes.isEmpty()) && throneAdd) dataBytes = Base64Strict.decode(url.path.drop(1), urlSafe = true)
        if (dataBytes == null || dataBytes.isEmpty()) return null
        val data = JsonInput.parseObject(dataBytes)
        if (data.isEmpty()) return null
        return fromJson(data)
    }

    /**
     * Parser::link (SubscriptionParser.cpp:510-537) for one subscription line: comments and short lines are skipped,
     * json:// and throne://add/ carry JSON, vless:// goes to xrayvless when [useXrayVless] says so, everything else
     * follows the scheme table. `vpn://` (desktop credential links) is not supported. Null when nothing was produced.
     */
    @JvmStatic
    @JvmOverloads
    fun parseLink(line: String, preference: XrayVlessPreference = DEFAULT_XRAY_VLESS_PREFERENCE): Outbound? {
        if (line.startsWith("//") || line.startsWith("#") || line.length < 2) return null
        if (line.startsWith("json://")) return parseJsonLink(line, false)
        if (line.startsWith("throne://add/", ignoreCase = true)) return parseJsonLink(line, true)
        if (line.startsWith("vpn://", ignoreCase = true)) return null
        val profileType = typeForScheme(line) ?: return null
        val outbound = if (line.startsWith("vless://") && useXrayVless(line, preference)) newByType("xrayvless")
        else if (line.startsWith("dnst://") && DnsTunnels.linkTransport(line) == "masterdns") newByType("masterdns")
        else if (profileType == "masque" && MasqueClient.isGenericLink(line)) newByType("masque-client")
        else newByType(profileType)
        // Go splits the user-info at the last '@', LinkParser at the first; the DNS tunnel links are parsed by hand.
        val parseText = if (profileType == "dnstt" || profileType == "masterdns") line else LinkParser.escapeUserInfoAts(line)
        if (!outbound.parseFromLink(parseText)) return null
        return outbound
    }
}
