package io.nekohasekai.sagernet.outbound

import androidx.annotation.StringRes
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.types.*

/** A profile type, one row of the desktop's registry (Protocols.cpp). Ids and aliases are stored: never change them. */
class Protocol(
    @JvmField val id: String,
    /** Null for a type this app does not run: its rows load as an [InvalidOutbound]. */
    @JvmField val create: (() -> Outbound)?,
    @param:StringRes @JvmField val label: Int = 0,
    /** 1-based place in the subscription "Remove types" menu; 0 when not listed. */
    @JvmField val filterRank: Int = 0,
    @JvmField val schemes: List<String> = emptyList(),
    @JvmField val singbox: List<String> = emptyList(),
    @JvmField val clash: List<String> = emptyList(),
    @JvmField val alias: String = "",
    @JvmField val serverless: Boolean = false,
    /** An endpoint with a handshake, pushed routes and tunnel DNS. */
    @JvmField val vpnEndpoint: Boolean = false,
    /** Why the type must never come from a link. */
    @param:StringRes @JvmField val refusal: Int = 0,
    /** Removed by the "Remove types" entry of the row it names. */
    @JvmField val filterAs: String = "",
)

object Protocols {

    /** In the order of the "add profile" menu. */
    @JvmField
    val ALL: List<Protocol> = listOf(
        Protocol("autoselector", ::AutoSelector, R.string.action_auto_selector, serverless = true, refusal = R.string.validation_refused_autoselector),
        Protocol(
            "socks", ::Socks, R.string.action_socks, 10,
            listOf("socks5://", "socks4://", "socks4a://", "socks://"), listOf("socks"), listOf("socks5"),
        ),
        Protocol("http", ::Http, R.string.action_http, 11, listOf("http://", "https://"), listOf("http"), listOf("http")),
        Protocol("shadowsocks", ::Shadowsocks, R.string.action_shadowsocks, 1, listOf("ss://"), listOf("shadowsocks"), listOf("ss")),
        same("vmess", ::Vmess, R.string.action_vmess, 2),
        same("vless", ::Vless, R.string.action_vless, 3),
        Protocol("xrayvless", ::XrayVless, R.string.action_vless_xray, filterAs = "vless"),
        same("trojan", ::Trojan, R.string.action_trojan, 4),
        Protocol("mieru", ::Mieru, R.string.action_mieru, 14, listOf("mierus://", "mieru://"), listOf("mieru"), listOf("mieru")),
        Protocol("naive", ::Naive, R.string.action_naive, 16, listOf("naive+https://", "naive+quic://"), listOf("naive"), listOf("naive")),
        Protocol(
            "hysteria", ::Hysteria, R.string.action_hysteria, 5,
            listOf("hysteria://", "hysteria2://", "hy2://", "hysteria2+realm://", "hy2+realm://", "hysteria2+realm+http://", "hy2+realm+http://"),
            listOf("hysteria", "hysteria2"), listOf("hysteria", "hysteria2"), alias = "hysteria2",
        ),
        same("tuic", ::Tuic, R.string.action_tuic, 6),
        Protocol("shadowtls", ::ShadowTls, R.string.action_shadowtls, 8, listOf("shadowtls://"), listOf("shadowtls")),
        same("anytls", ::AnyTls, R.string.action_anytls, 7),
        Protocol("trusttunnel", ::TrustTunnel, R.string.action_trusttunnel, 17, listOf("tt://"), listOf("trusttunnel"), listOf("trusttunnel")),
        same("snell", ::Snell, R.string.action_snell, 13),
        Protocol("sudoku", ::Sudoku, R.string.action_sudoku, 15, listOf("sudoku://", "tsudoku://"), listOf("sudoku"), listOf("sudoku")),
        same("ssh", ::Ssh, R.string.action_ssh, 12),
        Protocol(
            "wireguard", ::WireGuard, R.string.action_wireguard, 9,
            listOf("awg://", "amneziawg://", "wg://", "wireguard://", "warp://"), listOf("wireguard", "awg"), listOf("wireguard"),
        ),
        // masque:// links with Basic sign-in go to masque-client, see ProfileImport.linkBody.
        same("masque", ::Masque, R.string.action_masque, 18),
        Protocol("masque-client", ::MasqueClient, R.string.action_masque_client, 19, singbox = listOf("masque-client")),
        Protocol(
            "openvpn", ::OpenVpn, R.string.action_openvpn, 22,
            singbox = listOf("openvpn-client"), clash = listOf("openvpn"), alias = "openvpn-client", vpnEndpoint = true,
        ),
        Protocol("openconnect", ::OpenConnect, R.string.action_openconnect, 23, singbox = listOf("openconnect"), vpnEndpoint = true),
        Protocol("ikev2", ::Ikev2, R.string.action_ikev2, 24, singbox = listOf("ikev2-client"), alias = "ikev2-client", vpnEndpoint = true),
        Protocol("sstp", ::Sstp, R.string.action_sstp, 25, singbox = listOf("sstp-client"), alias = "sstp-client", vpnEndpoint = true),
        Protocol(
            "tailscale", ::Tailscale, R.string.action_tailscale, 26,
            listOf("ts://"), listOf("tailscale"), listOf("tailscale"), serverless = true, vpnEndpoint = true,
        ),
        Protocol("netbird", ::NetBird, R.string.action_netbird, 27, singbox = listOf("netbird"), serverless = true, vpnEndpoint = true),
        // dnst:// links of the masterdns transport go to masterdns, see ProfileImport.linkBody.
        Protocol(
            "dnstt", ::Dnstt, R.string.action_dnstt, 20,
            listOf("dnst://", "slipnet://", "slipnet-enc://", "slipnet-bundle-enc://"), listOf("dnstt"), serverless = true,
        ),
        Protocol("masterdns", ::MasterDns, R.string.action_masterdns, 21, listOf("masterdns://", "stormdns://"), listOf("masterdns"), serverless = true),
        Protocol("direct", ::Direct, R.string.action_direct, serverless = true),
        Protocol("custom", ::Custom, R.string.custom_config, 28, serverless = true),
        Protocol("chain", ::Chain, R.string.proxy_chain, serverless = true, refusal = R.string.validation_refused_chain),
        Protocol("extracore", null, serverless = true, refusal = R.string.validation_refused_extracore),
    )

    /** A type whose link scheme, sing-box type and Clash type are all its id. */
    private fun same(id: String, create: () -> Outbound, @StringRes label: Int, filterRank: Int) =
        Protocol(id, create, label, filterRank, listOf("$id://"), listOf(id), listOf(id))

    /** By exact id or alias; null for unknown and retired types. */
    @JvmStatic
    fun find(type: String): Protocol? = ALL.firstOrNull { it.id == type || (it.alias.isNotEmpty() && it.alias == type) }

    @JvmStatic
    fun isVpnEndpoint(type: String): Boolean = find(type)?.vpnEndpoint == true

    @JvmStatic
    fun forLink(link: String): Protocol? = ALL.firstOrNull { protocol -> protocol.schemes.any { link.startsWith(it) } }

    @JvmStatic
    fun forSingBox(type: String): Protocol? = ALL.firstOrNull { type in it.singbox }

    @JvmStatic
    fun forClash(type: String): Protocol? = ALL.firstOrNull { type in it.clash }
}
