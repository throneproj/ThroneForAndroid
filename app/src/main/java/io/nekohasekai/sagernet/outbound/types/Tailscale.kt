package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.SecurityLevel
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.link.LinkBuilder
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.link.ParsedLink
import io.nekohasekai.sagernet.outbound.link.readQueryFlag
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Rule
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.keepItemsOnImport
import io.nekohasekai.sagernet.validation.vtr

/** The Checks of tailscale.h, shared by the editor and [Tailscale.validate]. */
object TailscaleChecks {
    @JvmField
    val DERP_SERVER: Rule = Validation.Rules.hostPort(false)

    @JvmStatic
    fun controlUrl(text: String): String = Validation.url(text, listOf("https", "http"))

    /** TailscaleRoute (sing-box protocol/tailscale/endpoint.go): a prefix, and not the default route. */
    @JvmStatic
    fun route(item: String): String {
        Validation.cidr(item).let { if (it.isNotEmpty()) return it }
        val route = QtStrings.trimmed(item)
        val address = route.substringBeforeLast('/')
        val unspecified = Hosts.parseIpv4(address) == 0L || Hosts.parseIpv6(address)?.all { it == 0.toByte() } == true
        return if (route.substringAfterLast('/') == "0" && unspecified) vtr(R.string.validation_tailscale_default_route) else ""
    }

    @JvmStatic
    fun exitNode(exitNode: String, advertiseExitNode: Boolean): String =
        if (!advertiseExitNode || QtStrings.trimmed(exitNode).isEmpty()) "" else vtr(R.string.validation_tailscale_exit_node)

    @JvmStatic
    fun derpRegion(text: String): String = Validation.int(text, 1, 65535)

    /** TailscaleDerpRegionUse: a pinned region excludes own servers and ignoring the control server's. */
    @JvmStatic
    fun derpRegionUse(region: Int, ownServers: Boolean, ignoreControlServers: Boolean): String =
        if (region <= 0 || (!ownServers && !ignoreControlServers)) "" else vtr(R.string.validation_tailscale_derp_region)
}

/**
 * tailscale (include/configs/outbounds/tailscale.h, src/configs/outbounds/tailscale.cpp): the sing-box `tailscale`
 * endpoint. Its `state_directory` comes from the generator, which knows the profile's id.
 */
class Tailscale : Outbound("tailscale") {

    @JvmField var auth_key: String = ""
    @JvmField var control_url: String = DEFAULT_CONTROL_URL
    @JvmField var ephemeral: Boolean = false
    @JvmField var hostname: String = ""
    @JvmField var accept_routes: Boolean = false
    @JvmField var exit_node: String = ""
    @JvmField var exit_node_allow_lan_access: Boolean = false
    @JvmField var advertise_routes: MutableList<String> = ArrayList()
    @JvmField var advertise_exit_node: Boolean = false

    /** Throne-only, never sent to the core. */
    @JvmField var globalDNS: Boolean = false

    /** 0: the nearest region. */
    @JvmField var derp_region: Int = 0

    /** host or host:port. */
    @JvmField var derp_servers: MutableList<String> = ArrayList()
    @JvmField var disable_control_derp_servers: Boolean = false

    override fun hasServerEndpoint(): Boolean = false

    /** tailscale::ParseFromLink. */
    override fun parseFromLink(url: ParsedLink): Boolean {
        if (!url.isValid) return false
        // The host is a fixed word: read as the server it would be the identity of every Tailscale profile.
        url.fragment?.let { name = it }

        val query = url.query
        if (query.has("auth_key")) auth_key = query.valueFully("auth_key")
        QtStrings.trimmed(query.valueFully("control_url")).let { if (it.isNotEmpty()) control_url = it }
        ephemeral = readQueryFlag(query, "ephemeral", ephemeral)
        if (query.has("hostname")) hostname = query.valueFully("hostname")
        accept_routes = readQueryFlag(query, "accept_routes", accept_routes)
        if (query.has("exit_node")) exit_node = query.valueFully("exit_node")
        exit_node_allow_lan_access = readQueryFlag(query, "exit_node_allow_lan_access", exit_node_allow_lan_access)
        if (query.has("advertise_routes")) {
            advertise_routes = keepItemsOnImport("advertise_routes", query.valueFully("advertise_routes").split(','), TailscaleChecks::route)
        }
        advertise_exit_node = readQueryFlag(query, "advertise_exit_node", advertise_exit_node)
        globalDNS = readQueryFlag(query, "globalDNS", globalDNS)
        globalDNS = readQueryFlag(query, "global_dns", globalDNS)
        if (query.has("derp_region")) derp_region = maxOf(0, QtStrings.toInt(query.valueFully("derp_region")))
        if (query.has("derp_servers")) {
            derp_servers = keepItemsOnImport("derp_servers", query.valueFully("derp_servers").split(','), TailscaleChecks.DERP_SERVER)
        }
        disable_control_derp_servers = readQueryFlag(query, "disable_control_derp_servers", disable_control_derp_servers)
        return true
    }

    /** tailscale::ParseFromJson. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "tailscale") return false
        super.parseFromJson(obj)
        if (obj.contains("auth_key")) auth_key = obj.string("auth_key")
        QtStrings.trimmed(obj.string("control_url")).let { if (it.isNotEmpty()) control_url = it }
        if (obj.contains("ephemeral")) ephemeral = obj.bool("ephemeral")
        if (obj.contains("hostname")) hostname = obj.string("hostname")
        if (obj.contains("accept_routes")) accept_routes = obj.bool("accept_routes")
        if (obj.contains("exit_node")) exit_node = obj.string("exit_node")
        if (obj.contains("exit_node_allow_lan_access")) exit_node_allow_lan_access = obj.bool("exit_node_allow_lan_access")
        // Older desktop editors stored [""] for an empty field, which the core rejects.
        if (obj.contains("advertise_routes")) {
            advertise_routes = keepItemsOnImport("advertise_routes", obj.array("advertise_routes").strings(), TailscaleChecks::route)
        }
        if (obj.contains("advertise_exit_node")) advertise_exit_node = obj.bool("advertise_exit_node")
        if (obj.contains("globalDNS")) globalDNS = obj.bool("globalDNS")
        if (obj.contains("derp_region")) derp_region = maxOf(0, obj.int("derp_region"))
        if (obj.contains("derp_servers")) derp_servers = derpFromJson(obj["derp_servers"])
        if (obj.contains("disable_control_derp_servers")) disable_control_derp_servers = obj.bool("disable_control_derp_servers")
        return true
    }

    /** tailscale::ParseFromClash. */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "tailscale") return false
        name = proxy.string("name")
        auth_key = QtStrings.trimmed(proxy.string("auth-key"))
        // Empty keeps Tailscale's own control plane, as in mihomo.
        QtStrings.trimmed(proxy.string("control-url")).let { if (it.isNotEmpty()) control_url = it }
        hostname = QtStrings.trimmed(proxy.string("hostname"))
        ephemeral = proxy.bool("ephemeral")
        accept_routes = proxy.bool("accept-routes")
        exit_node = QtStrings.trimmed(proxy.string("exit-node"))
        exit_node_allow_lan_access = proxy.bool("exit-node-allow-lan-access")
        return true
    }

    /** tailscale::ExportToLink. */
    override fun exportToLink(): String {
        val url = LinkBuilder("ts")
        url.host = "tailscale"
        if (name.isNotEmpty()) url.fragment = name

        if (auth_key.isNotEmpty()) url.addQueryItem("auth_key", auth_key)
        if (control_url.isNotEmpty()) url.addQueryItem("control_url", control_url)
        if (ephemeral) url.addQueryItem("ephemeral", "true")
        if (hostname.isNotEmpty()) url.addQueryItem("hostname", hostname)
        if (accept_routes) url.addQueryItem("accept_routes", "true")
        if (exit_node.isNotEmpty()) url.addQueryItem("exit_node", exit_node)
        if (exit_node_allow_lan_access) url.addQueryItem("exit_node_allow_lan_access", "true")
        if (advertise_routes.isNotEmpty()) url.addQueryItem("advertise_routes", advertise_routes.joinToString(","))
        if (advertise_exit_node) url.addQueryItem("advertise_exit_node", "true")
        if (globalDNS) url.addQueryItem("global_dns", "true")
        if (derp_region > 0) url.addQueryItem("derp_region", derp_region.toString())
        if (derp_servers.isNotEmpty()) url.addQueryItem("derp_servers", derp_servers.joinToString(","))
        if (disable_control_derp_servers) url.addQueryItem("disable_control_derp_servers", "true")
        return url.build()
    }

    /** tailscale::ExportToJson. */
    override fun exportToJson(): JsonObject {
        val obj = fields()
        obj["tag"] = name
        if (globalDNS) obj["globalDNS"] = true
        return obj
    }

    /** tailscale::Build. */
    override fun build(ctx: BuildContext): BuildResult = BuildResult(fields())

    /** tailscale::Fields: the keys the stored form and the core's config spell alike. */
    private fun fields(): JsonObject {
        val obj = jsonObjectOf("type" to "tailscale")
        if (auth_key.isNotEmpty()) obj["auth_key"] = auth_key
        if (control_url.isNotEmpty()) obj["control_url"] = control_url
        if (ephemeral) obj["ephemeral"] = true
        if (hostname.isNotEmpty()) obj["hostname"] = hostname
        if (accept_routes) obj["accept_routes"] = true
        if (exit_node.isNotEmpty()) obj["exit_node"] = exit_node
        if (exit_node_allow_lan_access) obj["exit_node_allow_lan_access"] = true
        if (advertise_routes.isNotEmpty()) obj["advertise_routes"] = JsonValues.stringArray(advertise_routes)
        if (advertise_exit_node) obj["advertise_exit_node"] = true
        if (derp_region > 0) obj["derp_region"] = derp_region
        if (derp_servers.isNotEmpty()) obj["derp_servers"] = derpToJson(derp_servers)
        if (disable_control_derp_servers) obj["disable_control_derp_servers"] = true
        return obj
    }

    /**
     * tailscale::DetourTraffic: the core's detour carries the control connection only; this sends relayed and direct
     * peer traffic the same way.
     */
    fun detourTraffic(obj: JsonObject) {
        val detour = obj.string("detour")
        obj["wireguard_dialer"] = jsonObjectOf("detour" to detour)
        // Without any DERP server the core refuses the dialer.
        if (!disable_control_derp_servers || derp_servers.isNotEmpty()) obj["derp_dialer"] = jsonObjectOf("detour" to detour)
    }

    /** tailscale::Validate. */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        fun report(field: String, message: String, value: String = "") = issues.addIssue(Severity.Error, field, message, value)
        fun reportItem(field: String, items: List<String>, rule: Rule) {
            val bad = items.firstOrNull { rule(it).isNotEmpty() } ?: return
            report(field, rule(bad), bad)
        }
        report("control_url", TailscaleChecks.controlUrl(control_url), control_url)
        reportItem("advertise_routes", advertise_routes, TailscaleChecks::route)
        report("exit_node", TailscaleChecks.exitNode(exit_node, advertise_exit_node), exit_node)
        reportItem("derp_servers", derp_servers, TailscaleChecks.DERP_SERVER)
        report("derp_region", TailscaleChecks.derpRegionUse(derp_region, derp_servers.isNotEmpty(), disable_control_derp_servers))
    }

    override fun setAddress(newAddr: String) {
        control_url = newAddr
    }

    override fun getAddress(): String = control_url

    override fun displayAddress(): String = control_url

    override fun displayType(): String = "Tailscale"

    override fun security(): SecurityInfo = SecurityInfo("Encrypted", "WireGuard", SecurityLevel.Secure)

    override fun isEndpoint(): Boolean = true

    companion object {
        const val DEFAULT_CONTROL_URL = "https://controlplane.tailscale.com"

        /** tailscaleDerpToJson: the core takes a bare host as a string and one with a port as an object. */
        private fun derpToJson(servers: List<String>): JsonArray {
            val array = JsonArray()
            for (text in servers) {
                val url = LinkParser.parse("tcp://$text")
                // Without a host the port is the last group of a bare IPv6 address.
                if (url.isValid && url.port > 0 && url.host.isNotEmpty()) {
                    array.add(jsonObjectOf("server" to url.host, "server_port" to url.port))
                } else {
                    array.add(if (text.startsWith('[')) text.substring(1).removeSuffix("]") else text)
                }
            }
            return array
        }

        /** tailscaleDerpFromJson. */
        private fun derpFromJson(value: Any?): MutableList<String> {
            val servers = ArrayList<String>()
            for (item in value as? JsonArray ?: listOf(value)) {
                if (item !is JsonObject) {
                    servers.add(JsonValues.toStringValue(item))
                    continue
                }
                var host = QtStrings.trimmed(item.string("server"))
                val port = item.int("server_port")
                if (port > 0 && host.isNotEmpty()) host = Hosts.wrapIpv6(host) + ":" + port
                val unused = item.sortedKeys().filter { it != "server" && it != "server_port" }
                if (unused.isNotEmpty()) {
                    ParseDiag.warn("derp_servers", vtr(R.string.validation_tailscale_derp_options, unused.joinToString(", ")), host)
                }
                servers.add(host)
            }
            return keepItemsOnImport("derp_servers", servers, TailscaleChecks.DERP_SERVER)
        }
    }
}
