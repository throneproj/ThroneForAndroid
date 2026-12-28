package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.SecurityLevel
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.validation.Empty
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.jsonStringList
import io.nekohasekai.sagernet.validation.readChecked

/** The Checks of netbird.h, shared by the editor and [NetBird.validate]. */
object NetBirdChecks {
    /** kNetBirdPostQuantum: sing-box's post_quantum; empty turns it off. */
    @JvmField
    val POST_QUANTUM: List<String> = listOf("", "preferred", "required")

    @JvmStatic
    fun managementUrl(text: String): String = Validation.url(text, listOf("https", "http"))

    @JvmStatic
    fun setupKey(text: String): String = Validation.uuid(text, Empty.Allowed)

    @JvmStatic
    fun preSharedKey(text: String): String = Validation.base64Key(text, 32, empty = Empty.Allowed)
}

/**
 * netbird (include/configs/outbounds/netbird.h, src/configs/outbounds/netbird.cpp): the sing-box `netbird` endpoint.
 * Its `state_directory` comes from the generator, which knows the profile's id. It has no share link.
 */
class NetBird : Outbound("netbird") {

    @JvmField var management_url: String = DEFAULT_MANAGEMENT_URL

    /** Empty: the node signs in through the browser. */
    @JvmField var setup_key: String = ""
    @JvmField var hostname: String = ""

    /** A network ID, or a peer's name, address or public key. Empty: the one the management server applies, if any. */
    @JvmField var exit_node: String = ""
    @JvmField var pre_shared_key: String = ""
    @JvmField var post_quantum: String = ""
    @JvmField var extra_dns_labels: MutableList<String> = ArrayList()

    /** Throne-only, never sent to the core. */
    @JvmField var tunnel_dns: String = TUNNEL_DNS_PREFER

    override fun hasServerEndpoint(): Boolean = false

    /** netbird::ParseFromJson. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "netbird") return false
        super.parseFromJson(obj)
        QtStrings.trimmed(obj.string("management_url")).let { if (it.isNotEmpty()) management_url = it }
        if (obj.contains("setup_key")) setup_key = QtStrings.trimmed(obj.string("setup_key"))
        if (obj.contains("hostname")) hostname = obj.string("hostname")
        if (obj.contains("exit_node")) exit_node = obj.string("exit_node")
        if (obj.contains("pre_shared_key")) pre_shared_key = QtStrings.trimmed(obj.string("pre_shared_key"))
        post_quantum = readChecked(obj, "post_quantum", post_quantum, rule = Validation.Rules.oneOf(NetBirdChecks.POST_QUANTUM))
        if (obj.contains("extra_dns_labels")) extra_dns_labels = jsonStringList(obj["extra_dns_labels"], "extra_dns_labels")
        if (obj.contains("tunnel_dns")) tunnel_dns = obj.string("tunnel_dns")
        return true
    }

    override fun parseFromLink(link: String): Boolean = false

    /** netbird::ExportToJson. */
    override fun exportToJson(): JsonObject {
        val obj = fields()
        obj["tag"] = name
        obj["tunnel_dns"] = tunnel_dns
        return obj
    }

    /** netbird::Build. */
    override fun build(ctx: BuildContext): BuildResult = BuildResult(fields())

    /** netbird::Fields: the keys the stored form and the core's config spell alike. */
    private fun fields(): JsonObject {
        val obj = jsonObjectOf("type" to "netbird")
        if (management_url.isNotEmpty()) obj["management_url"] = management_url
        if (setup_key.isNotEmpty()) obj["setup_key"] = setup_key
        if (hostname.isNotEmpty()) obj["hostname"] = hostname
        if (exit_node.isNotEmpty()) obj["exit_node"] = exit_node
        if (pre_shared_key.isNotEmpty()) obj["pre_shared_key"] = pre_shared_key
        if (post_quantum.isNotEmpty()) obj["post_quantum"] = post_quantum
        if (extra_dns_labels.isNotEmpty()) obj["extra_dns_labels"] = JsonValues.stringArray(extra_dns_labels)
        return obj
    }

    /**
     * netbird::DetourTraffic: the core's detour carries the management connection only; this sends relayed and direct
     * peer traffic the same way.
     */
    fun detourTraffic(obj: JsonObject) {
        val detour = obj.string("detour")
        obj["relay_dialer"] = jsonObjectOf("detour" to detour)
        obj["wireguard_dialer"] = jsonObjectOf("detour" to detour)
    }

    /** netbird::Validate. */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        fun report(field: String, message: String, value: String = "") = issues.addIssue(Severity.Error, field, message, value)
        report("management_url", NetBirdChecks.managementUrl(management_url), management_url)
        report("setup_key", NetBirdChecks.setupKey(setup_key))
        report("pre_shared_key", NetBirdChecks.preSharedKey(pre_shared_key))
        report("post_quantum", Validation.oneOf(post_quantum, NetBirdChecks.POST_QUANTUM), post_quantum)
    }

    override fun setAddress(newAddr: String) {
        management_url = newAddr
    }

    override fun getAddress(): String = management_url

    override fun displayAddress(): String = management_url

    override fun displayType(): String = "NetBird"

    override fun security(): SecurityInfo = SecurityInfo("Encrypted", "WireGuard", SecurityLevel.Secure)

    override fun isEndpoint(): Boolean = true

    companion object {
        const val DEFAULT_MANAGEMENT_URL = "https://api.netbird.io:443"
    }
}
