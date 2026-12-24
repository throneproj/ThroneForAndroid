package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SpeedTestSettings
import io.nekohasekai.sagernet.database.preference.SettingsStore
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_METHODS
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_RECORD
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_SEGMENT
import io.nekohasekai.sagernet.outbound.common.XRAY_MUX_MAX_COUNT
import io.nekohasekai.sagernet.outbound.common.xrayXudpProxyUDP443Modes
import io.nekohasekai.sagernet.outbound.config.ExitThrough
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.route.RouteDns
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/**
 * Every desktop settings key the app adopts (include/database/SettingsRepo.h, the maps of SettingsRepo.cpp) with its
 * desktop type and the Android default. The log filters are not adopted yet. An entry is the DataStore property
 * delegate of its key (property = lowerCamelCase of the key), gives
 * the preference screens their default through [SettingsStore], and validates restored values ([Setting.decode]):
 * a stored value its entry rejects reads as the default.
 */
object SettingsRegistry {

    sealed class Setting<T>(@JvmField val key: String, @JvmField val default: T) : ReadWriteProperty<Any?, T> {

        /** [value] in the desktop encoding. */
        abstract fun encode(value: T): String

        /** [raw] (desktop encoding) as a value of this key, or null when the key does not accept it. */
        abstract fun decode(raw: String): T?

        fun accepts(raw: String): Boolean = decode(raw) != null

        val encodedDefault: String by lazy { encode(default) }

        fun read(store: SettingsStore): T = store.getRaw(key)?.let(::decode) ?: default

        fun write(store: SettingsStore, value: T) = store.putString(key, encode(value))

        override fun getValue(thisRef: Any?, property: KProperty<*>): T = read(DataStore.configurationStore)

        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) =
            write(DataStore.configurationStore, value)
    }

    class BoolSetting(key: String, default: Boolean) : Setting<Boolean>(key, default) {
        override fun encode(value: Boolean) = SettingsStore.encodeBoolean(value)
        override fun decode(raw: String): Boolean? = when (raw) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }
    }

    class IntSetting(key: String, default: Int, private val valid: (Int) -> Boolean = { true }) :
        Setting<Int>(key, default) {
        override fun encode(value: Int) = value.toString()
        override fun decode(raw: String) = SettingsStore.decodeInt(raw)?.takeIf(valid)
    }

    class LongSetting(key: String, default: Long, private val valid: (Long) -> Boolean = { true }) :
        Setting<Long>(key, default) {
        override fun encode(value: Long) = value.toString()
        override fun decode(raw: String) = SettingsStore.decodeLong(raw)?.takeIf(valid)
    }

    class StringSetting(key: String, default: String, private val valid: (String) -> Boolean = { true }) :
        Setting<String>(key, default) {
        override fun encode(value: String) = value
        override fun decode(raw: String) = raw.takeIf(valid)
    }

    class StringListSetting(
        key: String,
        default: List<String>,
        private val valid: (List<String>) -> Boolean = { true },
    ) : Setting<List<String>>(key, default) {
        override fun encode(value: List<String>) = SettingsStore.encodeList(value)
        override fun decode(raw: String) = SettingsStore.decodeList(raw)?.takeIf(valid)
    }

    private val entries = ArrayList<Setting<*>>()

    private fun <S : Setting<*>> add(setting: S): S = setting.also { entries.add(it) }
    private fun bool(key: String, default: Boolean) = add(BoolSetting(key, default))
    private fun int(key: String, default: Int, valid: (Int) -> Boolean = { true }) = add(IntSetting(key, default, valid))
    private fun long(key: String, default: Long, valid: (Long) -> Boolean = { true }) =
        add(LongSetting(key, default, valid))

    private fun string(key: String, default: String, valid: (String) -> Boolean = { true }) =
        add(StringSetting(key, default, valid))

    private fun oneOf(key: String, default: String, values: List<String>) = string(key, default) { it in values }
    private fun stringList(key: String, default: List<String>, valid: (List<String>) -> Boolean = { true }) =
        add(StringListSetting(key, default, valid))

    // ------------------------------------------------------------------------------------------------ enums

    /** Const.hpp:16-18. */
    @JvmField
    val DOMAIN_STRATEGIES = listOf("", "ipv4_only", "ipv6_only", "prefer_ipv4", "prefer_ipv6")

    /** traffic_graph_seconds: the graph's 1, 2, 5 and 10 minute windows (mainwindow_setup.cpp). */
    @JvmField
    val TRAFFIC_GRAPH_WINDOWS = listOf(60, 120, 300, 600)

    /** Most verbose first (BS.cpp:48). */
    @JvmField
    val LOG_LEVELS = listOf("trace", "debug", "info", "warn", "error", "fatal", "panic")

    @JvmField
    val XRAY_LOG_LEVELS = listOf("debug", "info", "warning", "error", "none")

    @JvmField
    val MUX_PROTOCOLS = listOf("h2mux", "smux", "yamux")

    /** SettingsRepo.h:84-85 mux_mode. */
    @JvmField
    val MUX_MODES = listOf("max_streams", "max_connections")

    @JvmField
    val FRAGMENT_IMPLEMENTATIONS = listOf("built-in", "custom")

    /** The sing-box tls.fragment methods, "" being off. */
    @JvmField
    val FRAGMENT_METHODS = listOf("") + TLS_FRAGMENT_METHODS

    /** TLS.h:9. */
    @JvmField
    val TLS_SPOOF_METHODS = listOf("", "wrong-sequence", "wrong-checksum", "wrong-ack", "wrong-md5", "wrong-timestamp")

    @JvmField
    val DNS_FINAL_OUTS = RouteDns.FINAL_OUTS

    @JvmField
    val NTP_OUTBOUNDS = listOf("direct", "proxy")

    @JvmField
    val WARP_MODES = listOf("wireguard", "masque", "amnezia")

    /** defaultTunPrivateRanges (SettingsRepo.h:18-21). */
    @JvmField
    val DEFAULT_PRIVATE_RANGES = listOf(
        "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "224.0.0.0/4",
        "fc00::/7", "fe80::/10", "ff00::/8",
    )

    const val DEFAULT_TUN_IPV4_CIDR = "172.19.0.1/24"
    const val DEFAULT_TUN_IPV6_CIDR = "fdfe:dcba:9876::1/96"
    const val LOOPBACK_ADDRESS = "127.0.0.1"
    const val LAN_ADDRESS = "::"

    /** Sign-encoded interval minutes below this count as off (GuiUtils.hpp:45-59). */
    const val MIN_AUTO_UPDATE_MINUTES = 30

    // ------------------------------------------------------------------------------------------------ general

    /** Android "Auto connect" (decision D6). */
    @JvmField val REMEMBER_ENABLE = bool("remember_enable", false)
    @JvmField val SKIP_DELETE_CONFIRMATION = bool("skip_delete_confirmation", false)
    /** The selected group tab; resolved through GroupRepo (0 or a missing group = the first group). */
    @JvmField val CURRENT_GROUP = long("current_group", 0L) { it >= 0 }
    @JvmField val SHOW_CONFIG_SECURITY = bool("show_config_security", false)
    @JvmField val ALLOW_BETA_UPDATE = bool("allow_beta_update", false)
    /** BackupArchive::PartNames of the parts ticked for the last backup made; empty means all (a [RESTORE_KEPT_KEYS] key). */
    @JvmField val BACKUP_PARTS = stringList("backup_parts", emptyList())

    // ------------------------------------------------------------------------------------------------ inbound

    /** Android adds the per-user offset while unset (DataStore.userPortDefault), as for the dns-in and API ports. */
    @JvmField val INBOUND_SOCKS_PORT = int("inbound_socks_port", 2080, SettingValidators::isPort)
    @JvmField val INBOUND_ADDRESS = string("inbound_address", LOOPBACK_ADDRESS) { it.isNotBlank() }
    @JvmField val DISABLE_MIXED_INBOUND = bool("disable_mixed_inbound", false)
    @JvmField val RANDOM_INBOUND_PORT = bool("random_inbound_port", false)
    @JvmField val INBOUND_AUTH = bool("inbound_auth", false)
    @JvmField val INBOUND_USER = string("inbound_user", "")
    @JvmField val INBOUND_PASS = string("inbound_pass", "")
    @JvmField val CUSTOM_INBOUND = string("custom_inbound", "{\"inbounds\": []}")

    // ------------------------------------------------------------------------------------------------ tun

    /** Android 9000 (decision D2; desktop 1500). */
    @JvmField val VPN_MTU = int("vpn_mtu", 9000) { it in 1000..10000 }
    @JvmField val VPN_IPV6 = bool("vpn_ipv6", false)
    @JvmField val VPN_TUN_IPV4_CIDR = string("vpn_tun_ipv4_cidr", DEFAULT_TUN_IPV4_CIDR) {
        SettingValidators.isCidr(it, ipv6 = false)
    }
    @JvmField val VPN_TUN_IPV6_CIDR = string("vpn_tun_ipv6_cidr", DEFAULT_TUN_IPV6_CIDR) {
        SettingValidators.isCidr(it, ipv6 = true)
    }
    @JvmField val DISABLE_PRIVATE_RANGE_BYPASS = bool("disable_private_range_bypass", false)
    @JvmField val VPN_PRIVATE_RANGES = stringList("vpn_private_ranges", DEFAULT_PRIVATE_RANGES) { ranges ->
        ranges.all { SettingValidators.isPrivateRange(it) }
    }
    @JvmField val ENABLE_TUN_ROUTING = bool("enable_tun_routing", false)
    /** Android: a blocking VPN in the gaps of VPN mode (bg/KillSwitch), not the desktop's firewall guard. */
    @JvmField val KILL_SWITCH = bool("kill_switch", false)

    // ------------------------------------------------------------------------------------------------ routing

    @JvmField val CURRENT_ROUTE_ID = long("current_route_id", 1L) { it > 0 }
    @JvmField val OUTBOUND_DOMAIN_STRATEGY = oneOf("outbound_domain_strategy", "", DOMAIN_STRATEGIES)
    @JvmField val DOMAIN_STRATEGY = oneOf("domain_strategy", "", DOMAIN_STRATEGIES)
    /** 0 GitHub, 1 jsDelivr (Cloudflare), 2 Gcore, 3 Quantil, 4 Fastly, 5 CDN (Const.hpp:51-62). */
    @JvmField val RULESET_MIRROR = int("ruleset_mirror", 1) { it in 0..5 }
    @JvmField val ADBLOCK_ENABLE = bool("adblock_enable", false)
    /** Sign-encoded minutes: negative is off, effective only from [MIN_AUTO_UPDATE_MINUTES]. */
    @JvmField val ROUTE_AUTO_UPDATE = int("route_auto_update", -1440)
    /** Epoch seconds. */
    @JvmField val ROUTE_AUTO_UPDATE_LAST = long("route_auto_update_last", 0L) { it >= 0 }

    // ------------------------------------------------------------------------------------------------ dns

    @JvmField val REMOTE_DNS = string("remote_dns", "https://8.8.8.8/dns-query")
    @JvmField val REMOTE_DNS_DISABLE_IPV6 = bool("remote_dns_disable_ipv6", false)
    @JvmField val DIRECT_DNS = string("direct_dns", "localhost")
    @JvmField val DIRECT_DNS_DISABLE_IPV6 = bool("direct_dns_disable_ipv6", false)
    /** Servers typed into the remote / direct DNS fields, newest first (DnsServerHistory). */
    @JvmField val REMOTE_DNS_HISTORY = stringList("remote_dns_history", emptyList())
    @JvmField val DIRECT_DNS_HISTORY = stringList("direct_dns_history", emptyList())
    @JvmField val CORE_BOX_UNDERLYING_DNS = string("core_box_underlying_dns", "")
    @JvmField val DNS_FINAL_OUT = oneOf("dns_final_out", RouteDns.FINAL_AUTO, DNS_FINAL_OUTS)
    /** Its row marks a "remote" as chosen, not left over from when that was the default ([DataStore.migrateSettings]). */
    @JvmField val DNS_FINAL_OUT_AUTO_KNOWN = bool("dns_final_out_auto_known", true)
    @JvmField val ENABLE_DNS_ROUTING = bool("enable_dns_routing", true)
    /** Decision D4. */
    @JvmField val FAKEDNS = bool("fakedns", false)
    @JvmField val FAKEIP_DISABLE_IPV6 = bool("fakeip_disable_ipv6", false)
    @JvmField val DNS_USE_HOSTS = bool("dns_use_hosts", false)
    @JvmField val DNS_PREDEFINED_ENABLE = bool("dns_predefined_enable", true)
    @JvmField val DNS_PREDEFINED_RULES = stringList("dns_predefined_rules", listOf("127.0.0.1 localhost")) {
        SettingValidators.isPredefinedDns(it)
    }
    @JvmField val DNS_CACHE_CAPACITY = int("dns_cache_capacity", 65536) { it >= 0 }
    @JvmField val DNS_QUERY_TIMEOUT = string("dns_query_timeout", "", SettingValidators::isDurationOrEmpty)
    @JvmField val DNS_OPTIMISTIC = bool("dns_optimistic", false)
    @JvmField val DNS_OPTIMISTIC_TIMEOUT = string("dns_optimistic_timeout", "", SettingValidators::isDurationOrEmpty)
    @JvmField val DNS_DISABLE_CACHE = bool("dns_disable_cache", false)
    @JvmField val DNS_DISABLE_EXPIRE = bool("dns_disable_expire", false)
    @JvmField val DNS_PERSIST_CACHE = bool("dns_persist_cache", false)
    @JvmField val DNS_REVERSE_MAPPING = bool("dns_reverse_mapping", false)
    @JvmField val USE_DNS_OBJECT = bool("use_dns_object", false)
    @JvmField val DNS_OBJECT = string("dns_object", "")

    // ------------------------------------------------------------------------------------------------ presets

    @JvmField val MUX_PROTOCOL = oneOf("mux_protocol", "smux", MUX_PROTOCOLS)
    @JvmField val MUX_MODE = oneOf("mux_mode", "max_streams", MUX_MODES)
    @JvmField val MUX_CONCURRENCY = int("mux_concurrency", 8) { it >= 0 }
    @JvmField val MUX_MAX_CONNECTIONS = int("mux_max_connections", 4) { it >= 0 }
    @JvmField val MUX_MIN_STREAMS = int("mux_min_streams", 4) { it >= 0 }
    @JvmField val MUX_PADDING = bool("mux_padding", false)
    @JvmField val MUX_BRUTAL = bool("mux_brutal", false)
    @JvmField val MUX_BRUTAL_UP_MBPS = int("mux_brutal_up_mbps", 0) { it >= 0 }
    @JvmField val MUX_BRUTAL_DOWN_MBPS = int("mux_brutal_down_mbps", 0) { it >= 0 }
    @JvmField val MUX_DEFAULT_ON = bool("mux_default_on", false)
    @JvmField val XRAY_MUX_CONCURRENCY = int("xray_mux_concurrency", 8) { it in -1..XRAY_MUX_MAX_COUNT }
    /** 0 = no limit. */
    @JvmField val XRAY_MUX_MAX_CONNECTIONS = int("xray_mux_max_connections", 0) { it in 0..XRAY_MUX_MAX_COUNT }
    @JvmField val XRAY_MUX_XUDP_CONCURRENCY = int("xray_mux_xudp_concurrency", 16) { it in -1..XRAY_MUX_MAX_COUNT }
    @JvmField val XRAY_MUX_XUDP_PROXY_UDP443 = oneOf("xray_mux_xudp_proxy_udp443", "reject", xrayXudpProxyUDP443Modes)
    @JvmField val XRAY_MUX_DEFAULT_ON = bool("xray_mux_default_on", false)
    /** What a profile's Keep default resolves to. */
    @JvmField val FRAGMENT_DEFAULT_METHOD = oneOf("fragment_default_method", "", FRAGMENT_METHODS)
    @JvmField val FRAGMENT_IMPLEMENTATION = oneOf("fragment_implementation", "built-in", FRAGMENT_IMPLEMENTATIONS)
    @JvmField val FRAGMENT_SIZE = string("fragment_size", "10-100", SettingValidators::isRangeOrEmpty)
    @JvmField val FRAGMENT_SLEEP = string("fragment_sleep", "2-5", SettingValidators::isRangeOrEmpty)
    @JvmField val TLS_TRICKS_DEFAULT_ON = bool("tls_tricks_default_on", false)
    @JvmField val UTLS_FINGERPRINT = string("utlsFingerprint", "")
    /** The spoof keys only travel through restores: the Android generator never emits `spoof` (decision D8). */
    @JvmField val TLS_SPOOF = string("tls_spoof", "")
    @JvmField val TLS_SPOOF_METHOD = oneOf("tls_spoof_method", "", TLS_SPOOF_METHODS)
    @JvmField val TLS_SPOOF_DEFAULT_ON = bool("tls_spoof_default_on", false)
    @JvmField val H2_IDLE_TIMEOUT = string("h2_idle_timeout", "", SettingValidators::isDurationOrEmpty)
    @JvmField val H2_KEEP_ALIVE_PERIOD = string("h2_keep_alive_period", "", SettingValidators::isDurationOrEmpty)
    @JvmField val H2_STREAM_RECEIVE_WINDOW = string("h2_stream_receive_window", "")
    @JvmField val H2_CONNECTION_RECEIVE_WINDOW = string("h2_connection_receive_window", "")
    @JvmField val H2_MAX_CONCURRENT_STREAMS = int("h2_max_concurrent_streams", 0) { it >= 0 }
    @JvmField val QUIC_INITIAL_PACKET_SIZE = int("quic_initial_packet_size", 0) { it >= 0 }
    @JvmField val QUIC_DISABLE_PATH_MTU_DISCOVERY = bool("quic_disable_path_mtu_discovery", false)

    // ------------------------------------------------------------------------------------------------ testing

    @JvmField val TEST_URL = string("test_url", "http://cp.cloudflare.com/") { it.isNotBlank() }
    @JvmField val URL_TEST_TIMEOUT_MS = int("url_test_timeout_ms", 5000) { it > 0 }
    @JvmField val URL_TEST_CHECK_STALL = bool("url_test_check_stall", true)
    @JvmField val TEST_CONCURRENT = int("test_concurrent", 10) { it > 0 }
    @JvmField val DIRECT_TEST_URL = string("direct_test_url", "")
    /** The Service Check ids turned off (SettingsValues.h service_check_disabled); ids no definitions list are kept. */
    @JvmField val SERVICE_CHECK_DISABLED = stringList("service_check_disabled", emptyList())
    /** The exit country of the running connection (widget/ExitIp.kt); off never asks a lookup service on its own. */
    @JvmField val EXIT_COUNTRY_LOOKUP = bool("exit_country_lookup", true)
    /** "auto" or one service id of ExitIp; an id this build does not know (a newer desktop's) runs as "auto". */
    @JvmField val EXIT_LOOKUP_PROVIDER = string("exit_lookup_provider", "auto")
    /** 0 download + upload, 1 download, 2 upload, 3 simple download; the removed 4 (country) reads as 0. */
    @JvmField val SPEED_TEST_MODE = int("speed_test_mode", 0) { it in 0..3 }
    @JvmField val SPEED_TEST_TIMEOUT_MS = int("speed_test_timeout_ms", 5000) { it > 0 }
    @JvmField val SIMPLE_DL_URL = string("simple_dl_url", "http://cachefly.cachefly.net/5mb.test") {
        SpeedTestSettings.isValidHttpUrl(it)
    }
    /** The compound test's steps as last started (dialog_compound_test.cpp). */
    @JvmField val COMPOUND_TEST_URL = bool("compound_test_url", true)
    @JvmField val COMPOUND_TEST_REMOVE_UNAVAILABLE = bool("compound_test_remove_unavailable", false)
    @JvmField val COMPOUND_TEST_SERVICES = bool("compound_test_services", false)
    @JvmField val COMPOUND_TEST_SPEED = bool("compound_test_speed", true)
    /** The Service Check ids a profile must reach to pass the compound test's service step. */
    @JvmField val COMPOUND_TEST_SERVICE_IDS = stringList("compound_test_service_ids", emptyList())

    /** simple_dl_url's former default, which [DataStore.migrateSettings] moves to the current one once. */
    const val OLD_SIMPLE_DL_URL = "http://cachefly.cachefly.net/1mb.test"

    // ------------------------------------------------------------------------------------------------ subscriptions

    /** Empty means the app's own user agent. */
    @JvmField val USER_AGENT2 = string("user_agent2", "")
    @JvmField val NET_USE_PROXY = bool("net_use_proxy", false)
    @JvmField val NET_INSECURE = bool("net_insecure", false)
    /** Sign-encoded minutes like [ROUTE_AUTO_UPDATE]. */
    @JvmField val SUB_AUTO_UPDATE = int("sub_auto_update", -30)
    /** Epoch seconds. */
    @JvmField val SUB_AUTO_UPDATE_LAST = long("sub_auto_update_last", 0L) { it >= 0 }
    @JvmField val SUB_CLEAR = bool("sub_clear", false)
    @JvmField val SUB_SHOW_CHANGE_POPUP = bool("sub_show_change_popup", true)
    @JvmField val SUB_SEND_HWID = bool("sub_send_hwid", false)
    /** `key=value` pairs separated by commas. */
    @JvmField val SUB_CUSTOM_HWID_PARAMS = string("sub_custom_hwid_params", "")
    @JvmField val ALLOW_STOPPING_ACTIVE_PROFILE = bool("allow_stopping_active_profile", false)
    /** [SubTlsVersion] / [SubHttpVersion] values (SettingsRepo.h sub_tls_version, sub_http_version). */
    @JvmField val SUB_TLS_VERSION = int("sub_tls_version", 0) { it in 0..2 }
    @JvmField val SUB_HTTP_VERSION = int("sub_http_version", 0) { it in 0..1 }
    /** Follow a server's profile-update-interval instead of sub_auto_update's minutes. */
    @JvmField val SUB_RESPECT_SERVER_INTERVAL = bool("sub_respect_server_interval", false)

    // ------------------------------------------------------------------------------------------------ exit

    /** ExitThrough (ExitThrough.h): "server" or "warp"; [migratedExitThrough] rewrites any other value to "server". */
    @JvmField val EXIT_THROUGH = string("exit_through", ExitThrough.SERVER.value)

    /** The WARP switch exit_through replaced. */
    private const val LEGACY_ENABLE_WARP = "enable_warp"

    /**
     * Deleted on load and on restore so they never go back out: the switches exit_through replaced, and the options of
     * the retired Tor and Psiphon exits.
     */
    @JvmField
    val RETIRED_EXIT_KEYS = listOf("enable_tor", LEGACY_ENABLE_WARP, "tor_exit_country", "psiphon_egress_region")

    /**
     * SettingsRepo::load: what exit_through is rewritten to, given the rows in [read] (a key's stored text), or null
     * when it stays. Without exit_through, a legacy enable_warp makes it "warp"; an exit this version lacks (the
     * retired "tor" and "psiphon") becomes "server". A legacy enable_tor no longer selects anything.
     */
    @JvmStatic
    fun migratedExitThrough(read: (String) -> String?): String? {
        val stored = read(EXIT_THROUGH.key) ?: return ExitThrough.WARP.value.takeIf {
            read(LEGACY_ENABLE_WARP)?.let { SettingsStore.decodeBoolean(it) } == true
        }
        return ExitThrough.of(stored).value.takeIf { it != stored }
    }

    // ------------------------------------------------------------------------------------------------ warp

    @JvmField val WARP_MODE = oneOf("warp_mode", "wireguard", WARP_MODES)
    @JvmField val WARP_EP = string("warp_ep", "")
    @JvmField val WARP_PRIVATE_KEY = string("warp_private_key", "")
    @JvmField val WARP_PUBLIC_KEY = string("warp_public_key", "")
    @JvmField val WARP_IFC_ADDRS = stringList("warp_ifc_addrs", emptyList())
    @JvmField val WARP_RESERVED = stringList("warp_reserved", emptyList())
    /** AmneziaWG I1-I5 of warp_mode "amnezia", generated with the identity so config builds need no core call. */
    @JvmField val WARP_AMNEZIA_PACKETS = stringList("warp_amnezia_packets", emptyList())
    @JvmField val WARP_TOS_ACCEPTED = bool("warp_tos_accepted", false)
    @JvmField val WARP_MASQUE_EP = string("warp_masque_ep", "")
    @JvmField val WARP_MASQUE_PRIVATE_KEY = string("warp_masque_private_key", "")
    @JvmField val WARP_MASQUE_PEER_PUBLIC_KEY = string("warp_masque_peer_public_key", "")
    @JvmField val WARP_MASQUE_IFC_ADDRS = stringList("warp_masque_ifc_addrs", emptyList())
    @JvmField val WARP_MASQUE_SNI = string("warp_masque_sni", "consumer-masque.cloudflareclient.com")
    /** 0 HTTP/3 with fallback, 1 HTTP/3 only, 2 HTTP/2 (SettingsRepo.h:266). */
    @JvmField val WARP_MASQUE_HTTP_MODE = int("warp_masque_http_mode", 0) { it in 0..2 }
    /** Registration API hosts tried in order; empty = api.cloudflareclient.com. */
    @JvmField val WARP_API_HOSTS = stringList("warp_api_hosts", emptyList())
    /** Registration ClientHello shaping; the core skips it when registration goes through the mixed inbound. */
    @JvmField val WARP_API_TLS_FRAGMENT_METHOD = oneOf("warp_api_tls_fragment_method", "", FRAGMENT_METHODS)
    /** Segment only; empty = 500ms. */
    @JvmField val WARP_API_TLS_FRAGMENT_FALLBACK_DELAY =
        string("warp_api_tls_fragment_fallback_delay", "", SettingValidators::isDurationOrEmpty)
    /** Find WARP endpoint: the node filter's text, e.g. "!DME" (NodeFilter.parse). */
    @JvmField val WARP_FINDER_NODE_FILTER = string("warp_finder_node_filter", "")

    // ------------------------------------------------------------------------------------------------ core

    /** Android "warn" (decision D9; desktop "info"). */
    @JvmField val LOG_LEVEL = oneOf("log_level", "warn", LOG_LEVELS)
    @JvmField val XRAY_LOG_LEVEL = oneOf("xray_log_level", "warning", XRAY_LOG_LEVELS)
    @JvmField val ENABLE_STATS = bool("enable_stats", true)
    /**
     * The live traffic graph (SettingsRepo.h traffic_graph_*): hidden line keys ("proxy", "direct", the desktop's
     * "route:<id>" and "aux:<id>"), hidden directions (bit 0 download, bit 1 upload), the window in seconds.
     */
    @JvmField val TRAFFIC_GRAPH_HIDDEN = stringList("traffic_graph_hidden", emptyList())
    @JvmField val TRAFFIC_GRAPH_HIDDEN_DIRS = int("traffic_graph_hidden_dirs", 0) { it in 0..3 }
    @JvmField val TRAFFIC_GRAPH_SECONDS = int("traffic_graph_seconds", 120) { it in TRAFFIC_GRAPH_WINDOWS }
    @JvmField val TRAFFIC_GRAPH_SMOOTH = bool("traffic_graph_smooth", true)

    /** The window index traffic_graph_seconds replaced (0..3 of [TRAFFIC_GRAPH_WINDOWS]); converted once, then deleted. */
    const val LEGACY_TRAFFIC_GRAPH_RANGE = "traffic_graph_range"

    /** The switches the fragment methods replaced; converted once ([migratedFragmentMethods]), then deleted. */
    private const val LEGACY_FRAGMENT_DEFAULT_ON = "fragment_default_on"
    private const val LEGACY_WARP_API_TLS_FRAGMENT = "warp_api_tls_fragment"
    private const val LEGACY_WARP_API_TLS_RECORD_FRAGMENT = "warp_api_tls_record_fragment"

    /**
     * SettingsRepo::load: the fragment methods to store, given the rows in [read] (a key's stored text), where only the
     * old switches are stored; the core refuses segment and record together, so segment wins.
     */
    @JvmStatic
    fun migratedFragmentMethods(read: (String) -> String?): Map<Setting<String>, String> {
        fun on(key: String): Boolean = read(key)?.let { SettingsStore.decodeBoolean(it) } == true
        val methods = LinkedHashMap<Setting<String>, String>()
        if (read(FRAGMENT_DEFAULT_METHOD.key) == null && on(LEGACY_FRAGMENT_DEFAULT_ON)) {
            methods[FRAGMENT_DEFAULT_METHOD] = TLS_FRAGMENT_SEGMENT
        }
        if (read(WARP_API_TLS_FRAGMENT_METHOD.key) == null) {
            if (on(LEGACY_WARP_API_TLS_FRAGMENT)) methods[WARP_API_TLS_FRAGMENT_METHOD] = TLS_FRAGMENT_SEGMENT
            else if (on(LEGACY_WARP_API_TLS_RECORD_FRAGMENT)) methods[WARP_API_TLS_FRAGMENT_METHOD] = TLS_FRAGMENT_RECORD
        }
        return methods
    }

    /** Deleted on load and on restore (SettingsRepo::load): settings this version no longer has. */
    @JvmField
    val RETIRED_KEYS = listOf(
        "disable_traffic_stats", "traffic_graph_markers", LEGACY_TRAFFIC_GRAPH_RANGE, LEGACY_FRAGMENT_DEFAULT_ON,
        LEGACY_WARP_API_TLS_FRAGMENT, LEGACY_WARP_API_TLS_RECORD_FRAGMENT,
    )
    /** Sign-encoded port: at most 0 is off. */
    @JvmField val CORE_BOX_CLASH_API = int("core_box_clash_api", -9090) { it in -65535..65535 }
    @JvmField val CORE_BOX_CLASH_LISTEN_ADDR = string("core_box_clash_listen_addr", LOOPBACK_ADDRESS) { it.isNotBlank() }
    @JvmField val CORE_BOX_CLASH_API_SECRET = string("core_box_clash_api_secret", "")
    /**
     * The sing-box API / dashboard port, sign-encoded like core_box_clash_api (at most 0 is off). Android serves the
     * dashboard by default, where it stands in for the desktop's stats panels (desktop -9091), with the per-user
     * offset while unset (DataStore.userPortDefault).
     */
    @JvmField val CORE_BOX_API_PORT = int("core_box_api_port", 9091) { it in -65535..65535 }
    /** Generated on first use when empty (SettingsRepo.cpp:15-19). */
    @JvmField val CORE_BOX_API_SECRET = string("core_box_api_secret", "")
    /** Android adds the per-user offset while unset (DataStore.userPortDefault). */
    @JvmField val CORE_DNS_IN_PORT = int("core_dns_in_port", 5533, SettingValidators::isPort)
    /** 0 XHTTP only, 1 XHTTP and Reality, 2 all VLESS (Const.hpp:70-75). */
    @JvmField val XRAY_VLESS_PREFERENCE = int("xray_vless_preference", 1) { it in 0..2 }
    /** Where geoip.dat / geosite.dat come from when an Xray config needs them (SettingsRepo.h:305-307). */
    @JvmField val XRAY_GEOIP_URL = string("xray_geoip_url", "https://github.com/Loyalsoldier/v2ray-rules-dat/raw/release/geoip.dat")
    @JvmField val XRAY_GEOSITE_URL = string("xray_geosite_url", "https://github.com/Loyalsoldier/v2ray-rules-dat/raw/release/geosite.dat")
    @JvmField val SKIP_CERT = bool("skip_cert", false)
    @JvmField val USE_MOZILLA_CERTS = bool("use_mozilla_certs", false)
    /** Xray otherwise trusts only its built-in root certificates (SettingsRepo.h). */
    @JvmField val XRAY_USE_SYSTEM_CA = bool("xray_use_system_ca", false)
    @JvmField val ENABLE_NTP = bool("enable_ntp", false)
    @JvmField val NTP_SERVER_ADDRESS = string("ntp_server_address", "")
    @JvmField val NTP_SERVER_PORT = int("ntp_server_port", 0) { it in 0..65535 }
    @JvmField val NTP_INTERVAL = string("ntp_interval", "", SettingValidators::isDurationOrEmpty)
    @JvmField val NTP_OUTBOUND = oneOf("ntp_outbound", "direct", NTP_OUTBOUNDS)

    /** The Android-only keys of the same table (camelCase, never read by the desktop). */
    @JvmField
    val ANDROID_KEYS: Set<String> = setOf(
        Key.SERVICE_MODE, Key.PROXY_APPS, Key.BYPASS_MODE, Key.INDIVIDUAL, Key.BLOCK_EXCLUDED_APPS,
        Key.APPEND_HTTP_PROXY, Key.HTTP_PROXY_BYPASS,
        Key.METERED_NETWORK, Key.ALLOW_BYPASS, Key.WAKE_RESET_CONNECTIONS, Key.NETWORK_CHANGE_RESET_CONNECTIONS,
        Key.NETWORK_ACTIONS, Key.NETWORK_ACTIONS_OWN, Key.NETWORK_ACTIONS_SEEN, Key.NETWORK_ACTIONS_HOLD,
        Key.SHOW_DIRECT_SPEED, Key.SHOW_GROUP_IN_NOTIFICATION, Key.NOTIFICATION_ACTIONS,
        Key.USE_SYSTEM_THEME, Key.APP_THEME, Key.NIGHT_THEME, Key.AMOLED_THEME, Key.APP_LANGUAGE,
        Key.ALWAYS_SHOW_ADDRESS, Key.GROUP_LAYOUT_MODE, Key.COMPACT_PROFILE_ROWS, Key.COMPACT_GROUP_CARDS,
        Key.HIDE_FROM_RECENT_APPS, Key.LOG_BUF_SIZE, Key.LOG_FONT_SIZE, Key.APP_TLS_VERSION,
        Key.WEBDAV_SERVER, Key.WEBDAV_USERNAME, Key.WEBDAV_PASSWORD, Key.WEBDAV_PATH, Key.DEVICE_ID, Key.DEVICE_NAME,
        Key.PROFILE_CURRENT, Key.RUNNING_PROFILES, Key.RUNNING_ROUTE, Key.PROFILE_ID, Key.PREVIEW_HINT_DISMISSED_VERSION,
        Key.UPDATE_CHECK_AUTO, Key.UPDATE_SKIPPED_VERSION_CODE, Key.RESUME_AFTER_UPDATE, Key.BATTERY_PROMPT_SHOWN,
        Key.LOG_EXPORT_REDACT, Key.HWID_FALLBACK, Key.WIFI_PERMISSION_ASKED, Key.SERVICE_ERROR,
        Key.SERVICE_ERROR_DNS, Key.SERVICE_ERROR_GEO, Key.SERVICE_ERROR_RULE_SETS, Key.START_WITHOUT_RULE_SETS,
        Key.ROOT_HIDE_INTERFACE, Key.ROOT_INTERFACE_NAME, Key.ROOT_PORT_LOCK, Key.ROOT_DNS_ALL_APPS, Key.ROOT_OTHER_USERS,
        Key.ROOT_TETHER, Key.ROOT_HOTSPOT_ONLY, Key.ROOT_VPN_REDIRECT, Key.ROOT_TPROXY, Key.ROOT_HIDE_VPN_SERVICE,
    )

    /**
     * Keys a backup never exports and a restore never overwrites (R10 §8.3). core_box_api_port is one: the desktop
     * keeps it off by default and Android on, so neither side's backup should flip the other's dashboard.
     */
    @JvmField
    val DEVICE_LOCAL_KEYS: Set<String> = setOf(
        Key.WEBDAV_SERVER, Key.WEBDAV_USERNAME, Key.WEBDAV_PASSWORD, Key.WEBDAV_PATH, Key.DEVICE_ID, Key.DEVICE_NAME,
        Key.BATTERY_PROMPT_SHOWN, Key.HWID_FALLBACK, Key.RESUME_AFTER_UPDATE, Key.UPDATE_SKIPPED_VERSION_CODE,
        Key.WIFI_PERMISSION_ASKED, Key.SERVICE_ERROR, Key.SERVICE_ERROR_DNS, Key.SERVICE_ERROR_GEO,
        Key.SERVICE_ERROR_RULE_SETS, Key.START_WITHOUT_RULE_SETS, Key.RUNNING_PROFILES, Key.RUNNING_ROUTE,
        Key.NETWORK_ACTIONS_OWN, Key.NETWORK_ACTIONS_SEEN, Key.NETWORK_ACTIONS_HOLD,
        CORE_BOX_API_PORT.key,
    )

    /** A backup carries these, but every restore keeps this device's value. */
    @JvmField
    val RESTORE_KEPT_KEYS: Set<String> = setOf(BACKUP_PARTS.key)

    /**
     * The desktop's Host scope (SettingsSchema.cpp) among the keys Android holds; core_box_api_port is in
     * [DEVICE_LOCAL_KEYS]. A desktop backup's values never replace this phone's, as the desktop's API restore keeps the
     * host's against another machine's archive; an Android backup restores them, as the desktop window does its own.
     */
    @JvmField
    val HOST_KEYS: Set<String> = setOf(
        LOG_LEVEL.key, XRAY_LOG_LEVEL.key, REMEMBER_ENABLE.key,
        DISABLE_MIXED_INBOUND.key, INBOUND_ADDRESS.key, INBOUND_SOCKS_PORT.key, RANDOM_INBOUND_PORT.key,
        CUSTOM_INBOUND.key, INBOUND_AUTH.key, INBOUND_USER.key, INBOUND_PASS.key,
        ENABLE_TUN_ROUTING.key, VPN_MTU.key, DISABLE_PRIVATE_RANGE_BYPASS.key, VPN_PRIVATE_RANGES.key, VPN_IPV6.key,
        VPN_TUN_IPV4_CIDR.key, VPN_TUN_IPV6_CIDR.key, KILL_SWITCH.key,
        ENABLE_NTP.key, NTP_SERVER_ADDRESS.key, NTP_SERVER_PORT.key, NTP_INTERVAL.key, NTP_OUTBOUND.key,
        CORE_BOX_CLASH_API.key, CORE_BOX_CLASH_LISTEN_ADDR.key, CORE_BOX_CLASH_API_SECRET.key, CORE_BOX_API_SECRET.key,
        CORE_BOX_UNDERLYING_DNS.key, CORE_DNS_IN_PORT.key,
    )

    // ------------------------------------------------------------------------------------------------ listeners

    /** The local listeners whose ports must all differ (SettingsRegistry.cpp portConflict); Android has no Throne API. */
    enum class Listener(val key: String) {
        MIXED("inbound_socks_port"),
        DNS_IN("core_dns_in_port"),
        CLASH_API("core_box_clash_api"),
        BOX_API("core_box_api_port"),
    }

    /** [listener] would listen on [port], which [holder] uses; [reenabled] when it comes back on at the port it kept. */
    class PortConflict(val listener: Listener, val holder: Listener, val port: Int, val reenabled: Boolean)

    /** The port [listener] listens on with the settings [read] gives (a key's stored text), null while it is off. */
    @JvmStatic
    fun listenerPort(listener: Listener, read: (String) -> String? = DataStore.configurationStore::getRaw): Int? {
        fun <T> value(setting: Setting<T>): T = read(setting.key)?.let(setting::decode) ?: setting.default
        fun userPort(setting: IntSetting): Int =
            read(setting.key)?.let(setting::decode) ?: DataStore.userPortDefault(setting)
        return when (listener) {
            Listener.MIXED -> {
                // disable_mixed_inbound only applies in VPN mode (DataStore.mixedInboundDisabled).
                val vpn = (read(Key.SERVICE_MODE) ?: Key.MODE_VPN) == Key.MODE_VPN
                if (value(DISABLE_MIXED_INBOUND) && vpn || value(RANDOM_INBOUND_PORT)) null
                else userPort(INBOUND_SOCKS_PORT)
            }
            Listener.DNS_IN -> userPort(CORE_DNS_IN_PORT).takeIf { it > 0 }
            Listener.CLASH_API -> value(CORE_BOX_CLASH_API).takeIf { it > 0 }
            Listener.BOX_API -> userPort(CORE_BOX_API_PORT).takeIf { it > 0 }
        }
    }

    /**
     * portConflict (SettingsRegistry.cpp): [pending] (key -> stored text) over the stored settings gives a listener a
     * port another one uses afterwards. Only listeners whose port changes are checked; while one was off the others
     * could take its port unchecked, so turning it back on is checked too.
     */
    @JvmStatic
    fun portConflict(
        pending: Map<String, String>,
        read: (String) -> String? = DataStore.configurationStore::getRaw,
    ): PortConflict? {
        val before = Listener.entries.associateWith { listenerPort(it, read) }
        val after = Listener.entries.associateWith { listenerPort(it) { key -> pending[key] ?: read(key) } }
        for (listener in Listener.entries) {
            val port = after[listener] ?: continue
            if (port == before[listener]) continue
            val holder = Listener.entries.firstOrNull { it != listener && after[it] == port } ?: continue
            val portKept = pending[listener.key].let { it == null || it == read(listener.key) }
            return PortConflict(listener, holder, port, before[listener] == null && portKept)
        }
        return null
    }

    // ------------------------------------------------------------------------------------------------ lookup

    /** Every registered key, in declaration order. */
    @JvmStatic
    val all: List<Setting<*>> get() = entries

    private val byKey: Map<String, Setting<*>> by lazy { entries.associateBy { it.key } }

    @JvmStatic
    fun find(key: String): Setting<*>? = byKey[key]

    /** The encoded default of a registered key, null for any other key. */
    @JvmStatic
    fun defaultOf(key: String): String? = byKey[key]?.encodedDefault

    /** Whether log_level [level] lets a line of [lineLevel] through; an unknown [level] counts as the default. */
    @JvmStatic
    fun logAllows(level: String, lineLevel: String): Boolean {
        val current = LOG_LEVELS.indexOf(level).takeIf { it >= 0 } ?: LOG_LEVELS.indexOf(LOG_LEVEL.default)
        return LOG_LEVELS.indexOf(lineLevel) >= current
    }

    /** An inbound address counts as LAN access unless it is a loopback one (mainwindow_setup.cpp:742). */
    @JvmStatic
    fun isLoopbackAddress(address: String): Boolean {
        val a = address.trim().removePrefix("[").removeSuffix("]")
        return a.isEmpty() || a == "localhost" || a == "::1" || a.startsWith("127.")
    }
}

/** The desktop's input checks (dialog_vpn_settings.cpp:20-41, generate.cpp IsValidDuration, dialog_preset_settings.cpp). */
object SettingValidators {

    private val DURATION = Regex("^(?:\\d+(?:\\.\\d+)?(?:ns|us|ms|s|m|h|d))+$")
    private val RANGE = Regex("^[0-9]+(-[0-9]+)?$")

    @JvmStatic
    fun isPort(port: Int): Boolean = port in 1..65535

    @JvmStatic
    fun isPort(text: String): Boolean = text.trim().toIntOrNull()?.let(::isPort) == true

    @JvmStatic
    fun isDuration(text: String): Boolean = DURATION.matches(text)

    @JvmStatic
    fun isDurationOrEmpty(text: String): Boolean = text.isEmpty() || isDuration(text)

    /** A fragment size / sleep: `n` or `min-max`. */
    @JvmStatic
    fun isRangeOrEmpty(text: String): Boolean = text.isEmpty() || RANGE.matches(text)

    /** `address/prefix` of the requested family (IsValidCIDR). */
    @JvmStatic
    fun isCidr(text: String, ipv6: Boolean): Boolean {
        val parts = text.trim().split('/')
        if (parts.size != 2) return false
        val prefix = parts[1].trim().toIntOrNull() ?: return false
        val address = parts[0].trim()
        return if (ipv6) {
            address.contains(':') && Hosts.parseIpv6(address) != null && prefix in 0..128
        } else {
            !address.contains(':') && address.contains('.') && Hosts.parseIpv4(address) != null && prefix in 0..32
        }
    }

    /** An address or CIDR of either family that does not cover every address (IsValidRange + the /0 check). */
    @JvmStatic
    fun isPrivateRange(text: String): Boolean {
        val range = text.trim()
        if (!range.contains('.') && !range.contains(':')) return false
        val parts = range.split('/')
        if (parts.size > 2) return false
        val ipv6 = parts[0].contains(':')
        if (parts.size == 1) return if (ipv6) Hosts.parseIpv6(parts[0]) != null else Hosts.parseIpv4(parts[0]) != null
        return isCidr(range, ipv6) && parts[1].trim().toInt() > 0
    }

    /** Hosts-file lines `address name…` (ParsePredefinedDNS). */
    @JvmStatic
    fun isPredefinedDns(lines: List<String>): Boolean =
        io.nekohasekai.sagernet.outbound.config.PredefinedDns.parse(lines) != null

    /** Non-blank lines of a multi-line editor. */
    @JvmStatic
    fun lines(text: String?): List<String> = text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
}
