package io.nekohasekai.sagernet.ui.route

import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.route.OutboundIds
import io.nekohasekai.sagernet.route.RouteDns
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RouteRule
import org.json.JSONArray
import org.json.JSONObject

/** Every member of a route profile or rule as JSON, to hand them between the routing screens in Intents. */
internal object RouteJson {

    fun ruleToJson(r: RouteRule): String = ruleObject(r).toString()

    fun ruleFromJson(text: String?): RouteRule = ruleFrom(JSONObject(text ?: "{}"))

    fun profileToJson(p: RouteProfile): String = JSONObject().apply {
        put("id", p.id)
        put("name", p.name)
        put("default_outbound_id", p.default_outbound_id)
        put("is_remote", p.is_remote)
        put("remote_url", p.remote_url)
        put("auto_update", p.auto_update)
        put("remote_last_update", p.remote_last_update)
        put("custom_dns", p.custom_dns)
        p.dns?.let { put("dns", JSONObject(it.toJson().toCompact())) }
        put("endpoints", JSONArray(p.endpointIds))
        put("inner_hop_endpoints", JSONArray(p.innerHopEndpointIds))
        put("rules", JSONArray().apply { for (r in p.rules) put(ruleObject(r)) })
    }.toString()

    fun profileFromJson(text: String?): RouteProfile {
        val obj = JSONObject(text ?: "{}")
        return RouteProfile().apply {
            id = obj.optLong("id")
            name = obj.optString("name")
            default_outbound_id = obj.optLong("default_outbound_id", OutboundIds.PROXY)
            is_remote = obj.optBoolean("is_remote")
            remote_url = obj.optString("remote_url")
            auto_update = obj.optBoolean("auto_update")
            remote_last_update = obj.optLong("remote_last_update")
            dns = obj.optJSONObject("dns")?.let { RouteDns.fromJson(JsonInput.fromOrgJson(it)) }
            custom_dns = obj.optBoolean("custom_dns") && dns != null
            endpointIds = longs(obj.optJSONArray("endpoints"))
            innerHopEndpointIds = longs(obj.optJSONArray("inner_hop_endpoints"))
            val arr = obj.optJSONArray("rules") ?: JSONArray()
            for (i in 0 until arr.length()) rules.add(ruleFrom(arr.optJSONObject(i) ?: continue))
        }
    }

    private fun ruleObject(r: RouteRule) = JSONObject().apply {
        put("name", r.name)
        put("type", r.type)
        put("disabled", r.disabled)
        put("remote", r.remote)
        put("sniffers", JSONArray(r.sniffers))
        for (attr in RouteRule.ATTRIBUTES) put(attr.name, attr.get(r).let { if (it is List<*>) JSONArray(it) else it })
    }

    private fun ruleFrom(obj: JSONObject) = RouteRule().apply {
        name = obj.optString("name")
        type = obj.optInt("type")
        disabled = obj.optBoolean("disabled")
        remote = obj.optBoolean("remote")
        obj.optJSONArray("sniffers")?.let { sniffers = lines(it) }
        for (attr in RouteRule.ATTRIBUTES) when (val value = obj.opt(attr.name)) {
            null -> {}
            is JSONArray -> attr.set(this, lines(value))
            is Number -> attr.set(this, value.toLong())
            else -> attr.set(this, value)
        }
    }

    private fun longs(values: JSONArray?): List<Long> =
        if (values == null) emptyList() else (0 until values.length()).map { values.optLong(it) }

    private fun lines(values: JSONArray): MutableList<String> =
        (0 until values.length()).map { values.optString(it) }.filterTo(ArrayList()) { it.isNotBlank() }
}
