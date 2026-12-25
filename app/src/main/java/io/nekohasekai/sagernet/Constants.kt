package io.nekohasekai.sagernet

object Key {

    const val DB_PROFILE = "sager_net.db"

    const val MODE_VPN = "vpn"
    const val MODE_PROXY = "proxy"
    const val MODE_ROOT = "root"

    // What an open editor keeps (DataStore.profileCacheStore).

    const val PROFILE_DIRTY = "profileDirty"
    const val PROFILE_ID = "profileId"
    const val PROFILE_GROUP = "profileGroup"

    const val SERVER_CONFIG = "serverConfig"

    const val GROUP_NAME = "groupName"
    const val GROUP_TYPE = "groupType"

    const val SUBSCRIPTION_LINK = "subscriptionLink"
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
