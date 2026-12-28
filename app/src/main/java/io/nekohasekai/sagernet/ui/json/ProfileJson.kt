package io.nekohasekai.sagernet.ui.json

import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.common.TLS_UNSAFE_FINGERPRINT
import io.nekohasekai.sagernet.outbound.common.foreignTransportKeys
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.ui.json.JsonRelaxations.ExtraKey
import io.nekohasekai.sagernet.ui.json.engine.JsonFormatter
import io.nekohasekai.sagernet.ui.json.engine.SchemaStore

/**
 * "Edit as JSON" of a typed profile: its ExportToJson, Throne's stored form, checked against the sing-box schema with
 * the keys only Throne writes accepted and any other unknown key reported as a warning.
 */
object ProfileJson {

    private val TLS_KEYS = listOf(ExtraKey("/tls", "spoof_enabled"), ExtraKey("/tls/ech", "resolver"))

    /** Root keys of the stored forms (the types' exportToJson) that sing-box does not have or takes in another shape. */
    private val THRONE_KEYS = mapOf(
        "socks" to rootKeys("uot"),
        "vmess" to rootKeys("packet_encoding"),
        "vless" to rootKeys("packet_encoding"),
        "hysteria" to rootKeys("obfs"),
        "wireguard" to rootKeys("worker_count"),
        "dnstt" to rootKeys("resolvers", "resolver_list", "tcp_fallback"),
        "masterdns" to rootKeys("resolver_list"),
        "openconnect" to rootKeys("only_advertised_routes", "otp_profile_id", "server_path", "server_port", "tunnel_dns"),
        "ikev2" to rootKeys("auth", "only_advertised_routes", "tunnel_dns"),
        "sstp" to rootKeys("only_advertised_routes", "tunnel_dns"),
        "openvpn" to rootKeys("only_advertised_routes", "otp_profile_id", "tunnel_dns"),
        "tailscale" to rootKeys("globalDNS"),
        "netbird" to rootKeys("tunnel_dns"),
    )

    private fun rootKeys(vararg keys: String) = keys.map { ExtraKey("", it) }

    fun text(outbound: Outbound): String = text(outbound.exportToJson())

    fun text(json: JsonObject): String {
        if (json.isEmpty()) return ""
        val compact = json.toCompact()
        return JsonFormatter.format(compact) ?: compact
    }

    /** Xray-core profiles have the Xray shape, which the sing-box schema does not describe. */
    fun schemaRoots(outbound: Outbound): List<String> = when {
        outbound.isXray() -> emptyList()
        outbound.isEndpoint() -> listOf(SchemaStore.ENDPOINT)
        else -> listOf(SchemaStore.OUTBOUND)
    }

    fun relaxations(outbound: Outbound) = JsonRelaxations(
        extraKeys = TLS_KEYS + (THRONE_KEYS[outbound.type] ?: emptyList()) +
            foreignTransportKeys(outbound.getTransport().exportToJson()).map { ExtraKey("/transport", it, ifUnknown = true) },
        extraValues = mapOf("/tls/utls/fingerprint" to TLS_UNSAFE_FINGERPRINT),
        typeAliases = mapOf("openvpn" to "openvpn-client", "ikev2" to "ikev2-client", "sstp" to "sstp-client"),
        // Snell 5 runs as 4.
        versionAliases = if (outbound.type == "snell") mapOf(5 to 4) else emptyMap(),
        unknownKeysAsWarnings = true,
    )
}
