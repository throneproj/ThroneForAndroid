package io.nekohasekai.sagernet.database

import android.os.Binder
import android.os.Build
import android.provider.Settings
import androidx.preference.PreferenceDataStore
import androidx.sqlite.db.SupportSQLiteDatabase
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.database.preference.RoomPreferenceDataStore
import io.nekohasekai.sagernet.database.preference.SettingsStore
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.boolean
import io.nekohasekai.sagernet.ktx.int
import io.nekohasekai.sagernet.ktx.long
import io.nekohasekai.sagernet.ktx.string
import io.nekohasekai.sagernet.ktx.stringToInt
import io.nekohasekai.sagernet.outbound.config.ExitThrough
import moe.matsuri.nb4a.TempDatabase
import java.util.UUID

object DataStore : OnPreferenceDataStoreChangeListener {

    // share service state in main & bg process
    @Volatile
    var serviceState = BaseService.State.Idle

    val configurationStore = SettingsStore({ SagerDatabase.instance }, SettingsRegistry::defaultOf)
    val profileCacheStore = RoomPreferenceDataStore(TempDatabase.profileCacheDao)

    // last used, but may not be running
    var currentProfile by configurationStore.long(Key.PROFILE_CURRENT)

    /** The involvedProfileIds of the config [currentProfile] last started with, for ProfileManager.runningUses. */
    var runningProfiles by configurationStore.stringList(Key.RUNNING_PROFILES)

    /** The routing profile the config [currentProfile] last started with was built with, 0 for a custom full config; read it through RouteManager.runningRouteId. */
    var runningRouteId by configurationStore.long(Key.RUNNING_ROUTE)

    var selectedProxy by configurationStore.long(Key.PROFILE_ID)

    // only in bg process
    var vpnService: VpnService? = null
    var baseService: BaseService.Interface? = null

    fun currentGroupId(): Long = GroupRepo.currentId()

    fun currentGroup(): ProxyGroup = GroupRepo.current()

    // ------------------------------------------------------------------------------------------------ Android-only

    var appTLSVersion by configurationStore.string(Key.APP_TLS_VERSION)
    var updateCheckAuto by configurationStore.boolean(Key.UPDATE_CHECK_AUTO)
    var updateSkippedVersionCode by configurationStore.long(Key.UPDATE_SKIPPED_VERSION_CODE)
    /** The profile id to restart once after an in-app update, 0 = none. */
    var resumeAfterUpdate by configurationStore.long(Key.RESUME_AFTER_UPDATE)
    var batteryPromptShown by configurationStore.boolean(Key.BATTERY_PROMPT_SHOWN)
    var logExportRedact by configurationStore.boolean(Key.LOG_EXPORT_REDACT) { true }
    /** The generated HWID used when ANDROID_ID is unavailable. */
    var hwidFallback by configurationStore.string(Key.HWID_FALLBACK)
    var wifiPermissionAsked by configurationStore.boolean(Key.WIFI_PERMISSION_ASKED)
    /** Why the last start failed, until the next start or until the user dismisses it. */
    var serviceError by configurationStore.string(Key.SERVICE_ERROR)
    /** [serviceError] asks for a working Direct DNS, so it offers the DNS settings instead of the logs. */
    var serviceErrorDns by configurationStore.boolean(Key.SERVICE_ERROR_DNS)
    /** [serviceError] is about Xray's geoip.dat / geosite.dat, so it offers the geo asset settings instead. */
    var serviceErrorGeo by configurationStore.boolean(Key.SERVICE_ERROR_GEO)
    /** [serviceError] is about remote rule-sets that could not be downloaded, so it offers to start without them. */
    var serviceErrorRuleSets by configurationStore.boolean(Key.SERVICE_ERROR_RULE_SETS)
    /** When (epoch ms) the user agreed to start without those rule-sets; the next start spends it, 0 = none. */
    var startWithoutRuleSets by configurationStore.long(Key.START_WITHOUT_RULE_SETS)

    /** Actions by network (NetworkActions): the list, and what the service remembers of it (NetworkActions.Memory). */
    var networkActions by configurationStore.string(Key.NETWORK_ACTIONS)
    var networkActionsOwn by configurationStore.long(Key.NETWORK_ACTIONS_OWN)
    var networkActionsSeen by configurationStore.long(Key.NETWORK_ACTIONS_SEEN)
    var networkActionsHold by configurationStore.string(Key.NETWORK_ACTIONS_HOLD)

    var groupLayoutMode by configurationStore.stringToInt(Key.GROUP_LAYOUT_MODE) { 0 }

    var networkChangeResetConnections by configurationStore.boolean(Key.NETWORK_CHANGE_RESET_CONNECTIONS) { true }
    var wakeResetConnections by configurationStore.boolean(Key.WAKE_RESET_CONNECTIONS) { true }

    var appTheme by configurationStore.int(Key.APP_THEME)
    var useSystemTheme by configurationStore.boolean(Key.USE_SYSTEM_THEME)
    var nightTheme by configurationStore.stringToInt(Key.NIGHT_THEME)
    var amoledTheme by configurationStore.boolean(Key.AMOLED_THEME)
    var appLanguage by configurationStore.string(Key.APP_LANGUAGE) { "" }
    var serviceMode by configurationStore.string(Key.SERVICE_MODE) { Key.MODE_VPN }
    val rootMode: Boolean get() = serviceMode == Key.MODE_ROOT

    var rootHideInterface by configurationStore.boolean(Key.ROOT_HIDE_INTERFACE) { true }
    var rootInterfaceName by configurationStore.string(Key.ROOT_INTERFACE_NAME) { "ifb9" }
    var rootPortLock by configurationStore.boolean(Key.ROOT_PORT_LOCK) { true }
    var rootDnsAllApps by configurationStore.boolean(Key.ROOT_DNS_ALL_APPS) { true }
    var rootOtherUsers by configurationStore.boolean(Key.ROOT_OTHER_USERS)
    var rootTether by configurationStore.boolean(Key.ROOT_TETHER) { true }
    var rootHotspotOnly by configurationStore.boolean(Key.ROOT_HOTSPOT_ONLY)
    var rootVpnRedirect by configurationStore.boolean(Key.ROOT_VPN_REDIRECT)
    var rootTproxy by configurationStore.boolean(Key.ROOT_TPROXY)
    var rootHideVpnService by configurationStore.boolean(Key.ROOT_HIDE_VPN_SERVICE)

    var showGroupInNotification by configurationStore.boolean(Key.SHOW_GROUP_IN_NOTIFICATION)
    var showDirectSpeed by configurationStore.boolean(Key.SHOW_DIRECT_SPEED) { true }
    var alwaysShowAddress by configurationStore.boolean(Key.ALWAYS_SHOW_ADDRESS)
    var compactProfileRows by configurationStore.boolean(Key.COMPACT_PROFILE_ROWS)
    var compactGroupCards by configurationStore.boolean(Key.COMPACT_GROUP_CARDS)

    var logBufSize by configurationStore.int(Key.LOG_BUF_SIZE) { 0 }
    var hideFromRecentApps by configurationStore.boolean(Key.HIDE_FROM_RECENT_APPS)
    // The preview version whose hint was dismissed; the hint stays hidden for that version only
    var previewHintDismissedVersion by configurationStore.string(Key.PREVIEW_HINT_DISMISSED_VERSION) { "" }

    var meteredNetwork by configurationStore.boolean(Key.METERED_NETWORK)
    var allowBypass by configurationStore.boolean(Key.ALLOW_BYPASS)
    var proxyApps by configurationStore.boolean(Key.PROXY_APPS)
    var bypass by configurationStore.boolean(Key.BYPASS_MODE) { true }
    var individual by configurationStore.string(Key.INDIVIDUAL)
    var blockExcludedApps by configurationStore.boolean(Key.BLOCK_EXCLUDED_APPS) { true }
    /** The VPN hands the mixed inbound to apps as the system HTTP proxy (only without inbound_auth). */
    var appendHttpProxy by configurationStore.boolean(Key.APPEND_HTTP_PROXY)
    var httpProxyBypass by configurationStore.string(Key.HTTP_PROXY_BYPASS) { "" }

    var webdavServer: String?
        get() = configurationStore.getString(Key.WEBDAV_SERVER)
        set(value) = configurationStore.putString(Key.WEBDAV_SERVER, value)

    var webdavUsername: String?
        get() = configurationStore.getString(Key.WEBDAV_USERNAME)
        set(value) = configurationStore.putString(Key.WEBDAV_USERNAME, value)

    var webdavPassword: String?
        get() = configurationStore.getString(Key.WEBDAV_PASSWORD)
        set(value) = configurationStore.putString(Key.WEBDAV_PASSWORD, value)

    var webdavPath: String?
        get() = configurationStore.getString(Key.WEBDAV_PATH) ?: "Throne"
        set(value) = configurationStore.putString(Key.WEBDAV_PATH, value)

    /** This device in the WebDAV backup list: a random UUID made on first use, never backed up or restored. */
    val deviceId: String
        @Synchronized get() = configurationStore.getString(Key.DEVICE_ID)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { configurationStore.putString(Key.DEVICE_ID, it) }

    /** The name the user gave this device for WebDAV backups; empty = [defaultDeviceName]. */
    var deviceName by configurationStore.string(Key.DEVICE_NAME) { "" }

    fun effectiveDeviceName(): String = deviceName.trim().ifEmpty { defaultDeviceName() }

    /** The system's device name (Settings › About phone), else manufacturer and model. */
    fun defaultDeviceName(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            runCatching { Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME) }
                .getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }

    // ------------------------------------------------------------------------------------------------ desktop keys
    // SettingsRegistry: property = lowerCamelCase of the desktop key.

    // general
    var rememberEnable by SettingsRegistry.REMEMBER_ENABLE
    var skipDeleteConfirmation by SettingsRegistry.SKIP_DELETE_CONFIRMATION
    var allowBetaUpdate by SettingsRegistry.ALLOW_BETA_UPDATE
    var backupParts by SettingsRegistry.BACKUP_PARTS

    // inbound

    // hopefully hashCode = mHandle doesn't change, currently this is true from KitKat to Nougat
    private val userIndex by lazy { Binder.getCallingUserHandle().hashCode() }

    /**
     * The default of a local listener's port: [setting]'s plus the Android user index, as Android users and work
     * profiles share one network stack.
     */
    fun userPortDefault(setting: SettingsRegistry.IntSetting): Int = setting.default + userIndex

    /** [setting]'s stored port; a missing row means [userPortDefault]. */
    private fun userPort(setting: SettingsRegistry.IntSetting): Int =
        configurationStore.getRaw(setting.key)?.let(setting::decode) ?: userPortDefault(setting)

    /** inbound_socks_port; a missing row means 2080 plus the Android user index. */
    var inboundSocksPort: Int
        get() = userPort(SettingsRegistry.INBOUND_SOCKS_PORT)
        set(value) = SettingsRegistry.INBOUND_SOCKS_PORT.write(configurationStore, value)

    var inboundAddress by SettingsRegistry.INBOUND_ADDRESS
    var disableMixedInbound by SettingsRegistry.DISABLE_MIXED_INBOUND
    var randomInboundPort by SettingsRegistry.RANDOM_INBOUND_PORT
    var inboundAuth by SettingsRegistry.INBOUND_AUTH
    var inboundUser by SettingsRegistry.INBOUND_USER
    var inboundPass by SettingsRegistry.INBOUND_PASS
    var customInbound by SettingsRegistry.CUSTOM_INBOUND

    /** disable_mixed_inbound only applies in VPN mode: the proxy-only and Root service modes need the mixed inbound. */
    val mixedInboundDisabled: Boolean
        get() = disableMixedInbound && serviceMode == Key.MODE_VPN

    /** inbound_address is anything but a loopback address (the desktop's "Allow other devices to connect"). */
    val allowLanAccess: Boolean
        get() = !SettingsRegistry.isLoopbackAddress(inboundAddress)

    /** Stores the per-user ports the inbound screen's preferences read by key, which would show the plain default. */
    fun initGlobal() {
        for (setting in listOf(SettingsRegistry.INBOUND_SOCKS_PORT, SettingsRegistry.CORE_DNS_IN_PORT)) {
            if (!configurationStore.contains(setting.key)) setting.write(configurationStore, userPort(setting))
        }
    }

    // tun
    var vpnMtu by SettingsRegistry.VPN_MTU
    var vpnIpv6 by SettingsRegistry.VPN_IPV6
    var vpnTunIpv4Cidr by SettingsRegistry.VPN_TUN_IPV4_CIDR
    var vpnTunIpv6Cidr by SettingsRegistry.VPN_TUN_IPV6_CIDR
    var disablePrivateRangeBypass by SettingsRegistry.DISABLE_PRIVATE_RANGE_BYPASS
    var vpnPrivateRanges by SettingsRegistry.VPN_PRIVATE_RANGES
    var enableTunRouting by SettingsRegistry.ENABLE_TUN_ROUTING
    var killSwitch by SettingsRegistry.KILL_SWITCH

    // routing
    var currentRouteId by SettingsRegistry.CURRENT_ROUTE_ID
    var outboundDomainStrategy by SettingsRegistry.OUTBOUND_DOMAIN_STRATEGY
    var domainStrategy by SettingsRegistry.DOMAIN_STRATEGY
    var rulesetMirror by SettingsRegistry.RULESET_MIRROR
    var adblockEnable by SettingsRegistry.ADBLOCK_ENABLE
    var routeAutoUpdate by SettingsRegistry.ROUTE_AUTO_UPDATE
    var routeAutoUpdateLast by SettingsRegistry.ROUTE_AUTO_UPDATE_LAST

    // dns
    var remoteDns by SettingsRegistry.REMOTE_DNS
    var remoteDnsDisableIpv6 by SettingsRegistry.REMOTE_DNS_DISABLE_IPV6
    var directDns by SettingsRegistry.DIRECT_DNS
    var directDnsDisableIpv6 by SettingsRegistry.DIRECT_DNS_DISABLE_IPV6
    var remoteDnsHistory by SettingsRegistry.REMOTE_DNS_HISTORY
    var directDnsHistory by SettingsRegistry.DIRECT_DNS_HISTORY
    var coreBoxUnderlyingDns by SettingsRegistry.CORE_BOX_UNDERLYING_DNS
    var dnsFinalOut by SettingsRegistry.DNS_FINAL_OUT
    var enableDnsRouting by SettingsRegistry.ENABLE_DNS_ROUTING
    var fakedns by SettingsRegistry.FAKEDNS
    var fakeipDisableIpv6 by SettingsRegistry.FAKEIP_DISABLE_IPV6
    var dnsUseHosts by SettingsRegistry.DNS_USE_HOSTS
    var dnsPredefinedEnable by SettingsRegistry.DNS_PREDEFINED_ENABLE
    var dnsPredefinedRules by SettingsRegistry.DNS_PREDEFINED_RULES
    var dnsCacheCapacity by SettingsRegistry.DNS_CACHE_CAPACITY
    var dnsQueryTimeout by SettingsRegistry.DNS_QUERY_TIMEOUT
    var dnsOptimistic by SettingsRegistry.DNS_OPTIMISTIC
    var dnsOptimisticTimeout by SettingsRegistry.DNS_OPTIMISTIC_TIMEOUT
    var dnsDisableCache by SettingsRegistry.DNS_DISABLE_CACHE
    var dnsDisableExpire by SettingsRegistry.DNS_DISABLE_EXPIRE
    var dnsPersistCache by SettingsRegistry.DNS_PERSIST_CACHE
    var dnsReverseMapping by SettingsRegistry.DNS_REVERSE_MAPPING
    var useDnsObject by SettingsRegistry.USE_DNS_OBJECT
    var dnsObject by SettingsRegistry.DNS_OBJECT

    // presets
    var muxProtocol by SettingsRegistry.MUX_PROTOCOL
    var muxMode by SettingsRegistry.MUX_MODE
    var muxConcurrency by SettingsRegistry.MUX_CONCURRENCY
    var muxMaxConnections by SettingsRegistry.MUX_MAX_CONNECTIONS
    var muxMinStreams by SettingsRegistry.MUX_MIN_STREAMS
    var muxPadding by SettingsRegistry.MUX_PADDING
    var muxBrutal by SettingsRegistry.MUX_BRUTAL
    var muxBrutalUpMbps by SettingsRegistry.MUX_BRUTAL_UP_MBPS
    var muxBrutalDownMbps by SettingsRegistry.MUX_BRUTAL_DOWN_MBPS
    var muxDefaultOn by SettingsRegistry.MUX_DEFAULT_ON
    var xrayMuxConcurrency by SettingsRegistry.XRAY_MUX_CONCURRENCY
    var xrayMuxMaxConnections by SettingsRegistry.XRAY_MUX_MAX_CONNECTIONS
    var xrayMuxXudpConcurrency by SettingsRegistry.XRAY_MUX_XUDP_CONCURRENCY
    var xrayMuxXudpProxyUdp443 by SettingsRegistry.XRAY_MUX_XUDP_PROXY_UDP443
    var xrayMuxDefaultOn by SettingsRegistry.XRAY_MUX_DEFAULT_ON
    var fragmentDefaultMethod by SettingsRegistry.FRAGMENT_DEFAULT_METHOD
    var fragmentImplementation by SettingsRegistry.FRAGMENT_IMPLEMENTATION
    var fragmentSize by SettingsRegistry.FRAGMENT_SIZE
    var fragmentSleep by SettingsRegistry.FRAGMENT_SLEEP
    var tlsTricksDefaultOn by SettingsRegistry.TLS_TRICKS_DEFAULT_ON
    var utlsFingerprint by SettingsRegistry.UTLS_FINGERPRINT
    var tlsSpoof by SettingsRegistry.TLS_SPOOF
    var tlsSpoofMethod by SettingsRegistry.TLS_SPOOF_METHOD
    var h2IdleTimeout by SettingsRegistry.H2_IDLE_TIMEOUT
    var h2KeepAlivePeriod by SettingsRegistry.H2_KEEP_ALIVE_PERIOD
    var h2StreamReceiveWindow by SettingsRegistry.H2_STREAM_RECEIVE_WINDOW
    var h2ConnectionReceiveWindow by SettingsRegistry.H2_CONNECTION_RECEIVE_WINDOW
    var h2MaxConcurrentStreams by SettingsRegistry.H2_MAX_CONCURRENT_STREAMS
    var quicInitialPacketSize by SettingsRegistry.QUIC_INITIAL_PACKET_SIZE
    var quicDisablePathMtuDiscovery by SettingsRegistry.QUIC_DISABLE_PATH_MTU_DISCOVERY

    // testing
    var testUrl by SettingsRegistry.TEST_URL
    var urlTestTimeoutMs by SettingsRegistry.URL_TEST_TIMEOUT_MS
    var urlTestCheckStall by SettingsRegistry.URL_TEST_CHECK_STALL
    var testConcurrent by SettingsRegistry.TEST_CONCURRENT
    var directTestUrl by SettingsRegistry.DIRECT_TEST_URL
    var exitCountryLookup by SettingsRegistry.EXIT_COUNTRY_LOOKUP
    var exitLookupProvider by SettingsRegistry.EXIT_LOOKUP_PROVIDER
    var speedTestMode by SettingsRegistry.SPEED_TEST_MODE
    var speedTestTimeoutMs by SettingsRegistry.SPEED_TEST_TIMEOUT_MS
    var simpleDlUrl by SettingsRegistry.SIMPLE_DL_URL

    // subscriptions (network)
    var userAgent2 by SettingsRegistry.USER_AGENT2
    var netUseProxy by SettingsRegistry.NET_USE_PROXY
    var netInsecure by SettingsRegistry.NET_INSECURE
    var subAutoUpdate by SettingsRegistry.SUB_AUTO_UPDATE
    var subAutoUpdateLast by SettingsRegistry.SUB_AUTO_UPDATE_LAST
    var subClear by SettingsRegistry.SUB_CLEAR
    var subShowChangePopup by SettingsRegistry.SUB_SHOW_CHANGE_POPUP
    var subSendHwid by SettingsRegistry.SUB_SEND_HWID
    var subCustomHwidParams by SettingsRegistry.SUB_CUSTOM_HWID_PARAMS
    var allowStoppingActiveProfile by SettingsRegistry.ALLOW_STOPPING_ACTIVE_PROFILE
    var subTlsVersion by SettingsRegistry.SUB_TLS_VERSION
    var subHttpVersion by SettingsRegistry.SUB_HTTP_VERSION
    var subRespectServerInterval by SettingsRegistry.SUB_RESPECT_SERVER_INTERVAL

    // exit
    @Volatile
    private var legacyExitMigrated = false

    /** exit_through; an unknown stored value reads as [ExitThrough.SERVER], and [migrateLegacyExit] rewrites it. */
    var exitThrough: ExitThrough
        get() {
            migrateLegacyExit()
            return ExitThrough.of(SettingsRegistry.EXIT_THROUGH.read(configurationStore))
        }
        set(value) {
            migrateLegacyExit()
            SettingsRegistry.EXIT_THROUGH.write(configurationStore, value.value)
        }

    /** WARP is the exit (the desktop's former enable_warp). */
    val isWarpExit: Boolean get() = exitThrough == ExitThrough.WARP

    /**
     * SettingsRepo::load: exit_through is migrated ([SettingsRegistry.migratedExitThrough]) and the retired exit rows
     * go; once per process, since both processes share the table and the migration is idempotent.
     */
    fun migrateLegacyExit() {
        if (legacyExitMigrated) return
        val store = configurationStore
        SettingsRegistry.migratedExitThrough(store::getRaw)?.let { SettingsRegistry.EXIT_THROUGH.write(store, it) }
        for (key in SettingsRegistry.RETIRED_EXIT_KEYS) if (store.contains(key)) store.remove(key)
        legacyExitMigrated = true
    }

    /**
     * DatabaseManager::applyMigrations and SettingsRepo::load on the rows of [db]: simple_dl_url's old default moves to
     * 5mb once ([MarkerEntity.SIMPLE_DL_URL_5MB]), a url_test_timeout_ms under 5000 rises to it once
     * ([MarkerEntity.URL_TEST_TIMEOUT_5S]), a "remote" dns_final_out from when that was the default becomes "auto" once,
     * the old graph window index becomes traffic_graph_seconds, the old fragment switches become methods and the retired
     * rows go. Runs as SagerDatabase.instance opens (so on raw SQL, never through the store) and after a restore.
     */
    fun migrateSettings(db: SupportSQLiteDatabase) {
        fun read(key: String): String? =
            db.query("SELECT `value` FROM `settings` WHERE `key` = ?", arrayOf<Any?>(key)).use {
                if (it.moveToFirst()) it.getString(0) else null
            }

        fun write(key: String, value: String) =
            db.execSQL("INSERT OR REPLACE INTO `settings` (`key`, `value`) VALUES (?, ?)", arrayOf<Any?>(key, value))

        fun marked(marker: String): Boolean =
            db.query("SELECT 1 FROM `markers` WHERE `key` = ?", arrayOf<Any?>(marker)).use { it.moveToFirst() }

        fun mark(marker: String) = db.execSQL("INSERT OR IGNORE INTO `markers` (`key`) VALUES (?)", arrayOf<Any?>(marker))

        db.beginTransaction()
        try {
            if (!marked(MarkerEntity.SIMPLE_DL_URL_5MB)) {
                // Only the old default: a URL the user chose stays.
                val url = SettingsRegistry.SIMPLE_DL_URL
                if (read(url.key) == SettingsRegistry.OLD_SIMPLE_DL_URL) write(url.key, url.encodedDefault)
                mark(MarkerEntity.SIMPLE_DL_URL_5MB)
            }
            if (!marked(MarkerEntity.URL_TEST_TIMEOUT_5S)) {
                val timeout = SettingsRegistry.URL_TEST_TIMEOUT_MS
                val saved = read(timeout.key)?.let { SettingsStore.decodeInt(it) }
                if (saved != null && saved in 1..<timeout.default) write(timeout.key, timeout.encodedDefault)
                mark(MarkerEntity.URL_TEST_TIMEOUT_5S)
            }
            val finalKnown = SettingsRegistry.DNS_FINAL_OUT_AUTO_KNOWN
            if (read(finalKnown.key) == null) {
                val final = SettingsRegistry.DNS_FINAL_OUT
                if (read(final.key) == "remote") write(final.key, final.encodedDefault)
                write(finalKnown.key, finalKnown.encodedDefault)
            }
            val seconds = SettingsRegistry.TRAFFIC_GRAPH_SECONDS
            if (read(seconds.key) == null) {
                read(SettingsRegistry.LEGACY_TRAFFIC_GRAPH_RANGE)?.let { SettingsStore.decodeInt(it) }
                    ?.let { SettingsRegistry.TRAFFIC_GRAPH_WINDOWS.getOrNull(it) }
                    ?.let { write(seconds.key, seconds.encode(it)) }
            }
            for ((setting, method) in SettingsRegistry.migratedFragmentMethods(::read)) write(setting.key, setting.encode(method))
            for (key in SettingsRegistry.RETIRED_KEYS) db.execSQL("DELETE FROM `settings` WHERE `key` = ?", arrayOf<Any?>(key))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // warp
    var warpMode by SettingsRegistry.WARP_MODE
    var warpEp by SettingsRegistry.WARP_EP
    var warpPrivateKey by SettingsRegistry.WARP_PRIVATE_KEY
    var warpPublicKey by SettingsRegistry.WARP_PUBLIC_KEY
    var warpIfcAddrs by SettingsRegistry.WARP_IFC_ADDRS
    var warpReserved by SettingsRegistry.WARP_RESERVED
    var warpAmneziaPackets by SettingsRegistry.WARP_AMNEZIA_PACKETS
    var warpTosAccepted by SettingsRegistry.WARP_TOS_ACCEPTED
    var warpMasqueEp by SettingsRegistry.WARP_MASQUE_EP
    var warpMasquePrivateKey by SettingsRegistry.WARP_MASQUE_PRIVATE_KEY
    var warpMasquePeerPublicKey by SettingsRegistry.WARP_MASQUE_PEER_PUBLIC_KEY
    var warpMasqueIfcAddrs by SettingsRegistry.WARP_MASQUE_IFC_ADDRS
    var warpMasqueSni by SettingsRegistry.WARP_MASQUE_SNI
    var warpMasqueHttpMode by SettingsRegistry.WARP_MASQUE_HTTP_MODE
    var warpApiHosts by SettingsRegistry.WARP_API_HOSTS
    var warpApiTlsFragmentMethod by SettingsRegistry.WARP_API_TLS_FRAGMENT_METHOD
    var warpApiTlsFragmentFallbackDelay by SettingsRegistry.WARP_API_TLS_FRAGMENT_FALLBACK_DELAY
    var warpFinderNodeFilter by SettingsRegistry.WARP_FINDER_NODE_FILTER

    // core
    var logLevel by SettingsRegistry.LOG_LEVEL
    var xrayLogLevel by SettingsRegistry.XRAY_LOG_LEVEL
    var enableStats by SettingsRegistry.ENABLE_STATS
    var trafficGraphSeconds by SettingsRegistry.TRAFFIC_GRAPH_SECONDS
    var coreBoxClashApi by SettingsRegistry.CORE_BOX_CLASH_API
    var coreBoxClashListenAddr by SettingsRegistry.CORE_BOX_CLASH_LISTEN_ADDR
    var coreBoxClashApiSecret by SettingsRegistry.CORE_BOX_CLASH_API_SECRET

    /** core_box_api_secret; an empty one is replaced by a random one and saved, as SettingsRepo.cpp:15-19 does. */
    var coreBoxApiSecret: String
        get() = SettingsRegistry.CORE_BOX_API_SECRET.read(configurationStore).ifEmpty {
            UUID.randomUUID().toString().replace("-", "").also { coreBoxApiSecret = it }
        }
        set(value) = SettingsRegistry.CORE_BOX_API_SECRET.write(configurationStore, value)

    /** core_box_api_port; a missing row means 9091 plus the Android user index. */
    var coreBoxApiPort: Int
        get() = userPort(SettingsRegistry.CORE_BOX_API_PORT)
        set(value) = SettingsRegistry.CORE_BOX_API_PORT.write(configurationStore, value)

    /** core_dns_in_port; a missing row means 5533 plus the Android user index. */
    var coreDnsInPort: Int
        get() = userPort(SettingsRegistry.CORE_DNS_IN_PORT)
        set(value) = SettingsRegistry.CORE_DNS_IN_PORT.write(configurationStore, value)
    var xrayVlessPreference by SettingsRegistry.XRAY_VLESS_PREFERENCE
    var xrayGeoipUrl by SettingsRegistry.XRAY_GEOIP_URL
    var xrayGeositeUrl by SettingsRegistry.XRAY_GEOSITE_URL
    var skipCert by SettingsRegistry.SKIP_CERT
    var useMozillaCerts by SettingsRegistry.USE_MOZILLA_CERTS
    var xrayUseSystemCa by SettingsRegistry.XRAY_USE_SYSTEM_CA
    var enableNtp by SettingsRegistry.ENABLE_NTP
    var ntpServerAddress by SettingsRegistry.NTP_SERVER_ADDRESS
    var ntpServerPort by SettingsRegistry.NTP_SERVER_PORT
    var ntpInterval by SettingsRegistry.NTP_INTERVAL
    var ntpOutbound by SettingsRegistry.NTP_OUTBOUND

    /** core_box_clash_api is on: a positive port. */
    val clashApiEnabled: Boolean get() = coreBoxClashApi > 0

    /** core_box_api_port is on: the sing-box API serves the dashboard on that loopback port. */
    val apiDashboardEnabled: Boolean get() = coreBoxApiPort > 0

    // ------------------------------------------------------------------------------------------------ old cache, DO NOT ADD

    var dirty by profileCacheStore.boolean(Key.PROFILE_DIRTY)
    var editingId by profileCacheStore.long(Key.PROFILE_ID)
    var editingGroup by profileCacheStore.long(Key.PROFILE_GROUP)

    var serverConfig by profileCacheStore.string(Key.SERVER_CONFIG)

    var groupName by profileCacheStore.string(Key.GROUP_NAME)
    /** 0 basic, 1 subscription: only chosen while creating a group. */
    var groupType by profileCacheStore.stringToInt(Key.GROUP_TYPE)

    var subscriptionLink by profileCacheStore.string(Key.SUBSCRIPTION_LINK)

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
    }
}
