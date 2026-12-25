package io.nekohasekai.sagernet.outbound.link

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.upgradeXrayFinalmask
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.vtr

/** LinkSwitch (utils.cpp): a switch as links write it, in any letter case; null for other text. */
fun linkSwitch(value: String): Boolean? = when (QtStrings.trimmed(value).lowercase()) {
    "1", "true", "yes", "on" -> true
    "0", "false", "no", "off" -> false
    else -> null
}

/** IsLinkFlagOn (utils.cpp). */
fun isLinkFlagOn(value: String): Boolean = linkSwitch(value) == true

/** ReadQueryFlag (utils.cpp): [current] when the link lacks the key; other text than a switch means off. */
fun readQueryFlag(query: LinkQuery, key: String, current: Boolean): Boolean =
    if (query.has(key)) isLinkFlagOn(query.valueFully(key)) else current

/** ReadLinkUdpOverTcp (utils.cpp): `uot` is a switch or the version of UDP over TCP. */
fun readLinkUdpOverTcp(query: LinkQuery, current: Boolean): Boolean {
    if (!query.has("uot")) return current
    val text = query.valueFully("uot")
    return isLinkFlagOn(text) || QtStrings.toInt(text) > 0
}

/**
 * LinkSecurity (utils.h): what a link says about TLS. [security] is tls, reality or none, else the link's own text. In a
 * link without security, an sni means tls, an sni with a pbk reality, and neither leaves it empty.
 */
class LinkSecurity(@JvmField val security: String, @JvmField val serverName: String) {
    /** An sni also turns TLS on beside an unknown security. */
    val enablesTls: Boolean
        get() = security == "tls" || security == "reality" || (security != "none" && serverName.isNotEmpty())
}

/** ReadLinkSecurity (utils.cpp). */
fun readLinkSecurity(query: LinkQuery): LinkSecurity {
    fun text(key: String) = QtStrings.trimmed(query.valueFully(key))
    val named = text("security").lowercase()
    val serverName = text(if (query.has("peer")) "peer" else "sni")
    val security = when (linkSwitch(named)) {
        true -> "tls"
        false -> "none"
        null -> if (named.isNotEmpty() || serverName.isEmpty()) named else if (text("pbk").isEmpty()) "tls" else "reality"
    }
    return LinkSecurity(security, serverName)
}

/** ReadLinkHeaders (utils.cpp): links carry headers as name|value|name|value. */
fun readLinkHeaders(query: LinkQuery): MutableList<String> {
    val raw = query.valueFully("headers")
    if (raw.isEmpty()) return ArrayList()
    val headers = QtStrings.split(raw, "|")
    if (headers.size % 2 == 0) return headers
    ParseDiag.warn("headers", vtr(R.string.validation_transport_headers_pairs))
    return ArrayList()
}

/** ReadLinkFinalmask (utils.cpp): the link's fm or finalmask object in Xray's current spelling; empty when missing or unusable, which is reported. */
fun readLinkFinalmask(query: LinkQuery): JsonObject {
    val key = if (query.has("fm")) "fm" else "finalmask"
    if (!query.has(key)) return JsonObject()
    // Mask values are mostly base64 and hex, where a bare '+' is more likely literal than a space.
    val readings = query.valueDecodings(key, false)
    var parsed = JsonInput.parse(readings.first())
    for (reading in readings.drop(1)) {
        if (parsed.value != null) break
        parsed = JsonInput.parse(reading)
    }
    when (val value = parsed.value) {
        null -> ParseDiag.warn(key, vtr(R.string.validation_xray_finalmask_json, JsonInput.errorString(parsed.error)))
        is JsonObject -> return value.also { upgradeXrayFinalmask(it) }
        else -> ParseDiag.warn(key, vtr(R.string.validation_xray_finalmask_object))
    }
    return JsonObject()
}
