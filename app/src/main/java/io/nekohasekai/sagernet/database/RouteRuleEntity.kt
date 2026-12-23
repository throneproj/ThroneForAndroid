package io.nekohasekai.sagernet.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_RECORD
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_SEGMENT
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.route.RuleType

/**
 * The desktop's `route_rules` row (RoutesRepo.cpp:51-94) plus the Android-only `network_type_json`,
 * `network_is_expensive` and `package_name_regex_json`. List members are compact JSON string arrays in the
 * `<member>_json` columns, like the desktop stores them. `tls_fragment` and `tls_record_fragment` are the flags of
 * versions before sing-box 1.15: only read, as older backups fill them, and only while `tls_fragment_method` is empty.
 */
@Entity(
    tableName = RouteRuleEntity.TABLE,
    primaryKeys = ["route_profile_id", "rule_order"],
    foreignKeys = [
        ForeignKey(
            entity = RouteProfileEntity::class,
            parentColumns = ["id"],
            childColumns = ["route_profile_id"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
)
data class RouteRuleEntity(
    @ColumnInfo(name = "route_profile_id") var routeProfileId: Long = 0L,
    @ColumnInfo(name = "rule_order") var ruleOrder: Int = 0,
    @ColumnInfo(name = "name", defaultValue = "") var name: String = "",
    @ColumnInfo(name = "type", defaultValue = "0") var type: Int = 0,
    @ColumnInfo(name = "ip_version", defaultValue = "") var ipVersion: String = "",
    @ColumnInfo(name = "network", defaultValue = "") var network: String = "",
    @ColumnInfo(name = "protocol", defaultValue = "") var protocol: String = "",
    @ColumnInfo(name = "inbound_json", defaultValue = "[]") var inboundJson: String = "[]",
    @ColumnInfo(name = "domain_json", defaultValue = "[]") var domainJson: String = "[]",
    @ColumnInfo(name = "domain_suffix_json", defaultValue = "[]") var domainSuffixJson: String = "[]",
    @ColumnInfo(name = "domain_keyword_json", defaultValue = "[]") var domainKeywordJson: String = "[]",
    @ColumnInfo(name = "domain_regex_json", defaultValue = "[]") var domainRegexJson: String = "[]",
    @ColumnInfo(name = "source_ip_cidr_json", defaultValue = "[]") var sourceIpCidrJson: String = "[]",
    @ColumnInfo(name = "source_ip_is_private", defaultValue = "0") var sourceIpIsPrivate: Boolean = false,
    @ColumnInfo(name = "ip_cidr_json", defaultValue = "[]") var ipCidrJson: String = "[]",
    @ColumnInfo(name = "ip_is_private", defaultValue = "0") var ipIsPrivate: Boolean = false,
    @ColumnInfo(name = "source_port_json", defaultValue = "[]") var sourcePortJson: String = "[]",
    @ColumnInfo(name = "source_port_range_json", defaultValue = "[]") var sourcePortRangeJson: String = "[]",
    @ColumnInfo(name = "port_json", defaultValue = "[]") var portJson: String = "[]",
    @ColumnInfo(name = "port_range_json", defaultValue = "[]") var portRangeJson: String = "[]",
    @ColumnInfo(name = "process_name_json", defaultValue = "[]") var processNameJson: String = "[]",
    @ColumnInfo(name = "process_path_json", defaultValue = "[]") var processPathJson: String = "[]",
    @ColumnInfo(name = "process_path_regex_json", defaultValue = "[]") var processPathRegexJson: String = "[]",
    @ColumnInfo(name = "package_name_json", defaultValue = "[]") var packageNameJson: String = "[]",
    @ColumnInfo(name = "rule_set_json", defaultValue = "[]") var ruleSetJson: String = "[]",
    @ColumnInfo(name = "invert", defaultValue = "0") var invert: Boolean = false,
    @ColumnInfo(name = "outbound_id", defaultValue = "-2") var outboundId: Long = -2L,
    @ColumnInfo(name = "action", defaultValue = "route") var action: String = "route",
    @ColumnInfo(name = "reject_method", defaultValue = "") var rejectMethod: String = "",
    @ColumnInfo(name = "no_drop", defaultValue = "0") var noDrop: Boolean = false,
    @ColumnInfo(name = "override_address", defaultValue = "") var overrideAddress: String = "",
    @ColumnInfo(name = "override_port", defaultValue = "") var overridePort: String = "",
    @ColumnInfo(name = "sniffers_json", defaultValue = "[]") var sniffersJson: String = "[]",
    @ColumnInfo(name = "sniff_override_dest", defaultValue = "0") var sniffOverrideDest: Boolean = false,
    @ColumnInfo(name = "strategy", defaultValue = "") var strategy: String = "",
    @ColumnInfo(name = "wifi_ssid_json", defaultValue = "[]") var wifiSsidJson: String = "[]",
    @ColumnInfo(name = "wifi_bssid_json", defaultValue = "[]") var wifiBssidJson: String = "[]",
    @ColumnInfo(name = "tls_spoof", defaultValue = "") var tlsSpoof: String = "",
    @ColumnInfo(name = "tls_spoof_method", defaultValue = "") var tlsSpoofMethod: String = "",
    @ColumnInfo(name = "network_type_json", defaultValue = "[]") var networkTypeJson: String = "[]",
    @ColumnInfo(name = "network_is_expensive", defaultValue = "0") var networkIsExpensive: Boolean = false,
    @ColumnInfo(name = "package_name_regex_json", defaultValue = "[]") var packageNameRegexJson: String = "[]",
    @ColumnInfo(name = "tls_fragment", defaultValue = "0") var tlsFragment: Boolean = false,
    @ColumnInfo(name = "tls_fragment_fallback_delay", defaultValue = "") var tlsFragmentFallbackDelay: String = "",
    @ColumnInfo(name = "tls_record_fragment", defaultValue = "0") var tlsRecordFragment: Boolean = false,
    @ColumnInfo(name = "disabled", defaultValue = "0") var disabled: Boolean = false,
    @ColumnInfo(name = "resolve_route_only", defaultValue = "0") var resolveRouteOnly: Boolean = false,
    @ColumnInfo(name = "tls_fragment_method", defaultValue = "") var tlsFragmentMethod: String = "",
    @ColumnInfo(name = "gateway_mac_address_json", defaultValue = "[]") var gatewayMacAddressJson: String = "[]",
) {

    fun toModel(): RouteRule = RouteRule().also {
        it.name = name
        it.type = type
        it.ip_version = ipVersion
        it.network = network
        it.protocol = protocol
        it.inbound = listFromJson(inboundJson)
        it.domain = listFromJson(domainJson)
        it.domain_suffix = listFromJson(domainSuffixJson)
        it.domain_keyword = listFromJson(domainKeywordJson)
        it.domain_regex = listFromJson(domainRegexJson)
        it.source_ip_cidr = listFromJson(sourceIpCidrJson)
        it.source_ip_is_private = sourceIpIsPrivate
        it.ip_cidr = listFromJson(ipCidrJson)
        it.ip_is_private = ipIsPrivate
        it.source_port = listFromJson(sourcePortJson)
        it.source_port_range = listFromJson(sourcePortRangeJson)
        it.port = listFromJson(portJson)
        it.port_range = listFromJson(portRangeJson)
        it.process_name = listFromJson(processNameJson)
        it.process_path = listFromJson(processPathJson)
        it.process_path_regex = listFromJson(processPathRegexJson)
        it.package_name = listFromJson(packageNameJson)
        it.rule_set = listFromJson(ruleSetJson)
        it.invert = invert
        it.outbound_id = outboundId
        it.action = action
        it.reject_method = rejectMethod
        it.no_drop = noDrop
        it.override_address = overrideAddress
        it.override_port = overridePort
        it.sniffers = listFromJson(sniffersJson)
        it.sniff_override_dest = sniffOverrideDest
        it.strategy = strategy
        it.resolve_route_only = resolveRouteOnly
        it.wifi_ssid = listFromJson(wifiSsidJson)
        it.wifi_bssid = listFromJson(wifiBssidJson)
        it.tls_spoof = tlsSpoof
        it.tls_spoof_method = tlsSpoofMethod
        it.network_type = listFromJson(networkTypeJson)
        it.network_is_expensive = networkIsExpensive
        it.package_name_regex = listFromJson(packageNameRegexJson)
        it.gateway_mac_address = listFromJson(gatewayMacAddressJson)
        it.tls_fragment = when {
            tlsFragmentMethod.isNotBlank() -> tlsFragmentMethod
            tlsFragment -> TLS_FRAGMENT_SEGMENT
            tlsRecordFragment -> TLS_FRAGMENT_RECORD
            else -> ""
        }
        it.tls_fragment_fallback_delay = tlsFragmentFallbackDelay
        // RoutesRepo::routeRuleFromJson: the editor used to switch endpoint rules off by accident; they cannot be disabled.
        it.disabled = disabled && type != RuleType.ENDPOINT_PREFERRED_BY.id
    }

    companion object {
        const val TABLE = "route_rules"

        fun of(profileId: Long, order: Int, r: RouteRule) = RouteRuleEntity(
            routeProfileId = profileId,
            ruleOrder = order,
            name = r.name,
            type = r.type,
            ipVersion = r.ip_version,
            network = r.network,
            protocol = r.protocol,
            inboundJson = listToJson(r.inbound),
            domainJson = listToJson(r.domain),
            domainSuffixJson = listToJson(r.domain_suffix),
            domainKeywordJson = listToJson(r.domain_keyword),
            domainRegexJson = listToJson(r.domain_regex),
            sourceIpCidrJson = listToJson(r.source_ip_cidr),
            sourceIpIsPrivate = r.source_ip_is_private,
            ipCidrJson = listToJson(r.ip_cidr),
            ipIsPrivate = r.ip_is_private,
            sourcePortJson = listToJson(r.source_port),
            sourcePortRangeJson = listToJson(r.source_port_range),
            portJson = listToJson(r.port),
            portRangeJson = listToJson(r.port_range),
            processNameJson = listToJson(r.process_name),
            processPathJson = listToJson(r.process_path),
            processPathRegexJson = listToJson(r.process_path_regex),
            packageNameJson = listToJson(r.package_name),
            ruleSetJson = listToJson(r.rule_set),
            invert = r.invert,
            outboundId = r.outbound_id,
            action = r.action,
            rejectMethod = r.reject_method,
            noDrop = r.no_drop,
            overrideAddress = r.override_address,
            overridePort = r.override_port,
            sniffersJson = listToJson(r.sniffers),
            sniffOverrideDest = r.sniff_override_dest,
            strategy = r.strategy,
            resolveRouteOnly = r.resolve_route_only,
            wifiSsidJson = listToJson(r.wifi_ssid),
            wifiBssidJson = listToJson(r.wifi_bssid),
            tlsSpoof = r.tls_spoof,
            tlsSpoofMethod = r.tls_spoof_method,
            networkTypeJson = listToJson(r.network_type),
            networkIsExpensive = r.network_is_expensive,
            packageNameRegexJson = listToJson(r.package_name_regex),
            tlsFragmentMethod = r.tls_fragment,
            gatewayMacAddressJson = listToJson(r.gateway_mac_address),
            tlsFragmentFallbackDelay = r.tls_fragment_fallback_delay,
            disabled = r.disabled,
        )

        /** QListStr2QJsonArray (Utils.cpp:110-118) written compact. */
        fun listToJson(list: List<String>): String = JsonValues.stringArray(list).toCompact()

        /** A stored list column; anything that is not a JSON array reads as empty (RoutesRepo.cpp:426-429). */
        fun listFromJson(text: String?): MutableList<String> {
            if (text.isNullOrBlank()) return ArrayList()
            val arr = JsonInput.parseValue(text) as? JsonArray ?: return ArrayList()
            return arr.strings().filterTo(ArrayList()) { it.isNotBlank() }
        }
    }
}
