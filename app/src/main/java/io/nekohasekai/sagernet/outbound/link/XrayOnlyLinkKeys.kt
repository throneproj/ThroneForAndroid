package io.nekohasekai.sagernet.outbound.link

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.upgradeXrayFinalmask
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonNull
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.vtr

/** XrayOnlyLinkLayer (utils.h): the finalmask layer Xray would apply to the link's traffic; Quic also reads quicParams. */
enum class XrayOnlyLinkLayer { Tcp, Udp, Quic }

/** [finalmask] is the link's fm/finalmask object after upgradeXrayFinalmask, empty when absent or unreadable. */
class XrayOnlyLinkResult(@JvmField val usable: Boolean, @JvmField val finalmask: JsonObject)

private enum class XrayMaskEffect { None, Dropped, Needed, Unknown }

/** xrayLinkMaskEffect (utils.cpp): Xray's tcpmaskLoader and udpmaskLoader (infra/conf/transport_finalmask.go). */
private fun xrayLinkMaskEffect(type: String, udp: Boolean): XrayMaskEffect {
    // filter screens inbound sources, so a client never applies it.
    if (type == "filter") return XrayMaskEffect.None
    val dropped = if (udp) listOf("noise", "udphop") else listOf("fragment")
    val needed = if (udp) {
        listOf("header-custom", "mkcp-legacy", "salamander", "sudoku", "xdns", "xicmp", "realm")
    } else {
        listOf("header-custom", "proxy-protocol", "sudoku", "xmc")
    }
    return when (type) {
        in dropped -> XrayMaskEffect.Dropped
        in needed -> XrayMaskEffect.Needed
        else -> XrayMaskEffect.Unknown
    }
}

/**
 * ReportXrayOnlyLinkKeys (utils.cpp): for a link sing-box runs, warns for each Xray-only key it drops (fm/finalmask
 * masks on this layer, quicParams, vcn) and reports an error, with usable false, for a mask the server needs. Names in
 * [handled] (mask types, "quicParams", "vcn") are skipped: the caller maps them itself from the result's finalmask.
 */
fun reportXrayOnlyLinkKeys(query: LinkQuery, layer: XrayOnlyLinkLayer, handled: Collection<String> = emptyList()): XrayOnlyLinkResult {
    var usable = true
    val key = if (query.has("fm")) "fm" else "finalmask"
    var finalmask = JsonObject()
    if (query.has(key)) {
        // Mask values are mostly base64 and hex, where a bare '+' is more likely literal than a space.
        val readings = query.valueDecodings(key, false)
        var parsed = JsonInput.parse(readings.first())
        for (reading in readings.drop(1)) {
            if (parsed.value != null) break
            parsed = JsonInput.parse(reading)
        }
        when (val value = parsed.value) {
            null -> ParseDiag.warn(key, vtr(R.string.validation_xray_finalmask_json, JsonInput.errorString(parsed.error)))
            is JsonObject -> {
                finalmask = value
                upgradeXrayFinalmask(finalmask)
            }
            else -> ParseDiag.warn(key, vtr(R.string.validation_xray_finalmask_object))
        }
    }

    // Xray leaves the other layer's masks unused on this traffic, so they are not reported.
    val udp = layer != XrayOnlyLinkLayer.Tcp
    val layerKey = if (udp) "udp" else "tcp"
    val masks = finalmask[layerKey]
    if (masks != null && masks !== JsonNull && masks !is JsonArray) {
        ParseDiag.warn("$key.$layerKey", vtr(R.string.validation_xray_finalmask_layer_list))
    }
    (masks as? JsonArray)?.forEachIndexed { i, entry ->
        val field = "$key.$layerKey[$i]"
        val type = (entry as? JsonObject)?.get("type")
        if (type !is String) {
            ParseDiag.warn(field, vtr(R.string.validation_xray_finalmask_no_type))
            return@forEachIndexed
        }
        if (type in handled) return@forEachIndexed
        when (xrayLinkMaskEffect(type, udp)) {
            XrayMaskEffect.None -> {}
            XrayMaskEffect.Dropped -> ParseDiag.warn(field, vtr(R.string.validation_xray_mask_dropped), type)
            XrayMaskEffect.Needed -> {
                ParseDiag.error(field, vtr(R.string.validation_xray_mask_needed), type)
                usable = false
            }
            XrayMaskEffect.Unknown -> {
                ParseDiag.error(field, vtr(R.string.validation_xray_mask_unknown), type)
                usable = false
            }
        }
    }

    // Go's encoding/json matches quicParams in any letter case.
    if (layer == XrayOnlyLinkLayer.Quic && "quicParams" !in handled) {
        val quicParams = finalmask.sortedKeys().any { it.equals("quicParams", ignoreCase = true) && finalmask[it] !== JsonNull }
        if (quicParams) ParseDiag.warn("$key.quicParams", vtr(R.string.validation_xray_quic_params_dropped))
    }

    if ("vcn" !in handled) {
        val names = QtStrings.trimmed(query.valueFully("vcn"))
        if (names.isNotEmpty()) ParseDiag.warn("vcn", vtr(R.string.validation_xray_vcn_ignored), names)
    }
    return XrayOnlyLinkResult(usable, finalmask)
}
