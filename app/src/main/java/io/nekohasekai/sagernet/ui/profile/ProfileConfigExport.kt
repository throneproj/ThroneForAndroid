package io.nekohasekai.sagernet.ui.profile

import io.nekohasekai.sagernet.bg.proto.CoreConfigs
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.RouteDnsSettings
import io.nekohasekai.sagernet.ktx.toStringPretty
import io.nekohasekai.sagernet.outbound.config.DnsServers
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.types.WireGuard
import org.json.JSONObject

/** "Export configuration" of the profile share menu: the core configs the profile would start with, as pretty JSON. */
object ProfileConfigExport {

    /**
     * The config text and a file name for it: sing-box, then the Xray config and every Xray full config instance
     * (on_menu_export_config_triggered, mainwindow_profiles.cpp:182-229). All come from one build, because the
     * sing-box <-> Xray bridge ports and credentials are generated per build. Reads the database: call it off the
     * main thread.
     */
    fun export(entity: ProxyEntity): Pair<String, String> {
        val result = CoreConfigs.buildMain(entity)

        val xrayConfigs = ArrayList<String>()
        result.xrayConfig?.takeIf { it.isNotBlank() }?.let(xrayConfigs::add)
        xrayConfigs.addAll(result.xrayFullConfigs.filter { it.isNotBlank() })

        val text = StringBuilder(JSONObject(result.coreConfig).toStringPretty())
        xrayConfigs.forEachIndexed { i, xray ->
            val label = if (xrayConfigs.size == 1) "xray" else "xray ${i + 1}"
            text.append("\n\n// ").append(label).append('\n').append(JSONObject(xray).toStringPretty())
        }
        val name = if (xrayConfigs.isEmpty()) "${entity.displayName()}.json" else "${entity.displayName()}.txt"
        return text.toString() to name
    }

    // The WireGuard apps name the tunnel after the file, in at most 15 of these characters.
    private val NOT_TUNNEL = Regex("[^A-Za-z0-9_=+.-]+")

    /** A WireGuard profile as a .conf file, and a name for it. Reads the database, as [export] does. */
    fun exportConf(entity: ProxyEntity): Pair<String, String> {
        val wireguard = entity.outbound as WireGuard
        val name = wireguard.name.replace(NOT_TUNNEL, "-").trimStart('-', '.').take(15).ifEmpty { "throne" }
        return wireguard.exportToConf(confDns()) to "$name.conf"
    }

    /**
     * The profile stores no DNS server, and a full tunnel without one often leaves the client unable to resolve: the
     * .conf gets those of Remote DNS that are IP addresses, the only kind it can hold, else Google's.
     */
    private fun confDns(): List<String> = DnsServers.splitDnsAddresses(RouteDnsSettings.current().first.remoteDns)
        .mapNotNull { DnsServers.parseDnsAddress(it).address?.server }.filter(Hosts::isIpAddress).distinct()
        .ifEmpty { listOf("8.8.8.8", "8.8.4.4") }
}
