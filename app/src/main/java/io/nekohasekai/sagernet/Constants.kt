package io.nekohasekai.sagernet

object Key {

    const val DB_PROFILE = "sager_net.db"

    // Android-only keys of the configuration store; the desktop keys are in database.SettingsRegistry.

    const val APP_THEME = "appTheme"
    const val USE_SYSTEM_THEME = "useSystemTheme"
    const val NIGHT_THEME = "nightTheme"
    const val AMOLED_THEME = "amoledTheme"
    const val APP_LANGUAGE = "appLanguage"
    const val SERVICE_MODE = "serviceMode"
    const val MODE_VPN = "vpn"
    const val MODE_PROXY = "proxy"
    const val MODE_ROOT = "root"

    const val ROOT_HIDE_INTERFACE = "rootHideInterface"
    const val ROOT_INTERFACE_NAME = "rootInterfaceName"
    const val ROOT_PORT_LOCK = "rootPortLock"
    const val ROOT_DNS_ALL_APPS = "rootDnsAllApps"
    const val ROOT_OTHER_USERS = "rootOtherUsers"
    const val ROOT_TETHER = "rootTether"
    const val ROOT_HOTSPOT_ONLY = "rootHotspotOnly"
    const val ROOT_VPN_REDIRECT = "rootVpnRedirect"
    const val ROOT_TPROXY = "rootTproxy"
    const val ROOT_HIDE_VPN_SERVICE = "rootHideVpnService"

    const val PROXY_APPS = "proxyApps"
    const val BYPASS_MODE = "bypassMode"
    const val INDIVIDUAL = "individual"
    const val BLOCK_EXCLUDED_APPS = "blockExcludedApps"
    const val METERED_NETWORK = "meteredNetwork"
    const val ALLOW_BYPASS = "allowBypass"

    const val SHOW_DIRECT_SPEED = "showDirectSpeed"
    const val SHOW_GROUP_IN_NOTIFICATION = "showGroupInNotification"
    const val NOTIFICATION_ACTIONS = "notificationActions"

    const val NETWORK_ACTIONS = "networkActions"
    const val NETWORK_ACTIONS_OWN = "networkActionsOwn"
    const val NETWORK_ACTIONS_SEEN = "networkActionsSeen"
    const val NETWORK_ACTIONS_HOLD = "networkActionsHold"

    const val APPEND_HTTP_PROXY = "appendHttpProxy"
    const val HTTP_PROXY_BYPASS = "httpProxyBypass"

    const val NETWORK_CHANGE_RESET_CONNECTIONS = "networkChangeResetConnections"
    const val WAKE_RESET_CONNECTIONS = "wakeResetConnections"
    const val LOG_BUF_SIZE = "logBufSize"
    const val ALWAYS_SHOW_ADDRESS = "alwaysShowAddress"

    const val HIDE_FROM_RECENT_APPS = "hideFromRecentApps"
    const val PREVIEW_HINT_DISMISSED_VERSION = "previewHintDismissedVersion"
    const val GROUP_LAYOUT_MODE = "groupLayoutMode"
    const val COMPACT_PROFILE_ROWS = "compactProfileRows"
    const val COMPACT_GROUP_CARDS = "compactGroupCards"

    const val PROFILE_DIRTY = "profileDirty"
    const val PROFILE_ID = "profileId"
    const val PROFILE_GROUP = "profileGroup"
    const val PROFILE_CURRENT = "profileCurrent"
    const val RUNNING_PROFILES = "runningProfiles"
    const val RUNNING_ROUTE = "runningRoute"

    const val SERVER_CONFIG = "serverConfig"

    const val GROUP_NAME = "groupName"
    const val GROUP_TYPE = "groupType"

    const val SUBSCRIPTION_LINK = "subscriptionLink"

    //

    const val APP_TLS_VERSION = "appTLSVersion"

    const val UPDATE_CHECK_AUTO = "updateCheckAuto"
    const val UPDATE_SKIPPED_VERSION_CODE = "updateSkippedVersionCode"
    const val RESUME_AFTER_UPDATE = "resumeAfterUpdate"
    const val BATTERY_PROMPT_SHOWN = "batteryPromptShown"
    const val LOG_EXPORT_REDACT = "logExportRedact"
    const val LOG_FONT_SIZE = "logFontSize"
    const val HWID_FALLBACK = "hwidFallback"
    const val WIFI_PERMISSION_ASKED = "wifiPermissionAsked"
    const val SERVICE_ERROR = "serviceError"
    const val SERVICE_ERROR_DNS = "serviceErrorDns"
    const val SERVICE_ERROR_GEO = "serviceErrorGeo"
    const val SERVICE_ERROR_RULE_SETS = "serviceErrorRuleSets"
    const val START_WITHOUT_RULE_SETS = "startWithoutRuleSets"

    const val WEBDAV_SERVER = "webdavServer"
    const val WEBDAV_USERNAME = "webdavUsername"
    const val WEBDAV_PASSWORD = "webdavPassword"
    const val WEBDAV_PATH = "webdavPath"
    const val DEVICE_ID = "deviceId"
    const val DEVICE_NAME = "deviceName"
}

object Action {
    const val SERVICE = "io.nekohasekai.sagernet.SERVICE"
    const val CLOSE = "io.nekohasekai.sagernet.CLOSE"
    const val RELOAD = "io.nekohasekai.sagernet.RELOAD"

    // const val SWITCH_WAKE_LOCK = "io.nekohasekai.sagernet.SWITCH_WAKELOCK"
    const val RESET_UPSTREAM_CONNECTIONS = "io.nekohasekai.sagernet.RESET_UPSTREAM_CONNECTIONS"

    // Every action of the service receiver needs its own branch there: its fallback does nothing.
    const val SWITCH_NEXT = "io.nekohasekai.sagernet.SWITCH_NEXT"
    const val SWITCH_PREVIOUS = "io.nekohasekai.sagernet.SWITCH_PREVIOUS"
    const val SWITCH_PROFILE = "io.nekohasekai.sagernet.SWITCH_PROFILE"
    const val REFRESH_WIFI_STATE = "io.nekohasekai.sagernet.REFRESH_WIFI_STATE"

    /** The notification settings changed: the running notification is redrawn without a restart. */
    const val REFRESH_NOTIFICATION = "io.nekohasekai.sagernet.REFRESH_NOTIFICATION"

    /** The auto-selector [EXTRA_PROFILE_ID] goes back to automatic in the running core. */
    const val AUTO_SELECTOR_AUTOMATIC = "io.nekohasekai.sagernet.AUTO_SELECTOR_AUTOMATIC"

    /** The kill switch goes off, from its notification or the settings: a VPN stopped behind it lets go. */
    const val KILL_SWITCH_OFF = "io.nekohasekai.sagernet.KILL_SWITCH_OFF"

    /** A service that a network paused starts again. */
    const val RESUME = "io.nekohasekai.sagernet.RESUME"

    /** The list of network actions, or what decides whether they may pause, changed. */
    const val NETWORK_ACTIONS_CHANGED = "io.nekohasekai.sagernet.NETWORK_ACTIONS_CHANGED"
    const val EXTRA_PROFILE_ID = "profileId"

    /** The bg.NetworkActions.Start of a service start; without it the user asked. */
    const val EXTRA_START = "start"
}
