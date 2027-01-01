package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SpeedTestSettings
import io.nekohasekai.sagernet.database.SettingsRegistry.Scope.*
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
 * Every desktop settings key the app adopts (src/database/SettingsSchema.cpp) with its desktop type and scope and the
 * Android default, then Android's own keys. The log filters are not adopted yet. An entry is the DataStore property
 * delegate of its key (property = lowerCamelCase of the key), gives
 * the preference screens their default through [SettingsStore], and validates restored values ([Setting.decode]):
 * a stored value its entry rejects reads as the default.
 */
object SettingsRegistry {

    /** What a backup does with a key. */
    enum class Scope {
        /** Every backup brings it. */
        Portable,

        /** The desktop's Host keys: a desktop backup leaves this phone's value, an Android one brings its own. */
        Host,

        /** Android's own keys: a desktop backup only brings one this phone has not set. */
        Phone,

        /** A backup carries it, a restore leaves this phone's value. */
        Kept,

        /** Never backed up, never restored. */
        Device,
    }

    /** With [reload] a running connection takes a change over only with a reload, which the settings screens offer. */
    class Setting<T>(
        @JvmField val key: String,
        @JvmField val default: T,
        @JvmField val scope: Scope,
        @JvmField val reload: Boolean,
        private val toText: (T) -> String,
        private val fromText: (String) -> T?,
    ) : ReadWriteProperty<Any?, T> {

        /** [value] in the desktop encoding. */
        fun encode(value: T): String = toText(value)

        /** [raw] (desktop encoding) as a value of this key, or null when the key does not accept it. */
        fun decode(raw: String): T? = fromText(raw)

        val encodedDefault: String by lazy { encode(default) }

        fun read(store: SettingsStore): T = store.getRaw(key)?.let(::decode) ?: default

        fun write(store: SettingsStore, value: T) = store.putString(key, encode(value))

        override fun getValue(thisRef: Any?, property: KProperty<*>): T = read(DataStore.configurationStore)

        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) =
            write(DataStore.configurationStore, value)
    }

    private val entries = ArrayList<Setting<*>>()

    private fun <T> add(setting: Setting<T>) = setting.also { entries.add(it) }

    private fun bool(key: String, default: Boolean, scope: Scope = Portable, reload: Boolean = false) =
        add(Setting(key, default, scope, reload, SettingsStore::encodeBoolean) {
            when (it) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
        })

    private fun int(
        key: String, default: Int, scope: Scope = Portable, reload: Boolean = false, valid: (Int) -> Boolean = { true },
    ) = add(Setting(key, default, scope, reload, Int::toString) { SettingsStore.decodeInt(it)?.takeIf(valid) })

    private fun long(key: String, default: Long, scope: Scope = Portable, valid: (Long) -> Boolean = { true }) =
        add(Setting(key, default, scope, reload = false, Long::toString) { SettingsStore.decodeLong(it)?.takeIf(valid) })

    private fun string(
        key: String, default: String, scope: Scope = Portable, reload: Boolean = false, valid: (String) -> Boolean = { true },
    ) = add(Setting(key, default, scope, reload, { it }) { it.takeIf(valid) })

    private fun oneOf(
        key: String, default: String, values: List<String>, scope: Scope = Portable, reload: Boolean = false,
    ) = string(key, default, scope, reload) { it in values }

    private fun stringList(
        key: String, default: List<String>, scope: Scope = Portable, reload: Boolean = false,
        valid: (List<String>) -> Boolean = { true },
    ) = add(Setting(key, default, scope, reload, SettingsStore::encodeList) { SettingsStore.decodeList(it)?.takeIf(valid) })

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
    @JvmField val REMEMBER_ENABLE = bool("remember_enable", false, Host)
    @JvmField val SKIP_DELETE_CONFIRMATION = bool("skip_delete_confirmation", false)
    /** The selected group tab; resolved through GroupRepo (0 or a missing group = the first group). */
    @JvmField val CURRENT_GROUP = long("current_group", 0L) { it >= 0 }
    @JvmField val SHOW_CONFIG_SECURITY = bool("show_config_security", false)
    @JvmField val ALLOW_BETA_UPDATE = bool("allow_beta_update", false)
    /** BackupArchive::PartNames of the parts ticked for the last backup made; empty means all. */
    @JvmField val BACKUP_PARTS = stringList("backup_parts", emptyList(), Kept)

    // ------------------------------------------------------------------------------------------------ inbound

    /** Android adds the per-user offset while unset (DataStore.userPortDefault), as for the dns-in and API ports. */
    @JvmField val INBOUND_SOCKS_PORT = int("inbound_socks_port", 2080, Host, reload = true, valid = SettingValidators::isPort)
    @JvmField val INBOUND_ADDRESS = string("inbound_address", LOOPBACK_ADDRESS, Host, reload = true) { it.isNotBlank() }
    @JvmField val DISABLE_MIXED_INBOUND = bool("disable_mixed_inbound", false, Host, reload = true)
    @JvmField val RANDOM_INBOUND_PORT = bool("random_inbound_port", false, Host, reload = true)
    @JvmField val INBOUND_AUTH = bool("inbound_auth", false, Host, reload = true)
    @JvmField val INBOUND_USER = string("inbound_user", "", Host, reload = true)
    @JvmField val INBOUND_PASS = string("inbound_pass", "", Host, reload = true)
    @JvmField val CUSTOM_INBOUND = string("custom_inbound", "{\"inbounds\": []}", Host, reload = true)

    // ------------------------------------------------------------------------------------------------ tun

    /** Android 9000 (decision D2; desktop 1500). */
    @JvmField val VPN_MTU = int("vpn_mtu", 9000, Host, reload = true) { it in 1000..10000 }
    @JvmField val VPN_IPV6 = bool("vpn_ipv6", false, Host, reload = true)
    @JvmField val VPN_TUN_IPV4_CIDR = string("vpn_tun_ipv4_cidr", DEFAULT_TUN_IPV4_CIDR, Host, reload = true) {
        SettingValidators.isCidr(it, ipv6 = false)
    }
    @JvmField val VPN_TUN_IPV6_CIDR = string("vpn_tun_ipv6_cidr", DEFAULT_TUN_IPV6_CIDR, Host, reload = true) {
        SettingValidators.isCidr(it, ipv6 = true)
    }
    @JvmField val DISABLE_PRIVATE_RANGE_BYPASS = bool("disable_private_range_bypass", false, Host, reload = true)
    @JvmField val VPN_PRIVATE_RANGES = stringList("vpn_private_ranges", DEFAULT_PRIVATE_RANGES, Host, reload = true) { ranges ->
        ranges.all { SettingValidators.isPrivateRange(it) }
    }
    @JvmField val ENABLE_TUN_ROUTING = bool("enable_tun_routing", false, Host, reload = true)
    /** Android: a blocking VPN in the gaps of VPN mode (bg/KillSwitch), not the desktop's firewall guard. */
    @JvmField val KILL_SWITCH = bool("kill_switch", false, Host)

    // ------------------------------------------------------------------------------------------------ routing

    @JvmField val CURRENT_ROUTE_ID = long("current_route_id", 1L) { it > 0 }
    @JvmField val OUTBOUND_DOMAIN_STRATEGY = oneOf("outbound_domain_strategy", "", DOMAIN_STRATEGIES, reload = true)
    @JvmField val DOMAIN_STRATEGY = oneOf("domain_strategy", "", DOMAIN_STRATEGIES, reload = true)
    /** 0 GitHub, 1 jsDelivr (Cloudflare), 2 Gcore, 3 Quantil, 4 Fastly, 5 CDN (Const.hpp:51-62). */
    @JvmField val RULESET_MIRROR = int("ruleset_mirror", 1, reload = true) { it in 0..5 }
    @JvmField val ADBLOCK_ENABLE = bool("adblock_enable", false, reload = true)
    /** Sign-encoded minutes: negative is off, effective only from [MIN_AUTO_UPDATE_MINUTES]. */
    @JvmField val ROUTE_AUTO_UPDATE = int("route_auto_update", -1440)
    /** Epoch seconds. */
    @JvmField val ROUTE_AUTO_UPDATE_LAST = long("route_auto_update_last", 0L) { it >= 0 }

    // ------------------------------------------------------------------------------------------------ dns

    @JvmField val REMOTE_DNS = string("remote_dns", "https://8.8.8.8/dns-query", reload = true)
    @JvmField val REMOTE_DNS_DISABLE_IPV6 = bool("remote_dns_disable_ipv6", false, reload = true)
    @JvmField val DIRECT_DNS = string("direct_dns", "localhost", reload = true)
    @JvmField val DIRECT_DNS_DISABLE_IPV6 = bool("direct_dns_disable_ipv6", false, reload = true)
    /** Servers typed into the remote / direct DNS fields, newest first (DnsServerHistory). */
    @JvmField val REMOTE_DNS_HISTORY = stringList("remote_dns_history", emptyList())
    @JvmField val DIRECT_DNS_HISTORY = stringList("direct_dns_history", emptyList())
    @JvmField val CORE_BOX_UNDERLYING_DNS = string("core_box_underlying_dns", "", Host, reload = true)
    @JvmField val DNS_FINAL_OUT = oneOf("dns_final_out", RouteDns.FINAL_AUTO, DNS_FINAL_OUTS, reload = true)
    /** Its row marks a "remote" as chosen, not left over from when that was the default ([DataStore.migrateSettings]). */
    @JvmField val DNS_FINAL_OUT_AUTO_KNOWN = bool("dns_final_out_auto_known", true)
    @JvmField val ENABLE_DNS_ROUTING = bool("enable_dns_routing", true, reload = true)
    /** Decision D4. */
    @JvmField val FAKEDNS = bool("fakedns", false, reload = true)
    @JvmField val FAKEIP_DISABLE_IPV6 = bool("fakeip_disable_ipv6", false, reload = true)
    @JvmField val DNS_USE_HOSTS = bool("dns_use_hosts", false, reload = true)
    @JvmField val DNS_PREDEFINED_ENABLE = bool("dns_predefined_enable", true, reload = true)
    @JvmField val DNS_PREDEFINED_RULES = stringList("dns_predefined_rules", listOf("127.0.0.1 localhost"), reload = true) {
        SettingValidators.isPredefinedDns(it)
    }
    @JvmField val DNS_CACHE_CAPACITY = int("dns_cache_capacity", 65536, reload = true) { it >= 0 }
    @JvmField val DNS_QUERY_TIMEOUT = string("dns_query_timeout", "", reload = true, valid = SettingValidators::isDurationOrEmpty)
    @JvmField val DNS_OPTIMISTIC = bool("dns_optimistic", false, reload = true)
    @JvmField val DNS_OPTIMISTIC_TIMEOUT = string("dns_optimistic_timeout", "", reload = true, valid = SettingValidators::isDurationOrEmpty)
    @JvmField val DNS_DISABLE_CACHE = bool("dns_disable_cache", false, reload = true)
    @JvmField val DNS_DISABLE_EXPIRE = bool("dns_disable_expire", false, reload = true)
    @JvmField val DNS_PERSIST_CACHE = bool("dns_persist_cache", false, reload = true)
    @JvmField val DNS_REVERSE_MAPPING = bool("dns_reverse_mapping", false, reload = true)
    @JvmField val USE_DNS_OBJECT = bool("use_dns_object", false, reload = true)
    @JvmField val DNS_OBJECT = string("dns_object", "", reload = true)

    // ------------------------------------------------------------------------------------------------ presets

    @JvmField val MUX_PROTOCOL = oneOf("mux_protocol", "smux", MUX_PROTOCOLS, reload = true)
    @JvmField val MUX_MODE = oneOf("mux_mode", "max_streams", MUX_MODES, reload = true)
    @JvmField val MUX_CONCURRENCY = int("mux_concurrency", 8, reload = true) { it >= 0 }
    @JvmField val MUX_MAX_CONNECTIONS = int("mux_max_connections", 4, reload = true) { it >= 0 }
    @JvmField val MUX_MIN_STREAMS = int("mux_min_streams", 4, reload = true) { it >= 0 }
    @JvmField val MUX_PADDING = bool("mux_padding", false, reload = true)
    @JvmField val MUX_BRUTAL = bool("mux_brutal", false, reload = true)
    @JvmField val MUX_BRUTAL_UP_MBPS = int("mux_brutal_up_mbps", 0, reload = true) { it >= 0 }
    @JvmField val MUX_BRUTAL_DOWN_MBPS = int("mux_brutal_down_mbps", 0, reload = true) { it >= 0 }
    @JvmField val MUX_DEFAULT_ON = bool("mux_default_on", false, reload = true)
    @JvmField val XRAY_MUX_CONCURRENCY = int("xray_mux_concurrency", 8, reload = true) { it in -1..XRAY_MUX_MAX_COUNT }
    /** 0 = no limit. */
    @JvmField val XRAY_MUX_MAX_CONNECTIONS = int("xray_mux_max_connections", 0, reload = true) { it in 0..XRAY_MUX_MAX_COUNT }
    @JvmField val XRAY_MUX_XUDP_CONCURRENCY = int("xray_mux_xudp_concurrency", 16, reload = true) { it in -1..XRAY_MUX_MAX_COUNT }
    @JvmField val XRAY_MUX_XUDP_PROXY_UDP443 = oneOf("xray_mux_xudp_proxy_udp443", "reject", xrayXudpProxyUDP443Modes, reload = true)
    @JvmField val XRAY_MUX_DEFAULT_ON = bool("xray_mux_default_on", false, reload = true)
    /** What a profile's Keep default resolves to. */
    @JvmField val FRAGMENT_DEFAULT_METHOD = oneOf("fragment_default_method", "", FRAGMENT_METHODS, reload = true)
    @JvmField val FRAGMENT_IMPLEMENTATION = oneOf("fragment_implementation", "built-in", FRAGMENT_IMPLEMENTATIONS, reload = true)
    @JvmField val FRAGMENT_SIZE = string("fragment_size", "10-100", reload = true, valid = SettingValidators::isRangeOrEmpty)
    @JvmField val FRAGMENT_SLEEP = string("fragment_sleep", "2-5", reload = true, valid = SettingValidators::isRangeOrEmpty)
    @JvmField val TLS_TRICKS_DEFAULT_ON = bool("tls_tricks_default_on", false, reload = true)
    @JvmField val UTLS_FINGERPRINT = string("utlsFingerprint", "", reload = true)
    /** The spoof keys only travel through restores: the Android generator never emits `spoof` (decision D8). */
    @JvmField val TLS_SPOOF = string("tls_spoof", "")
    @JvmField val TLS_SPOOF_METHOD = oneOf("tls_spoof_method", "", TLS_SPOOF_METHODS)
    @JvmField val TLS_SPOOF_DEFAULT_ON = bool("tls_spoof_default_on", false)
    @JvmField val H2_IDLE_TIMEOUT = string("h2_idle_timeout", "", reload = true, valid = SettingValidators::isDurationOrEmpty)
    @JvmField val H2_KEEP_ALIVE_PERIOD = string("h2_keep_alive_period", "", reload = true, valid = SettingValidators::isDurationOrEmpty)
    @JvmField val H2_STREAM_RECEIVE_WINDOW = string("h2_stream_receive_window", "", reload = true)
    @JvmField val H2_CONNECTION_RECEIVE_WINDOW = string("h2_connection_receive_window", "", reload = true)
    @JvmField val H2_MAX_CONCURRENT_STREAMS = int("h2_max_concurrent_streams", 0, reload = true) { it >= 0 }
    @JvmField val QUIC_INITIAL_PACKET_SIZE = int("quic_initial_packet_size", 0, reload = true) { it >= 0 }
    @JvmField val QUIC_DISABLE_PATH_MTU_DISCOVERY = bool("quic_disable_path_mtu_discovery", false, reload = true)

    // ------------------------------------------------------------------------------------------------ testing

    @JvmField val TEST_URL = string("test_url", "http://cp.cloudflare.com/") { it.isNotBlank() }
    @JvmField val URL_TEST_TIMEOUT_MS = int("url_test_timeout_ms", 5000) { it > 0 }
    @JvmField val URL_TEST_CHECK_STALL = bool("url_test_check_stall", true, reload = true)
    @JvmField val TEST_CONCURRENT = int("test_concurrent", 10) { it > 0 }
    @JvmField val DIRECT_TEST_URL = string("direct_test_url", "", reload = true)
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

    @JvmField val WARP_MODE = oneOf("warp_mode", "wireguard", WARP_MODES, reload = true)
    @JvmField val WARP_EP = string("warp_ep", "", reload = true)
    @JvmField val WARP_PRIVATE_KEY = string("warp_private_key", "", reload = true)
    @JvmField val WARP_PUBLIC_KEY = string("warp_public_key", "", reload = true)
    @JvmField val WARP_IFC_ADDRS = stringList("warp_ifc_addrs", emptyList(), reload = true)
    @JvmField val WARP_RESERVED = stringList("warp_reserved", emptyList(), reload = true)
    /** AmneziaWG I1-I5 of warp_mode "amnezia", generated with the identity so config builds need no core call. */
    @JvmField val WARP_AMNEZIA_PACKETS = stringList("warp_amnezia_packets", emptyList(), reload = true)
    @JvmField val WARP_TOS_ACCEPTED = bool("warp_tos_accepted", false)
    @JvmField val WARP_MASQUE_EP = string("warp_masque_ep", "", reload = true)
    @JvmField val WARP_MASQUE_PRIVATE_KEY = string("warp_masque_private_key", "", reload = true)
    @JvmField val WARP_MASQUE_PEER_PUBLIC_KEY = string("warp_masque_peer_public_key", "", reload = true)
    @JvmField val WARP_MASQUE_IFC_ADDRS = stringList("warp_masque_ifc_addrs", emptyList(), reload = true)
    @JvmField val WARP_MASQUE_SNI = string("warp_masque_sni", "consumer-masque.cloudflareclient.com", reload = true)
    /** 0 HTTP/3 with fallback, 1 HTTP/3 only, 2 HTTP/2 (SettingsRepo.h:266). */
    @JvmField val WARP_MASQUE_HTTP_MODE = int("warp_masque_http_mode", 0, reload = true) { it in 0..2 }
    /** Registration API hosts tried in order; empty = api.cloudflareclient.com. */
    @JvmField val WARP_API_HOSTS = stringList("warp_api_hosts", emptyList())
    /** Registration ClientHello shaping; the core skips it when registration goes through the mixed inbound. */
    @JvmField val WARP_API_TLS_FRAGMENT_METHOD = oneOf("warp_api_tls_fragment_method", "", FRAGMENT_METHODS)
    /** Segment only; empty = 500ms. */
    @JvmField val WARP_API_TLS_FRAGMENT_FALLBACK_DELAY =
        string("warp_api_tls_fragment_fallback_delay", "", valid = SettingValidators::isDurationOrEmpty)
    /** Find WARP endpoint: the node filter's text, e.g. "!DME" (NodeFilter.parse). */
    @JvmField val WARP_FINDER_NODE_FILTER = string("warp_finder_node_filter", "")

    // ------------------------------------------------------------------------------------------------ core

    /** Android "warn" (decision D9; desktop "info"). */
    @JvmField val LOG_LEVEL = oneOf("log_level", "warn", LOG_LEVELS, Host, reload = true)
    @JvmField val XRAY_LOG_LEVEL = oneOf("xray_log_level", "warning", XRAY_LOG_LEVELS, Host, reload = true)
    @JvmField val ENABLE_STATS = bool("enable_stats", true, reload = true)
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
        "serviceErrorDns", "serviceErrorGeo", "serviceErrorRuleSets",
    )
    /** Sign-encoded port: at most 0 is off. */
    @JvmField val CORE_BOX_CLASH_API = int("core_box_clash_api", -9090, Host, reload = true) { it in -65535..65535 }
    @JvmField val CORE_BOX_CLASH_LISTEN_ADDR = string("core_box_clash_listen_addr", LOOPBACK_ADDRESS, Host, reload = true) { it.isNotBlank() }
    @JvmField val CORE_BOX_CLASH_API_SECRET = string("core_box_clash_api_secret", "", Host, reload = true)
    /**
     * The sing-box API / dashboard port, sign-encoded like core_box_clash_api (at most 0 is off). Android serves the
     * dashboard by default, where it stands in for the desktop's stats panels (desktop -9091), so neither side's backup
     * should flip the other's; with the per-user offset while unset (DataStore.userPortDefault).
     */
    @JvmField val CORE_BOX_API_PORT = int("core_box_api_port", 9091, Device, reload = true) { it in -65535..65535 }
    /** Generated on first use when empty (SettingsRepo.cpp:15-19). */
    @JvmField val CORE_BOX_API_SECRET = string("core_box_api_secret", "", Host, reload = true)
    /** Android adds the per-user offset while unset (DataStore.userPortDefault). */
    @JvmField val CORE_DNS_IN_PORT = int("core_dns_in_port", 5533, Host, reload = true, valid = SettingValidators::isPort)
    /** 0 XHTTP only, 1 XHTTP and Reality, 2 all VLESS (Const.hpp:70-75). */
    @JvmField val XRAY_VLESS_PREFERENCE = int("xray_vless_preference", 1) { it in 0..2 }
    /** Where geoip.dat / geosite.dat come from when an Xray config needs them (SettingsRepo.h:305-307). */
    @JvmField val XRAY_GEOIP_URL = string("xray_geoip_url", "https://github.com/Loyalsoldier/v2ray-rules-dat/raw/release/geoip.dat", reload = true)
    @JvmField val XRAY_GEOSITE_URL = string("xray_geosite_url", "https://github.com/Loyalsoldier/v2ray-rules-dat/raw/release/geosite.dat", reload = true)
    @JvmField val SKIP_CERT = bool("skip_cert", false, reload = true)
    @JvmField val USE_MOZILLA_CERTS = bool("use_mozilla_certs", false, reload = true)
    /** Xray otherwise trusts only its built-in root certificates (SettingsRepo.h). */
    @JvmField val XRAY_USE_SYSTEM_CA = bool("xray_use_system_ca", false, reload = true)
    @JvmField val ENABLE_NTP = bool("enable_ntp", false, Host, reload = true)
    @JvmField val NTP_SERVER_ADDRESS = string("ntp_server_address", "", Host, reload = true)
    @JvmField val NTP_SERVER_PORT = int("ntp_server_port", 0, Host, reload = true) { it in 0..65535 }
    @JvmField val NTP_INTERVAL = string("ntp_interval", "", Host, reload = true, valid = SettingValidators::isDurationOrEmpty)
    @JvmField val NTP_OUTBOUND = oneOf("ntp_outbound", "direct", NTP_OUTBOUNDS, Host, reload = true)

    // ------------------------------------------------------------------------------------------------ Android-only
    // camelCase, never read by the desktop

    @JvmField val SERVICE_MODE = string("serviceMode", Key.MODE_VPN, Phone)

    @JvmField val PROXY_APPS = bool("proxyApps", false, Phone)
    @JvmField val BYPASS_MODE = bool("bypassMode", true, Phone)
    @JvmField val INDIVIDUAL = string("individual", "", Phone)
    @JvmField val BLOCK_EXCLUDED_APPS = bool("blockExcludedApps", true, Phone)
    /** The VPN hands the mixed inbound to apps as the system HTTP proxy (only without inbound_auth). */
    @JvmField val APPEND_HTTP_PROXY = bool("appendHttpProxy", false, Phone, reload = true)
    @JvmField val HTTP_PROXY_BYPASS = string("httpProxyBypass", "", Phone, reload = true)
    @JvmField val METERED_NETWORK = bool("meteredNetwork", false, Phone, reload = true)
    @JvmField val ALLOW_BYPASS = bool("allowBypass", false, Phone, reload = true)
    @JvmField val WAKE_RESET_CONNECTIONS = bool("wakeResetConnections", true, Phone)
    @JvmField val NETWORK_CHANGE_RESET_CONNECTIONS = bool("networkChangeResetConnections", true, Phone)

    /** Actions by network (NetworkActions): the list, and what the service remembers of it (NetworkActions.Memory). */
    @JvmField val NETWORK_ACTIONS = string("networkActions", "", Phone)
    @JvmField val NETWORK_ACTIONS_OWN = long("networkActionsOwn", 0L, Device)
    @JvmField val NETWORK_ACTIONS_SEEN = long("networkActionsSeen", 0L, Device)
    @JvmField val NETWORK_ACTIONS_HOLD = string("networkActionsHold", "", Device)

    @JvmField val ROOT_HIDE_INTERFACE = bool("rootHideInterface", true, Phone, reload = true)
    @JvmField val ROOT_INTERFACE_NAME = string("rootInterfaceName", "ifb9", Phone, reload = true)
    @JvmField val ROOT_PORT_LOCK = bool("rootPortLock", true, Phone, reload = true)
    @JvmField val ROOT_DNS_ALL_APPS = bool("rootDnsAllApps", true, Phone, reload = true)
    @JvmField val ROOT_OTHER_USERS = bool("rootOtherUsers", false, Phone, reload = true)
    @JvmField val ROOT_TETHER = bool("rootTether", true, Phone, reload = true)
    @JvmField val ROOT_HOTSPOT_ONLY = bool("rootHotspotOnly", false, Phone, reload = true)
    @JvmField val ROOT_VPN_REDIRECT = bool("rootVpnRedirect", false, Phone, reload = true)
    @JvmField val ROOT_TPROXY = bool("rootTproxy", false, Phone, reload = true)
    @JvmField val ROOT_HIDE_VPN_SERVICE = bool("rootHideVpnService", false, Phone)

    @JvmField val USE_SYSTEM_THEME = bool("useSystemTheme", false, Phone)
    @JvmField val APP_THEME = int("appTheme", 0, Phone)
    @JvmField val NIGHT_THEME = int("nightTheme", 0, Phone)
    @JvmField val AMOLED_THEME = bool("amoledTheme", false, Phone)
    @JvmField val BAR_STYLE = int("barStyle", 0, Phone)
    @JvmField val CORNER_STYLE = int("cornerStyle", 0, Phone)
    @JvmField val APP_LANGUAGE = string("appLanguage", "", Phone)
    @JvmField val ALWAYS_SHOW_ADDRESS = bool("alwaysShowAddress", false, Phone)
    @JvmField val GROUP_LAYOUT_MODE = int("groupLayoutMode", 0, Phone)
    @JvmField val COMPACT_PROFILE_ROWS = bool("compactProfileRows", false, Phone)
    @JvmField val COMPACT_GROUP_CARDS = bool("compactGroupCards", false, Phone)
    @JvmField val SHOW_DIRECT_SPEED = bool("showDirectSpeed", true, Phone)
    @JvmField val SHOW_GROUP_IN_NOTIFICATION = bool("showGroupInNotification", false, Phone)
    /** ServiceNotification's ACTION_ values. */
    @JvmField val NOTIFICATION_ACTIONS = stringList("notificationActions", listOf("stop", "next", "switch"), Phone)
    @JvmField val HIDE_FROM_RECENT_APPS = bool("hideFromRecentApps", false, Phone)
    @JvmField val LOG_BUF_SIZE = int("logBufSize", 0, Phone)
    @JvmField val LOG_FONT_SIZE = int("logFontSize", 0, Phone)
    @JvmField val LOG_EXPORT_REDACT = bool("logExportRedact", true, Phone)
    @JvmField val APP_TLS_VERSION = string("appTLSVersion", "1.2", Phone)
    @JvmField val UPDATE_CHECK_AUTO = bool("updateCheckAuto", false, Phone)
    /** The preview version whose hint was dismissed; the hint stays hidden for that version only. */
    @JvmField val PREVIEW_HINT_DISMISSED_VERSION = string("previewHintDismissedVersion", "", Phone)

    /** The selected profile, and the one last started, which may not be running. */
    @JvmField val PROFILE_ID = long("profileId", 0L, Phone)
    @JvmField val PROFILE_CURRENT = long("profileCurrent", 0L, Phone)
    /** The involvedProfileIds of the config PROFILE_CURRENT last started with, for ProfileManager.runningUses. */
    @JvmField val RUNNING_PROFILES = stringList("runningProfiles", emptyList(), Device)
    /** The routing profile that config was built with, 0 for a custom full config; read it through RouteManager.runningRouteId. */
    @JvmField val RUNNING_ROUTE = long("runningRoute", 0L, Device)
    /** The stored profile open in the editor, 0 for none; the clean-ups of :bg keep it. */
    @JvmField val EDITED_PROFILE = long("editedProfile", 0L, Device)

    @JvmField val WEBDAV_SERVER = string("webdavServer", "", Device)
    @JvmField val WEBDAV_USERNAME = string("webdavUsername", "", Device)
    @JvmField val WEBDAV_PASSWORD = string("webdavPassword", "", Device)
    @JvmField val WEBDAV_PATH = string("webdavPath", "Throne", Device)
    /** This device in the WebDAV backup list: a random UUID made on first use. */
    @JvmField val DEVICE_ID = string("deviceId", "", Device)
    /** The name the user gave this device for WebDAV backups; empty = [DataStore.defaultDeviceName]. */
    @JvmField val DEVICE_NAME = string("deviceName", "", Device)

    @JvmField val UPDATE_SKIPPED_VERSION_CODE = long("updateSkippedVersionCode", 0L, Device)
    /** The install of the app whose connection is on (PackageReplacedReceiver), 0 = none. */
    @JvmField val RESUME_AFTER_UPDATE = long("resumeAfterUpdate", 0L, Device)
    @JvmField val BATTERY_PROMPT_SHOWN = bool("batteryPromptShown", false, Device)
    /** The generated HWID used when ANDROID_ID is unavailable. */
    @JvmField val HWID_FALLBACK = string("hwidFallback", "", Device)
    @JvmField val WIFI_PERMISSION_ASKED = bool("wifiPermissionAsked", false, Device)
    /** Why the last start failed, until the next start or until the user dismisses it. */
    @JvmField val SERVICE_ERROR = string("serviceError", "", Device)
    /** The name of [SERVICE_ERROR]'s BaseService.Failure. */
    @JvmField val SERVICE_ERROR_KIND = string("serviceErrorKind", "", Device)
    /** When (epoch ms) the user agreed to start without those rule-sets; the next start spends it, 0 = none. */
    @JvmField val START_WITHOUT_RULE_SETS = long("startWithoutRuleSets", 0L, Device)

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
        fun userPort(setting: Setting<Int>): Int =
            read(setting.key)?.let(setting::decode) ?: DataStore.userPortDefault(setting)
        return when (listener) {
            Listener.MIXED -> {
                // disable_mixed_inbound only applies in VPN mode (DataStore.mixedInboundDisabled).
                val vpn = value(SERVICE_MODE) == Key.MODE_VPN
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

    private val byKey: Map<String, Setting<*>> by lazy { entries.associateBy { it.key } }

    @JvmStatic
    fun find(key: String): Setting<*>? = byKey[key]

    @JvmStatic
    fun keys(vararg scopes: Scope): Set<String> = entries.filter { it.scope in scopes }.mapTo(HashSet()) { it.key }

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
