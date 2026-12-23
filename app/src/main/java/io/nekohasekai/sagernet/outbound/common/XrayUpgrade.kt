package io.nekohasekai.sagernet.outbound.common

import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonNull
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf

// Xray refuses the nested list whenever it is present; before that a non-null flat address outranked it, and only its
// first server and user counted. Their fields replace every spelling of the same flat field.
private fun xrayFlattenServers(settings: JsonObject, list: String, users: Boolean): Boolean {
    if (xrayKeysNamed(settings, list).isEmpty()) return false
    val address = xrayValue(settings, "address", true)
    val servers = xrayValue(settings, list, true) as? JsonArray ?: JsonArray()
    val server = (if (servers.isEmpty()) null else servers[0] as? JsonObject) ?: JsonObject()
    val flat = !xrayUnset(address)
    if (!flat && server.isEmpty()) return false
    xrayRemoveNamed(settings, list)
    if (flat) return true
    fun merge(from: JsonObject) {
        for (key in from.sortedKeys()) {
            // Xray ignored a server's reverse and refused a user's, and the importer strips only the flat one.
            if (key.equals("reverse", ignoreCase = true)) continue
            xrayRemoveNamed(settings, key)
            settings[key] = from[key]
        }
    }
    val endpoint = server.copy()
    if (users) {
        val accounts = xrayValue(endpoint, "users", true) as? JsonArray ?: JsonArray()
        xrayRemoveNamed(endpoint, "users")
        if (accounts.isNotEmpty()) merge(accounts[0] as? JsonObject ?: JsonObject())
    }
    merge(endpoint)
    return true
}

// Xray ignores the top-level mux now and reads the same counts from settings.multiplex, mapped as XrayMuxSettings.build().
private fun xrayUpgradeLegacyMux(outbound: JsonObject, settings: JsonObject): Boolean {
    if (xrayKeysNamed(outbound, "mux").isEmpty()) return false
    val mux = xrayValue(outbound, "mux", true) as? JsonObject ?: JsonObject()
    xrayRemoveNamed(outbound, "mux")
    if (xrayValue(settings, "multiplex", true) != null) return true
    if (xrayValue(mux, "enabled", false) != true) return true
    val legacy = XrayMuxSettings(
        concurrency = JsonValues.toInt(xrayValue(mux, "concurrency", false)),
        max_connections = JsonValues.toInt(xrayValue(mux, "maxConnections", false)),
        xudp_concurrency = JsonValues.toInt(xrayValue(mux, "xudpConcurrency", false)),
        xudp_proxy_udp443 = JsonValues.toStringValue(xrayValue(mux, "xudpProxyUDP443", false)),
    )
    val multiplex = legacy.build()
    if (multiplex.isNotEmpty()) settings["multiplex"] = multiplex
    return true
}

// Cores before 26.12.22 read the counts of settings.multiplex under names Xray now ignores, which would turn Mux off.
private fun xrayRenameMultiplexCounts(settings: JsonObject): Boolean {
    var changed = false
    for (key in xrayKeysNamed(settings, "multiplex")) {
        val multiplex = settings[key] as? JsonObject ?: continue
        for ((older, name) in listOf("concurrency" to "maxInnerConns", "xudpConcurrency" to "xudpMaxInnerConns")) {
            val value = xrayValue(multiplex, older, false)
            if (!xrayRemoveNamed(multiplex, older)) continue
            if (value != null && xrayKeysNamed(multiplex, name).isEmpty()) multiplex[name] = value
            changed = true
        }
    }
    return changed
}

// Freedom's proxyProtocol 1 or 2 is now the proxy-protocol mask Xray appends to finalmask.tcp unless one is there.
private fun xrayUpgradeProxyProtocol(outbound: JsonObject, settings: JsonObject): Boolean {
    val version = when (val value = xrayValue(settings, "proxyProtocol", false)) {
        is Long -> value.toDouble()
        is Double -> value
        else -> return false
    }
    // Anything but a whole uint32 fails Xray's decoder, which a rewrite must not hide.
    if (version < 0 || version > 4294967295.0 || version != Math.floor(version)) return false
    if (version == 1.0 || version == 2.0) {
        val edited = outbound.copy()
        var usable = false
        xrayEditLive(xrayRoot(edited), "streamSettings", true) { streams ->
            xrayEditLive(streams, "finalmask", true) finalmasks@{ finalmasks ->
                val tcp = xrayLast(finalmasks, "tcp", true).first
                if (!xrayUnset(tcp) && tcp !is JsonArray) return@finalmasks
                usable = true
                val masks = (tcp as? JsonArray)?.copy() ?: JsonArray()
                if (masks.any { xrayMaskType(it) == "proxy-protocol" }) return@finalmasks
                masks.add(jsonObjectOf("type" to "proxy-protocol", "settings" to jsonObjectOf("version" to version.toLong())))
                for (finalmask in finalmasks) xrayRemoveNamed(finalmask.obj, "tcp")
                finalmasks.last().obj["tcp"] = masks
            }
        }
        if (!usable) return false
        for (key in outbound.keys()) outbound.remove(key)
        outbound.merge(edited)
    }
    xrayRemoveNamed(settings, "proxyProtocol")
    return true
}

// finalRules and blockDelay are deprecated names: a firewall, even an empty one, outranks finalRules, and blockDelay outranks delay.
private fun xrayUpgradeFreedom(outbound: JsonObject, settings: JsonObject): Boolean {
    var changed = false
    val finalRules = xrayValue(settings, "finalRules", true)
    if (finalRules != null) {
        val firewall = xrayValue(settings, "firewall", true)
        xrayRemoveNamed(settings, "finalRules")
        if (xrayUnset(firewall) && finalRules !== JsonNull) {
            xrayRemoveNamed(settings, "firewall")
            settings["firewall"] = finalRules
        }
        changed = true
    }
    for (key in xrayKeysNamed(settings, "firewall")) {
        val rules = settings[key] as? JsonArray ?: continue
        val upgraded = JsonArray()
        var edited = false
        for (item in rules) {
            val rule = (item as? JsonObject)?.copy()
            val blockDelay = rule?.let { xrayValue(it, "blockDelay", true) }
            if (rule == null || blockDelay == null) {
                upgraded.add(item)
                continue
            }
            xrayRemoveNamed(rule, "blockDelay")
            if (blockDelay !== JsonNull) {
                xrayRemoveNamed(rule, "delay")
                rule["delay"] = blockDelay
            }
            upgraded.add(rule)
            edited = true
        }
        if (!edited) continue
        settings[key] = upgraded
        changed = true
    }
    return xrayUpgradeProxyProtocol(outbound, settings) || changed
}

// Xray builds blackhole as this one blocking Freedom rule, without the transport and proxy settings it never used.
private fun xrayUpgradeBlackhole(outbound: JsonObject): Boolean {
    val settings = xrayValue(outbound, "settings", true)
    if (!xrayUnset(settings) && settings !is JsonObject) return false
    val response = xrayValue(settings as? JsonObject ?: JsonObject(), "response", true)
    if (!xrayUnset(response) && response !is JsonObject) return false
    val rule = jsonObjectOf("action" to "block", "delay" to 0, "logLevel" to "none")
    if (response is JsonObject) rule["reply"] = response
    for (key in listOf("protocol", "settings", "streamSettings", "proxySettings")) xrayRemoveNamed(outbound, key)
    outbound["protocol"] = "freedom"
    outbound["settings"] = jsonObjectOf("firewall" to JsonArray.of(rule))
    return true
}

/**
 * UpgradeXrayOutbound (xrayStreamSetting.cpp): rewrites what Xray now refuses, ignores or deprecates in an outbound of a
 * custom config: the nested vnext/servers lists, the top-level mux and old settings.multiplex counts of VLESS and VMess,
 * and Freedom's finalRules, blockDelay and proxyProtocol; true when any changed.
 */
fun upgradeXrayOutbound(outbound: JsonObject): Boolean {
    // Xray matches the protocol lower-cased, and settings is a json.RawMessage whose last spelling replaces the rest.
    val protocol = xrayLower(xrayValue(outbound, "protocol", false) as? String ?: "")
    // Xray's own conversion also drops the dialerProxy a chain hop gets later, which would switch a Freedom firewall off.
    if (protocol == "blackhole" || protocol == "block") return false
    val (settingsValue, settingsKey) = xrayLast(xrayRoot(outbound), "settings", true)
    if (settingsValue !is JsonObject || settingsKey == null) return false
    val settings = settingsValue.copy()
    val changed = when (protocol) {
        "vless", "vmess" -> {
            val flattened = xrayFlattenServers(settings, "vnext", true)
            val converted = xrayUpgradeLegacyMux(outbound, settings)
            xrayRenameMultiplexCounts(settings) || converted || flattened
        }
        "trojan", "shadowsocks" -> xrayFlattenServers(settings, "servers", false)
        "socks", "http" -> xrayFlattenServers(settings, "servers", true)
        "freedom", "direct" -> xrayUpgradeFreedom(outbound, settings)
        else -> false
    }
    if (changed) outbound[settingsKey] = settings
    return changed
}

/** UpgradeXrayConfig (xrayStreamSetting.cpp): [upgradeXrayOutbound] on every outbound of an Xray full config, whose blackholes also become Freedom; true when any changed. */
fun upgradeXrayConfig(config: JsonObject): Boolean {
    var changed = false
    for (key in xrayKeysNamed(config, "outbounds")) {
        val outbounds = config[key] as? JsonArray ?: continue
        val upgraded = JsonArray()
        var edited = false
        for (item in outbounds) {
            val outbound = (item as? JsonObject)?.copy()
            if (outbound == null) {
                upgraded.add(item)
                continue
            }
            // Throne gives no outbound of a full config a dialerProxy, so its blackholes can become the blocking Freedom.
            val protocol = xrayLower(xrayValue(outbound, "protocol", false) as? String ?: "")
            val blackhole = protocol == "blackhole" || protocol == "block"
            if (if (blackhole) xrayUpgradeBlackhole(outbound) else upgradeXrayOutbound(outbound)) {
                upgraded.add(outbound)
                edited = true
            } else {
                upgraded.add(item)
            }
        }
        if (!edited) continue
        config[key] = upgraded
        changed = true
    }
    return changed
}
