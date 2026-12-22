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
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.link.LinkBuilder
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.link.LinkQuery
import io.nekohasekai.sagernet.outbound.link.ParsedLink
import io.nekohasekai.sagernet.outbound.link.XrayOnlyLinkLayer
import io.nekohasekai.sagernet.outbound.link.reportXrayOnlyLinkKeys
import io.nekohasekai.sagernet.validation.Empty
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Rule
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.acceptOptional
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.jsonStringList
import io.nekohasekai.sagernet.validation.vtr

private const val WIREGUARD_INT_MAX = 2147483647L
private const val WIREGUARD_UINT32_MAX = 4294967295L

/** Cloudflare's WARP peer, the same for every account, and the endpoint Throne's registration falls back to. */
private const val WIREGUARD_WARP_PEER_KEY = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="
private const val WIREGUARD_WARP_ENDPOINT = "engage.cloudflareclient.com"
private const val WIREGUARD_WARP_PORT = 2408

/** The AmneziaWG settings by their link and JSON names. */
private val WIREGUARD_AMNEZIA_KEYS = listOf(
    "jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5",
    "header_protection_key", "content_padding_addition", "rekey_after_time", "rekey_timeout",
    "reject_after_time", "keepalive_timeout", "max_handshake_attempts", "random_trailers", "disable_cookies",
)

private val WIREGUARD_COUNTER_TAG = Regex("<\\s*c\\s*>", RegexOption.IGNORE_CASE)
private val WIREGUARD_OBFS_NUMBERS = Regex("^\\d+(,\\d+){0,8}$")
private val WIREGUARD_OBFS_LISTED = listOf("jc", "jmin", "jmax", "s1", "s2", "h1", "h2", "h3", "h4")

/** Hiddify's noise presets that mimic a protocol, which junk packets do not. */
private val WIREGUARD_NOISE_MIMICS = listOf("quic", "dns", "dns-google", "dns-cloudflare", "dns-www-cloudflare", "quic-mimic", "sip", "stun")

/** Without a diagnostics scope (DB loads, clones) a parse keeps every value as it always did. */
private fun wireguardKeep(field: String, value: String, rule: Rule): Boolean =
    !ParseDiag.active() || acceptOptional(field, rule(value), value)

/** S1-S4 must match the server's, so a bad one refuses the profile; Jc, Jmin and Jmax only shape what this side sends. */
private fun wireguardAmneziaInt(field: String, value: String, max: Long, mustMatchServer: Boolean): Int {
    val message = Validation.int(value, 0, max)
    if (message.isEmpty()) return QtStrings.toInt(QtStrings.trimmed(value))
    if (mustMatchServer) ParseDiag.error(field, message, value) else acceptOptional(field, message, value)
    return 0
}

/** Call after fixAddress(): what is left without a valid prefix the core cannot decode. */
private fun wireguardDropBadAddresses(addresses: MutableList<String>): MutableList<String> {
    if (!ParseDiag.active()) return addresses
    return addresses.filterTo(ArrayList()) { acceptOptional("address", Validation.cidr(it), it) }
}

/** wireguardFullTunnel (wireguard.cpp): full tunnels also come as halves (0.0.0.0/1 + 128.0.0.0/1) or as "everything but the LAN" lists. */
private fun wireguardFullTunnel(allowedIps: List<String>): Boolean {
    var v4 = 0.0
    var v6 = 0.0
    for (cidr in allowedIps) {
        val (network, prefix) = VpnFileImport.parseSubnet(cidr) ?: continue
        if (network.contains(':')) v6 += Math.scalb(1.0, -prefix) else v4 += Math.scalb(1.0, -prefix)
    }
    return v4 >= 0.5 || v6 >= 0.5
}

/** Go decodes a JSON string into []uint8 as base64. */
private fun wireguardReservedBase64(text: String, bytes: MutableList<Int>): Boolean {
    if (Validation.base64Key(text, 3).isNotEmpty()) return false
    bytes.clear()
    Base64Strict.decodeLenient(text).mapTo(bytes) { it.toInt() and 0xFF }
    return true
}

private fun wireguardNumberList(text: String): Boolean =
    text.all { it in '0'..'9' || it == ',' || it == '-' || it == ';' || it == '[' || it == ']' || QtStrings.isSpace(it) }

/** The core needs all three bytes, so a partial list is dropped rather than kept; WARP generators also write base64. */
private fun wireguardReadReserved(field: String, raw: String, bytes: MutableList<Int>) {
    val message = WireGuardChecks.wireguardReserved(raw, bytes)
    if (message.isNotEmpty() && (wireguardNumberList(raw) || !wireguardReservedBase64(raw, bytes))) acceptOptional(field, message, raw)
}

private fun wireguardSplitTunnelWarn(field: String, allowedIps: List<String>) {
    if (allowedIps.isEmpty() || wireguardFullTunnel(allowedIps)) return
    ParseDiag.warn(field, vtr(R.string.validation_wg_allowed_ips_ignored), allowedIps.joinToString(", "))
}

/** wireguardJsonRange: a number, "n" or "lo-hi", or sing-box-extended's {"from": lo, "to": hi}. */
private fun wireguardJsonRange(value: Any?): String = when (value) {
    is String -> QtStrings.trimmed(value)
    is Long, is Double -> JsonValues.variantToString(value)
    is JsonObject -> {
        val from = JsonValues.variantToString(value["from"])
        val to = JsonValues.variantToString(value["to"])
        if (from == to) from else "$from-$to"
    }
    else -> ""
}

/** Hiddify's sing-box writes the header protection key as 64 hex digits; the core takes base64. */
private fun wireguardHeaderKey(key: String): String {
    if (key.length != 64 || Validation.hex(key, 64, 64).isNotEmpty()) return key
    return Base64Strict.encode(ByteArray(32) { key.substring(2 * it, 2 * it + 2).toInt(16).toByte() })
}

/**
 * wireguardObfsParam: Karing and Shadowrocket links carry the AmneziaWG settings in obfs=amneziawg&obfsParam=, a JSON
 * object or Shadowrocket's Jc,Jmin,Jmax,S1,S2,H1,H2,H3,H4. Returns the query with them added, or null to refuse the link.
 */
private fun wireguardObfsParam(query: LinkQuery): LinkQuery? {
    var obfs = ""
    var paramKey = ""
    for ((key, value) in query.items) {
        val name = LinkCodec.decodeComponent(key)
        if (name.equals("obfs", ignoreCase = true)) obfs = QtStrings.trimmed(LinkCodec.decodeComponent(value))
        else if (paramKey.isEmpty() && name.equals("obfsParam", ignoreCase = true)) paramKey = key
    }
    if (obfs.isNotEmpty() && !obfs.equals("amneziawg", ignoreCase = true) && !obfs.equals("none", ignoreCase = true)) {
        ParseDiag.warn("obfs", vtr(R.string.validation_wg_obfs_unknown), obfs)
    }
    if (paramKey.isEmpty()) return query
    val items = ArrayList(query.items)
    fun has(name: String) = items.any { it.first == name }
    val values = query.valueDecodings(paramKey, false).firstNotNullOfOrNull { JsonInput.parseObjectOrNull(it) }
    if (values == null) {
        val list = query.valueFully(paramKey).replace(" ", "")
        if (list.isEmpty()) return query
        if (!WIREGUARD_OBFS_NUMBERS.matches(list)) {
            ParseDiag.error(paramKey, vtr(R.string.validation_wg_obfs_param))
            return null
        }
        // A 0 in the list leaves that setting unset.
        for ((i, item) in list.split(',').withIndex()) {
            if (item.any { it != '0' } && !has(WIREGUARD_OBFS_LISTED[i])) items.add(WIREGUARD_OBFS_LISTED[i] to item)
        }
        return LinkQuery(items)
    }
    for (key in values.sortedKeys()) {
        val folded = key.lowercase().replace("_", "").replace("-", "")
        val name = WIREGUARD_AMNEZIA_KEYS.firstOrNull { it.replace("_", "") == folded }
        if (name == null) {
            ParseDiag.warn("$paramKey.$key", vtr(R.string.validation_wg_unknown_setting))
            continue
        }
        if (has(name)) continue
        val value = values[key]
        val text = if (value is Boolean) (if (value) "true" else "false") else wireguardJsonRange(value)
        items.add(name to text.replace("%", "%25"))
    }
    return LinkQuery(items)
}

/** wireguardWarpPeer: warp:// leaves the peer to WARP, its fixed key and the default endpoint when the host is a word such as auto. */
private fun wireguardWarpPeer(peer: WireGuardPeer, url: ParsedLink) {
    if (peer.public_key.isEmpty()) peer.public_key = WIREGUARD_WARP_PEER_KEY
    if (url.port < 0) peer.port = WIREGUARD_WARP_PORT
    if (Hosts.isIpAddress(peer.address) || peer.address.contains('.')) return
    // Hiddify scans for a working endpoint on these.
    if (peer.address.lowercase() in listOf("auto", "auto4", "auto6", "random")) {
        ParseDiag.warn("server", vtr(R.string.validation_wg_warp_endpoint, WIREGUARD_WARP_ENDPOINT, WIREGUARD_WARP_PORT.toString()), peer.address)
    }
    peer.address = WIREGUARD_WARP_ENDPOINT
    peer.port = WIREGUARD_WARP_PORT
}

/** As in Peer::ParseFromJson, a value that is not exactly three bytes is dropped; [text] is [ClashProxy.reserved]. */
private fun wireguardClashReserved(text: String, bytes: MutableList<Int>) {
    if (text.isEmpty()) return
    val message = WireGuardChecks.wireguardReserved(text, bytes)
    if (message.isNotEmpty()) acceptOptional("reserved", message, text)
}

/** A peer's allowed IPs, a string or a list of them; mihomo folds '_' into '-' when matching keys. */
private fun wireguardClashAllowedIps(peer: ClashProxy): List<String> {
    val key = peer.keyOf("allowed-ips") ?: return emptyList()
    val node = peer.node
    return when {
        node.isString(key) -> listOf(node.string(key))
        node.isArray(key) -> node.array(key).filterIsInstance<String>()
        else -> emptyList()
    }
}

/** GFW-knocker Xray sends no noise for "none" or for a custom header that is not hex. */
private fun wireguardNoiseOn(wnoise: String): Boolean {
    if (wnoise.isEmpty() || wnoise == "none") return false
    if (wnoise in listOf("quic", "quicv1", "quicinit", "random")) return true
    return Validation.hex(wnoise.take(100), 0, 0, evenLength = false, empty = Empty.Required).isEmpty()
}

/** GFW-knocker Xray's "n" or "lo-hi" in either order, capped as it caps them; anything else is its default. */
private fun wireguardNoiseRange(text: String, defaultLow: Long, defaultHigh: Long, cap: Long): Pair<Int, Int> {
    var low = defaultLow
    var high = defaultHigh
    val parts = text.split('-')
    if (parts.size <= 2) {
        val from = Validation.toInt(parts.first())
        val to = Validation.toInt(parts.last())
        if (from != null && to != null && from >= 0 && to >= 0) {
            low = from
            high = to
        }
    }
    return minOf(low, high, cap).toInt() to minOf(maxOf(low, high), cap).toInt()
}

/** The Checks of wireguard.h, shared by the WireGuard editors (field text) and [WireGuard.validate] (profile fields). */
object WireGuardChecks {

    /** S1-S4 caps of wireguard-go (device/uapi.go): each padded handshake message stays within 1700 bytes. */
    @JvmField
    val AMNEZIA_PADDING_MAX: List<Long> = listOf(1544L, 1600L, 1628L, 1660L)

    private val RESERVED_SEPARATORS = Regex("[\\s,;-]+")

    /** Three bytes separated by ',', '-', ';' or spaces, optionally in brackets; [bytes] receives them, or is cleared. */
    @JvmStatic
    @JvmOverloads
    fun wireguardReserved(text: String, bytes: MutableList<Int>? = null): String {
        bytes?.clear()
        var t = QtStrings.trimmed(text)
        if (t.startsWith('[') && t.endsWith(']')) t = QtStrings.trimmed(t.substring(1, t.length - 1))
        if (t.isEmpty()) return ""
        val values = ArrayList<Int>()
        for (part in t.split(RESERVED_SEPARATORS).filter { it.isNotEmpty() }) {
            val value = Validation.toInt(part)
            if (value == null || value < 0 || value > 255) {
                values.clear()
                break
            }
            values.add(value.toInt())
        }
        if (values.size != 3) return vtr(R.string.validation_wg_reserved)
        bytes?.addAll(values)
        return ""
    }

    /** Seconds, or an AmneziaWG range such as 22-30. */
    @JvmStatic
    fun wireguardKeepalive(text: String): String = Validation.intOrRange(text, 0, WIREGUARD_INT_MAX)

    /** wireguard-go UintRange: n or lo-hi, both uint32. */
    @JvmStatic
    fun amneziaRange(text: String): String = Validation.intOrRange(text, 0, WIREGUARD_UINT32_MAX)

    /** H1-H4 in order; unset ones are 1, 2, 3 and 4 in wireguard-go. Silent while one of them is not a range. */
    @JvmStatic
    fun amneziaHeaders(headers: List<String>): String {
        val ranges = ArrayList<Pair<Long, Long>>()
        for (i in 0 until 4) {
            val text = QtStrings.trimmed(headers.getOrElse(i) { "" })
            if (text.isEmpty()) {
                ranges.add(Pair(i + 1L, i + 1L))
                continue
            }
            if (amneziaRange(text).isNotEmpty()) return ""
            val dash = text.indexOf('-')
            val lo = Validation.toInt(if (dash < 0) text else text.substring(0, dash)) ?: return ""
            val hi = if (dash < 0) lo else Validation.toInt(text.substring(dash + 1)) ?: return ""
            ranges.add(Pair(lo, hi))
        }
        for (i in ranges.indices) {
            for (j in i + 1 until ranges.size) {
                if (ranges[i].first <= ranges[j].second && ranges[j].first <= ranges[i].second) {
                    return vtr(R.string.validation_wg_headers_overlap, (i + 1).toString(), (j + 1).toString())
                }
            }
        }
        return ""
    }

    @JvmStatic
    fun amneziaHeaderProtection(key: String, paddings: List<Long>): String {
        if (QtStrings.trimmed(key).isEmpty()) return ""
        for ((i, padding) in paddings.withIndex()) {
            if (padding < 12) return vtr(R.string.validation_wg_header_protection_padding, (i + 1).toString(), padding.toString())
        }
        return ""
    }

    @JvmStatic
    fun amneziaJunkSizes(jmin: Long, jmax: Long): String = if (jmin <= jmax) "" else vtr(R.string.validation_wg_junk_sizes)

    /** wireguard-go newObfChain: <b 0xHEX>, <r N>, <rc N>, <rd N>, <dz N>, <t>, <d>, <ds>; text outside tags is ignored. */
    @JvmStatic
    fun amneziaSignature(spec: String): String {
        // The core hands each value over as one UAPI line, so a line break splits it.
        if (spec.contains('\n') || spec.contains('\r')) return vtr(R.string.validation_wg_signature_line_break)
        var start = spec.indexOf('<')
        while (start >= 0) {
            val end = spec.indexOf('>', start)
            if (end < 0) return vtr(R.string.validation_wg_signature_unclosed)
            val parts = words(spec.substring(start + 1, end))
            start = spec.indexOf('<', end + 1)
            if (parts.isEmpty()) return vtr(R.string.validation_wg_signature_empty)
            val tag = parts[0]
            val argument = parts.getOrElse(1) { "" }
            when (tag) {
                "b" -> {
                    val hex = if (argument.startsWith("0x")) argument.substring(2) else argument
                    if (hex.isEmpty() || Validation.hex(hex, 0, 0).isNotEmpty()) return vtr(R.string.validation_wg_signature_hex)
                }

                "r", "rc", "rd", "dz" -> {
                    val length = Validation.toInt(if (argument.startsWith('+')) argument.substring(1) else argument)
                    if (length == null || length < 0) return vtr(R.string.validation_wg_signature_length, tag)
                }

                "t", "d", "ds" -> {}
                else -> return vtr(R.string.validation_wg_signature_unknown, tag)
            }
        }
        return ""
    }

    /** QString::simplified().split(' ', Qt::SkipEmptyParts). */
    private fun words(text: String): List<String> {
        val words = ArrayList<String>()
        val word = StringBuilder()
        for (c in text) {
            if (!QtStrings.isSpace(c)) {
                word.append(c)
                continue
            }
            if (word.isNotEmpty()) words.add(word.toString())
            word.setLength(0)
        }
        if (word.isNotEmpty()) words.add(word.toString())
        return words
    }
}

/** Peer (wireguard.h, wireguard.cpp): the single peer of a wireguard endpoint. */
class WireGuardPeer {
    @JvmField var address: String = ""
    @JvmField var port: Int = 0
    @JvmField var public_key: String = ""
    @JvmField var pre_shared_key: String = ""
    @JvmField var reserved: MutableList<Int> = ArrayList()

    /** Seconds, or an AmneziaWG 3.0 range such as "22-30". */
    @JvmField var persistent_keepalive: String = ""

    fun parseFromLink(link: String): Boolean = parseFromLink(LinkParser.parse(link))

    /** Peer::ParseFromLink; values are FullyDecoded because PrettyDecoded keeps %2F/%2B/%2C and corrupts base64 keys. */
    fun parseFromLink(url: ParsedLink): Boolean {
        if (!url.isValid) return false
        val q = url.query
        address = url.host
        port = url.port(51820)
        // Hiddify writes peer_pk; its parser also reads peerpk, peerpublickey, pub and peerpub. Karing and Shadowrocket write publicKey.
        for (key in PUBLIC_KEY_KEYS) {
            if (!q.has(key)) continue
            public_key = QtStrings.trimmed(q.valueFully(key))
            break
        }
        for (key in PRE_SHARED_KEY_KEYS) {
            if (!q.has(key)) continue
            pre_shared_key = QtStrings.trimmed(q.valueFully(key))
            break
        }
        if (q.has("reserved")) wireguardReadReserved("reserved", q.valueFully("reserved"), reserved)
        for (key in KEEPALIVE_KEYS) {
            if (!q.has(key)) continue
            val value = QtStrings.trimmed(q.valueFully(key))
            if (wireguardKeep(key, value) { WireGuardChecks.wireguardKeepalive(it) }) persistent_keepalive = value
            break
        }
        return true
    }

    /** Peer::ParseFromJson: the keepalive accepts a number or a range string, reserved a base64 string or a byte list. */
    fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty()) return false
        if (obj.contains("address")) address = obj.string("address")
        if (obj.contains("port")) port = obj.int("port")
        if (obj.contains("public_key")) public_key = QtStrings.trimmed(obj.string("public_key"))
        if (obj.contains("pre_shared_key")) pre_shared_key = QtStrings.trimmed(obj.string("pre_shared_key"))
        // Hiddify's awg endpoint spells it this way.
        else if (obj.contains("preshared_key")) pre_shared_key = QtStrings.trimmed(obj.string("preshared_key"))
        if (obj.contains("reserved")) {
            val value = obj["reserved"]
            var text = ""
            if (value is String) {
                text = value
                wireguardReservedBase64(text, reserved)
            } else {
                reserved = obj.array("reserved").mapTo(ArrayList()) { JsonValues.toInt(it) }
            }
            if (ParseDiag.active() && (reserved.isNotEmpty() || text.isNotEmpty())) {
                val bytes = if (reserved.isNotEmpty()) reserved.joinToString(",") else text
                val message = WireGuardChecks.wireguardReserved(bytes, reserved)
                if (message.isNotEmpty()) acceptOptional("reserved", message, bytes)
            }
        }
        if (obj.contains("persistent_keepalive_interval")) {
            val text = if (obj.isString("persistent_keepalive_interval")) obj.string("persistent_keepalive_interval")
            else obj.int("persistent_keepalive_interval").toString()
            if (wireguardKeep("persistent_keepalive_interval", text) { WireGuardChecks.wireguardKeepalive(it) }) {
                persistent_keepalive = text
            }
        }
        return true
    }

    /** Peer::ExportToLink. */
    fun exportToLink(): List<Pair<String, String>> {
        val q = ArrayList<Pair<String, String>>()
        if (public_key.isNotEmpty()) q.add("public_key" to public_key)
        if (pre_shared_key.isNotEmpty()) q.add("pre_shared_key" to pre_shared_key)
        if (reserved.isNotEmpty()) q.add("reserved" to reserved.joinToString("-"))
        if (persistent_keepalive.isNotEmpty()) q.add("persistent_keepalive_interval" to persistent_keepalive)
        return q
    }

    /** Peer::ExportToJson. */
    fun exportToJson(): JsonObject {
        val obj = JsonObject()
        if (address.isNotEmpty()) obj["address"] = address
        if (port > 0) obj["port"] = port
        if (public_key.isNotEmpty()) obj["public_key"] = public_key
        if (pre_shared_key.isNotEmpty()) obj["pre_shared_key"] = pre_shared_key
        if (reserved.isNotEmpty()) obj["reserved"] = reservedArray()
        writeKeepalive(obj)
        return obj
    }

    /** Peer::Build: ExportToJson plus the catch-all allowed_ips. */
    fun build(ctx: BuildContext): JsonObject {
        val obj = exportToJson()
        obj["allowed_ips"] = JsonValues.stringArray(listOf("0.0.0.0/0", "::/0"))
        return obj
    }

    private fun reservedArray(): JsonArray {
        val arr = JsonArray()
        for (value in reserved) arr.add(value)
        return arr
    }

    // Peer::WriteKeepalive: a range must be a string and a plain interval a number; anything else makes the core
    // refuse to start, so a value that is neither is dropped.
    private fun writeKeepalive(obj: JsonObject) {
        if (persistent_keepalive.isEmpty()) return
        val seconds = QtStrings.toIntOrNull(persistent_keepalive)
        if (seconds != null) {
            if (seconds > 0) obj["persistent_keepalive_interval"] = seconds
            return
        }
        if (KEEPALIVE_RANGE.containsMatchIn(persistent_keepalive)) obj["persistent_keepalive_interval"] = persistent_keepalive
    }

    companion object {
        private val KEEPALIVE_RANGE = Regex("^\\d+-\\d+$")
        private val KEEPALIVE_KEYS = listOf("persistent_keepalive_interval", "persistent_keepalive", "keepalive")
        private val PUBLIC_KEY_KEYS = listOf("public_key", "publickey", "publicKey", "peer_public_key", "peer_pk", "peerpk", "peerpublickey", "pub", "peerpub")
        private val PRE_SHARED_KEY_KEYS = listOf("pre_shared_key", "preshared_key", "presharedkey", "presharedKey", "psk")
    }
}

/**
 * wireguard / AmneziaWG (include/configs/outbounds/wireguard.h, src/configs/outbounds/wireguard.cpp): a sing-box
 * endpoint. The server address and port live in [peer]; the base `server`/`serverPort` are only what the last link
 * parse left there, exactly as on the desktop, so callers use [getAddress]/[getPort].
 */
class WireGuard : Outbound("wireguard") {
    @JvmField var private_key: String = ""
    @JvmField var peer: WireGuardPeer = WireGuardPeer()
    @JvmField var address: MutableList<String> = ArrayList()
    @JvmField var mtu: Int = 1420
    @JvmField var system: Boolean = false
    @JvmField var worker_count: Int = 0
    @JvmField var udp_timeout: String = ""

    /** AmneziaWG: jc/jmin/jmax and s1-s4 are integers; h1-h4 (magic headers) and i1-i5 (signature packets) are strings. */
    @JvmField var enable_amnezia: Boolean = false
    @JvmField var jc: Int = 0
    @JvmField var jmin: Int = 0
    @JvmField var jmax: Int = 0
    @JvmField var s1: Int = 0
    @JvmField var s2: Int = 0
    @JvmField var s3: Int = 0
    @JvmField var s4: Int = 0
    @JvmField var h1: String = ""
    @JvmField var h2: String = ""
    @JvmField var h3: String = ""
    @JvmField var h4: String = ""
    @JvmField var i1: String = ""
    @JvmField var i2: String = ""
    @JvmField var i3: String = ""
    @JvmField var i4: String = ""
    @JvmField var i5: String = ""

    /** AmneziaWG 3.0: header_protection_key is a base64 32-byte key; the rest are ranges ("30" or "22-30"). */
    @JvmField var header_protection_key: String = ""
    @JvmField var content_padding_addition: String = ""
    @JvmField var rekey_after_time: String = ""
    @JvmField var rekey_timeout: String = ""
    @JvmField var reject_after_time: String = ""
    @JvmField var keepalive_timeout: String = ""
    @JvmField var max_handshake_attempts: String = ""

    /** AmneziaWG 3.1 */
    @JvmField var random_trailers: Boolean = false
    @JvmField var disable_cookies: Boolean = false

    /**
     * wireguard::ParseFromLink: wg-quick / AmneziaWG INI text, or a wg:// / wireguard:// / awg:// / amneziawg:// /
     * warp:// URL. Only warp:// is told apart; awg:// alone does not enable AmneziaWG, only its parameters do.
     */
    override fun parseFromLink(link: String): Boolean {
        // wg(8) matches section names case-insensitively.
        if (link.contains("[Interface]", ignoreCase = true) && link.contains("[Peer]", ignoreCase = true)) return parseIni(link)

        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        // Hiddify's warp:// names an endpoint and noise; its user info is a device id or a license, never a key.
        val warp = url.scheme.equals("warp", ignoreCase = true)
        val q = wireguardObfsParam(url.query) ?: return false
        val masksOk = reportXrayOnlyLinkKeys(q, XrayOnlyLinkLayer.Udp).usable
        super.parseFromLink(url)

        when {
            q.has("private_key") -> private_key = QtStrings.trimmed(q.valueFully("private_key"))
            q.has("privatekey") -> private_key = QtStrings.trimmed(q.valueFully("privatekey"))
            q.has("privateKey") -> private_key = QtStrings.trimmed(q.valueFully("privateKey"))
            q.has("pk") -> private_key = QtStrings.trimmed(q.valueFully("pk"))
            !warp && url.userName.isNotEmpty() -> private_key = QtStrings.trimmed(url.userName)
        }
        if (warp && private_key.isEmpty()) {
            ParseDiag.error("private_key", vtr(R.string.validation_wg_warp_no_key))
            return false
        }

        peer.parseFromLink(url)
        if (warp) wireguardWarpPeer(peer, url)
        server = peer.address
        serverPort = peer.port

        when {
            q.has("local_address") -> address = QtStrings.splitSkipEmpty(q.valueFully("local_address").replace(" ", "").replace('-', ','), ",")
            q.has("address") -> address = QtStrings.splitSkipEmpty(q.valueFully("address").replace(" ", ""), ",")
            q.has("ip") -> address = QtStrings.splitSkipEmpty(q.valueFully("ip").replace(" ", ""), ",")
            q.has("localaddress") -> address = QtStrings.splitSkipEmpty(q.valueFully("localaddress").replace(" ", ""), ",")
        }
        // WARP gives every device this IPv4 address, and its tunnel 1280 bytes.
        if (warp && address.isEmpty()) address.add("172.16.0.2/32")
        if (warp) mtu = 1280

        if (q.has("mtu")) {
            val value = QtStrings.trimmed(q.valueFully("mtu"))
            if (wireguardKeep("mtu", value, Validation.Rules.int(0, WIREGUARD_INT_MAX))) mtu = QtStrings.toInt(value)
        }
        if (q.has("workers")) {
            val value = QtStrings.trimmed(q.valueFully("workers"))
            if (wireguardKeep("workers", value, Validation.Rules.int(0, WIREGUARD_INT_MAX))) worker_count = QtStrings.toInt(value)
        }
        if (q.has("use_system_interface")) system = q.valueFully("use_system_interface") == "true"
        if (q.has("udp_timeout")) {
            val value = QtStrings.trimmed(q.valueFully("udp_timeout"))
            if (wireguardKeep("udp_timeout", value, Validation.Rules.duration())) udp_timeout = value
        }

        if (q.valueFully("enable_amnezia") == "true") enable_amnezia = true
        fun intKey(key: String, max: Long, mustMatchServer: Boolean, set: (Int) -> Unit) {
            if (!q.has(key)) return
            set(wireguardAmneziaInt(key, q.valueFully(key), max, mustMatchServer))
            enable_amnezia = true
        }
        fun strKey(key: String, set: (String) -> Unit): Boolean {
            if (!q.has(key)) return false
            set(q.valueFully(key))
            enable_amnezia = true
            return true
        }
        intKey("jc", WIREGUARD_INT_MAX, false) { jc = it }
        intKey("jmin", WIREGUARD_INT_MAX, false) { jmin = it }
        intKey("jmax", WIREGUARD_INT_MAX, false) { jmax = it }
        intKey("s1", WireGuardChecks.AMNEZIA_PADDING_MAX[0], true) { s1 = it }
        intKey("s2", WireGuardChecks.AMNEZIA_PADDING_MAX[1], true) { s2 = it }
        intKey("s3", WireGuardChecks.AMNEZIA_PADDING_MAX[2], true) { s3 = it }
        intKey("s4", WireGuardChecks.AMNEZIA_PADDING_MAX[3], true) { s4 = it }
        strKey("h1") { h1 = QtStrings.trimmed(it) }
        strKey("h2") { h2 = QtStrings.trimmed(it) }
        strKey("h3") { h3 = QtStrings.trimmed(it) }
        strKey("h4") { h4 = QtStrings.trimmed(it) }
        // Form encoders write the space inside <b 0x...> as '+', which no tag uses itself.
        strKey("i1") { i1 = it.replace('+', ' ') }
        strKey("i2") { i2 = it.replace('+', ' ') }
        strKey("i3") { i3 = it.replace('+', ' ') }
        strKey("i4") { i4 = it.replace('+', ' ') }
        strKey("i5") { i5 = it.replace('+', ' ') }
        // Panels' amneziawg:// links spell these without underscores, as the INI keys are.
        fun aliasKey(key: String, set: (String) -> Unit) {
            strKey(if (q.has(key)) key else key.replace("_", ""), set)
        }
        aliasKey("header_protection_key") { header_protection_key = QtStrings.trimmed(it) }
        aliasKey("content_padding_addition") { content_padding_addition = QtStrings.trimmed(it) }
        aliasKey("rekey_after_time") { rekey_after_time = QtStrings.trimmed(it) }
        aliasKey("rekey_timeout") { rekey_timeout = QtStrings.trimmed(it) }
        aliasKey("reject_after_time") { reject_after_time = QtStrings.trimmed(it) }
        aliasKey("keepalive_timeout") { keepalive_timeout = QtStrings.trimmed(it) }
        aliasKey("max_handshake_attempts") { max_handshake_attempts = QtStrings.trimmed(it) }
        aliasKey("random_trailers") { random_trailers = parseAmneziaBool(it) }
        aliasKey("disable_cookies") { disable_cookies = parseAmneziaBool(it) }

        fixAddress()
        address = wireguardDropBadAddresses(address)
        header_protection_key = wireguardHeaderKey(header_protection_key)
        val allowedIps = ArrayList<String>()
        for ((key, value) in q.items) {
            if (LinkCodec.decodeComponent(key).lowercase().replace("_", "") != "allowedips") continue
            allowedIps.addAll(QtStrings.splitSkipEmpty(LinkCodec.decodeComponent(value).replace(" ", ""), ","))
        }
        wireguardSplitTunnelWarn("allowed_ips", allowedIps)
        val explicitJunk = q.has("jc") || q.has("jmin") || q.has("jmax")
        xrayNoise(QtStrings.trimmed(q.valueFully("wnoise")), q.valueFully("wnoisecount"), q.valueFully("wpayloadsize"), explicitJunk)
        if (q.has("ifp") || q.has("ifpm") || q.has("ifpp")) {
            hiddifyNoise(
                "ifpm", "ifpp", q.valueFully("ifp"), q.valueFully("ifps"), q.valueFully("ifpm"),
                QtStrings.splitSkipEmpty(q.valueFully("ifpp"), ","),
            )
        }
        if (enable_amnezia) counterTags("")

        return masksOk && !(private_key.isEmpty() || peer.public_key.isEmpty() || server.isEmpty())
    }

    private fun signatures(): MutableList<String> = mutableListOf(i1, i2, i3, i4, i5)

    private fun setSignatures(list: List<String>) {
        i1 = list[0]
        i2 = list[1]
        i3 = list[2]
        i4 = list[3]
        i5 = list[4]
    }

    /** wireguardCounterTags: AmneziaWG 1.5's <c> packet counter is unknown to wireguard-go; I-packets are decoys the server never reads. */
    private fun counterTags(prefix: String) {
        if (!ParseDiag.active()) return
        val list = signatures()
        for (i in list.indices) {
            if (!WIREGUARD_COUNTER_TAG.containsMatchIn(list[i])) continue
            list[i] = list[i].replace(WIREGUARD_COUNTER_TAG, "<r 4>")
            ParseDiag.warn("${prefix}i${i + 1}", vtr(R.string.validation_wg_counter_tag))
        }
        setSignatures(list)
    }

    /** wireguardXrayNoise: GFW-knocker Xray noise datagrams precede each handshake, as AmneziaWG junk packets do; explicit junk settings win. */
    private fun xrayNoise(wnoise: String, count: String, size: String, explicitJunk: Boolean) {
        if (!wireguardNoiseOn(wnoise)) return
        val packets = wireguardNoiseRange(count, 1, 2, 50).second
        if (packets <= 0) return
        if (wnoise == "quicinit") dial.quic_opener = true
        if (explicitJunk) return
        val (low, high) = wireguardNoiseRange(size, 5, 10, 100)
        jmin = low
        jmax = high
        jc = packets
        enable_amnezia = true
    }

    /** wireguardHiddifyNoise: Hiddify's fake packets; templates in the I1-I5 syntax become I-packets, and a count with sizes becomes junk. */
    private fun hiddifyNoise(modeField: String, packetsField: String, countText: String, sizeText: String, mode: String, packets: List<String>) {
        var count = countText
        var size = sizeText
        // Its random preset is Xray's noise; the other presets mimic a protocol, which junk does not. Any other mode is plain junk.
        val preset = QtStrings.trimmed(mode).lowercase()
        if (preset == "random" || preset == "xray-random") {
            if (QtStrings.trimmed(count).isEmpty()) count = "5"
            if (QtStrings.trimmed(size).isEmpty()) size = "5-10"
        } else if (preset in WIREGUARD_NOISE_MIMICS) {
            ParseDiag.warn(modeField, vtr(R.string.validation_wg_noise_mode), mode)
        }

        val list = signatures()
        val free = list.indices.filterTo(ArrayList()) { list[it].isEmpty() }
        var overflow = false
        for (packet in packets) {
            val text = QtStrings.trimmed(packet)
            // A <c> counter is rewritten later; a packet the core cannot build is a decoy the server does without.
            if (text.isEmpty() ||
                !acceptOptional(packetsField, WireGuardChecks.amneziaSignature(text.replace(WIREGUARD_COUNTER_TAG, "<r 4>")), text)
            ) continue
            if (free.isEmpty()) {
                overflow = true
                continue
            }
            list[free.removeAt(0)] = text
            enable_amnezia = true
        }
        setSignatures(list)
        if (overflow) ParseDiag.warn(packetsField, vtr(R.string.validation_wg_noise_packets))

        // Without both a count and a size, Hiddify sends no junk either.
        val junk = wireguardNoiseRange(count, 0, 0, 50).second
        val sizes = wireguardNoiseRange(size, 0, 0, 1280)
        if (junk <= 0 || sizes.second <= 0 || jc > 0 || jmin > 0 || jmax > 0) return
        jmin = sizes.first
        jmax = sizes.second
        jc = junk
        enable_amnezia = true
    }

    // The INI half of wireguard::ParseFromLink: keys are matched lower-cased and reported as written; no base parse,
    // so the name and dial fields stay untouched.
    private fun parseIni(text: String): Boolean {
        val peers = ArrayList<IniPeer>()
        var peerSections = 0
        // Peer keys written before the first [Peer] belong to it.
        fun current(): IniPeer {
            if (peers.isEmpty()) peers.add(IniPeer())
            return peers.last()
        }
        var mtuSet = false
        for (line in QtStrings.split(text, "\n")) {
            // wg and wg-quick cut every line at '#'; keys and signature tags never contain one.
            val comment = line.indexOf('#')
            val trimmed = QtStrings.trimmed(if (comment < 0) line else line.substring(0, comment))
            if (trimmed.isEmpty() || trimmed.startsWith(';')) continue
            if (trimmed.equals("[Peer]", ignoreCase = true)) {
                if (peerSections++ > 0 || peers.isEmpty()) peers.add(IniPeer())
                continue
            }
            if (trimmed.equals("[Interface]", ignoreCase = true)) continue
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx < 0) continue
            val rawKey = QtStrings.trimmed(trimmed.substring(0, eqIdx))
            val key = rawKey.lowercase()
            val value = QtStrings.trimmed(trimmed.substring(eqIdx + 1))
            when (key) {
                "privatekey" -> private_key = value
                // wg-quick allows the key to repeat, e.g. one line per address family.
                "address" -> address.addAll(QtStrings.splitSkipEmpty(value.replace(" ", ""), ","))
                "mtu" -> if (wireguardKeep(rawKey, value, Validation.Rules.int(0, WIREGUARD_INT_MAX))) {
                    mtu = QtStrings.toInt(value)
                    mtuSet = true
                }
                "publickey" -> current().peer.public_key = value
                "presharedkey", "preshared_key", "psk" -> current().peer.pre_shared_key = value
                "persistentkeepalive", "persistent_keepalive" ->
                    if (wireguardKeep(rawKey, value) { WireGuardChecks.wireguardKeepalive(it) }) current().peer.persistent_keepalive = value
                "endpoint" -> {
                    val lastColon = value.lastIndexOf(':')
                    if (lastColon != -1) {
                        var host = QtStrings.trimmed(value.substring(0, lastColon))
                        if (host.startsWith('[') && host.endsWith(']')) {
                            host = if (host.length >= 2) host.substring(1, host.length - 1) else ""
                        }
                        val portText = QtStrings.trimmed(value.substring(lastColon + 1))
                        val message = Validation.port(portText)
                        if (message.isNotEmpty()) ParseDiag.error(rawKey, message, value)
                        val port = QtStrings.toInt(portText)
                        val endpointPeer = current().peer
                        // Go's resolver does no IDNA mapping.
                        endpointPeer.address = Hosts.toAceHost(host)
                        endpointPeer.port = if (port > 0) port else 51820
                    }
                }
                // Not wg-quick's, but WARP generators write the client id here.
                "reserved" -> wireguardReadReserved(rawKey, value, current().peer.reserved)
                "jc" -> { jc = wireguardAmneziaInt(rawKey, value, WIREGUARD_INT_MAX, false); enable_amnezia = true }
                "jmin" -> { jmin = wireguardAmneziaInt(rawKey, value, WIREGUARD_INT_MAX, false); enable_amnezia = true }
                "jmax" -> { jmax = wireguardAmneziaInt(rawKey, value, WIREGUARD_INT_MAX, false); enable_amnezia = true }
                "s1" -> { s1 = wireguardAmneziaInt(rawKey, value, WireGuardChecks.AMNEZIA_PADDING_MAX[0], true); enable_amnezia = true }
                "s2" -> { s2 = wireguardAmneziaInt(rawKey, value, WireGuardChecks.AMNEZIA_PADDING_MAX[1], true); enable_amnezia = true }
                "s3" -> { s3 = wireguardAmneziaInt(rawKey, value, WireGuardChecks.AMNEZIA_PADDING_MAX[2], true); enable_amnezia = true }
                "s4" -> { s4 = wireguardAmneziaInt(rawKey, value, WireGuardChecks.AMNEZIA_PADDING_MAX[3], true); enable_amnezia = true }
                "h1" -> { h1 = value; enable_amnezia = true }
                "h2" -> { h2 = value; enable_amnezia = true }
                "h3" -> { h3 = value; enable_amnezia = true }
                "h4" -> { h4 = value; enable_amnezia = true }
                "i1" -> { i1 = value; enable_amnezia = true }
                "i2" -> { i2 = value; enable_amnezia = true }
                "i3" -> { i3 = value; enable_amnezia = true }
                "i4" -> { i4 = value; enable_amnezia = true }
                "i5" -> { i5 = value; enable_amnezia = true }
                "headerprotectionkey", "header_protection_key" -> { header_protection_key = value; enable_amnezia = true }
                "contentpaddingaddition", "content_padding_addition" -> { content_padding_addition = value; enable_amnezia = true }
                "rekeyaftertime", "rekey_after_time" -> { rekey_after_time = value; enable_amnezia = true }
                "rekeytimeout", "rekey_timeout" -> { rekey_timeout = value; enable_amnezia = true }
                "rejectaftertime", "reject_after_time" -> { reject_after_time = value; enable_amnezia = true }
                "keepalivetimeout", "keepalive_timeout" -> { keepalive_timeout = value; enable_amnezia = true }
                "maxhandshakeattempts", "max_handshake_attempts" -> { max_handshake_attempts = value; enable_amnezia = true }
                "randomtrailers", "random_trailers" -> { random_trailers = parseAmneziaBool(value); enable_amnezia = true }
                "disablecookies", "disable_cookies" -> { disable_cookies = parseAmneziaBool(value); enable_amnezia = true }
                "allowedips" -> current().allowedIps.addAll(QtStrings.splitSkipEmpty(value.replace(" ", ""), ","))
                // wg-quick's host-side settings: Throne owns DNS and routing.
                "dns", "listenport", "table", "fwmark", "saveconfig", "preup", "postup", "predown", "postdown" -> {}
                else -> ParseDiag.warn(rawKey, vtr(R.string.validation_wg_unknown_setting))
            }
        }
        // Android-only (#135): wg-quick derives a missing MTU from the route, which Android cannot, so the official
        // WireGuard / AmneziaWG Android clients' 1280 replaces the desktop's 1420.
        if (!mtuSet) mtu = 1280
        // One peer runs: the first that can be dialed, else the last, whose gaps the checks below report.
        if (peers.isNotEmpty()) {
            val kept = peers.firstOrNull { it.peer.public_key.isNotEmpty() && it.peer.address.isNotEmpty() } ?: peers.last()
            peer = kept.peer
            server = peer.address
            serverPort = peer.port
            if (peers.size > 1) {
                ParseDiag.warn(
                    "[Peer]", vtr(R.string.validation_wg_peer_sections, peers.size.toString()),
                    if (server.isEmpty()) "" else Hosts.displayAddress(server, serverPort),
                )
            }
            wireguardSplitTunnelWarn("AllowedIPs", kept.allowedIps)
        }
        fixAddress()
        address = wireguardDropBadAddresses(address)
        if (enable_amnezia) counterTags("")
        if (private_key.isEmpty() || peer.public_key.isEmpty()) return false
        if (server.isEmpty()) {
            ParseDiag.error("Endpoint", vtr(R.string.validation_wg_no_endpoint))
            return false
        }
        return true
    }

    private class IniPeer {
        val peer = WireGuardPeer()
        val allowedIps = ArrayList<String>()
    }

    /** wireguard::ParseFromClash (wireguard.cpp). */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "wireguard") return false
        baseParseFromClash(proxy)
        private_key = QtStrings.trimmed(proxy.string("private-key"))

        // mihomo dials only the peers when there are any, and ignores the proxy-wide endpoint and keys.
        val peersKey = proxy.keyOf("peers")
        val peers = if (peersKey != null && node.isArray(peersKey)) node.array(peersKey).map { ClashProxy(it as? JsonObject ?: JsonObject()) } else emptyList()
        val peerField = if (peers.isEmpty()) "" else "peers[0]."
        if (peers.isEmpty()) {
            peer.address = server
            peer.port = serverPort
            peer.public_key = QtStrings.trimmed(proxy.string("public-key"))
            peer.pre_shared_key = QtStrings.trimmed(proxy.string("pre-shared-key"))
            wireguardClashReserved(proxy.reserved("reserved"), peer.reserved)
        } else {
            val first = peers[0]
            peer.address = Hosts.toAceHost(first.string("server"))
            peer.port = first.int("port")
            peer.public_key = QtStrings.trimmed(first.string("public-key"))
            peer.pre_shared_key = QtStrings.trimmed(first.string("pre-shared-key"))
            // mihomo's bind falls back to the proxy-wide reserved for a peer without its own.
            wireguardClashReserved(first.reserved("reserved").ifEmpty { proxy.reserved("reserved") }, peer.reserved)
            val allowedIps = wireguardClashAllowedIps(first).flatMap { QtStrings.splitSkipEmpty(it.replace(" ", ""), ",") }
            wireguardSplitTunnelWarn("peers[0].allowed-ips", allowedIps)
            if (peers.size > 1) ParseDiag.warn("peers", vtr(R.string.validation_wg_peers, peers.size.toString()))
            server = peer.address
            serverPort = peer.port
        }

        val mihomoKeepalive = proxy.string("persistent-keepalive").isNotEmpty()
        val keepaliveKey = if (mihomoKeepalive) "persistent-keepalive" else "keepalive"
        val keepalive = QtStrings.trimmed(proxy.string(keepaliveKey))
        if (keepalive.isNotEmpty() && wireguardKeep(keepaliveKey, keepalive) { WireGuardChecks.wireguardKeepalive(it) }) {
            peer.persistent_keepalive = keepalive
        }

        for (key in listOf("ip", "ipv6")) address.addAll(QtStrings.splitSkipEmpty(proxy.string(key).replace(" ", ""), ","))
        // mihomo uses 1408 when the MTU is left out.
        mtu = proxy.int("mtu").let { if (it > 0) it else 1408 }
        proxy.int("workers").let { if (it > 0) worker_count = it }

        // A null option leaves mihomo's pointer nil, so it is not AmneziaWG.
        val awg = if (proxy.keyOf("amnezia-wg-option")?.let { node.isObject(it) } == true) proxy.obj("amnezia-wg-option") else null
        if (awg != null) {
            enable_amnezia = true
            fun int(key: String, max: Long, mustMatchServer: Boolean, set: (Int) -> Unit) {
                val text = awg.string(key)
                if (text.isNotEmpty()) set(wireguardAmneziaInt("amnezia-wg-option.$key", text, max, mustMatchServer))
            }
            fun text(key: String, set: (String) -> Unit) {
                val value = awg.string(key)
                if (value.isNotEmpty()) set(QtStrings.trimmed(value))
            }
            int("jc", WIREGUARD_INT_MAX, false) { jc = it }
            int("jmin", WIREGUARD_INT_MAX, false) { jmin = it }
            int("jmax", WIREGUARD_INT_MAX, false) { jmax = it }
            int("s1", WireGuardChecks.AMNEZIA_PADDING_MAX[0], true) { s1 = it }
            int("s2", WireGuardChecks.AMNEZIA_PADDING_MAX[1], true) { s2 = it }
            int("s3", WireGuardChecks.AMNEZIA_PADDING_MAX[2], true) { s3 = it }
            int("s4", WireGuardChecks.AMNEZIA_PADDING_MAX[3], true) { s4 = it }
            text("h1") { h1 = it }
            text("h2") { h2 = it }
            text("h3") { h3 = it }
            text("h4") { h4 = it }
            text("i1") { i1 = it }
            text("i2") { i2 = it }
            text("i3") { i3 = it }
            text("i4") { i4 = it }
            text("i5") { i5 = it }
            text("header-protection-key") { header_protection_key = it }
            text("content-padding-addition") { content_padding_addition = it }
            text("rekey-after-time") { rekey_after_time = it }
            text("rekey-timeout") { rekey_timeout = it }
            text("reject-after-time") { reject_after_time = it }
            text("keepalive-timeout") { keepalive_timeout = it }
            text("max-handshake-attempts") { max_handshake_attempts = it }
            random_trailers = awg.bool("random-trailers")
            disable_cookies = awg.bool("disable-cookies")
        }
        xrayNoise(
            QtStrings.trimmed(proxy.string("wnoise")), proxy.string("wnoisecount"), proxy.string("wpayloadsize"),
            awg != null && (awg.string("jc").isNotEmpty() || awg.string("jmin").isNotEmpty() || awg.string("jmax").isNotEmpty()),
        )

        fixAddress()
        address = wireguardDropBadAddresses(address)
        if (enable_amnezia) counterTags("amnezia-wg-option.")
        if (private_key.isEmpty()) ParseDiag.error("private-key", Validation.required(private_key))
        if (peer.public_key.isEmpty()) ParseDiag.error(peerField + "public-key", Validation.required(peer.public_key))
        if (server.isEmpty()) ParseDiag.error(peerField + "server", vtr(R.string.validation_server_missing))
        return !(private_key.isEmpty() || peer.public_key.isEmpty() || server.isEmpty())
    }

    /** wireguard::ParseFromJson: the DB loader too, so only an import drops values. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        // Hiddify's sing-box writes AmneziaWG as an endpoint type of its own.
        val type = obj.string("type")
        if (obj.isEmpty() || (type != "wireguard" && type != "awg")) return false
        super.parseFromJson(obj)
        if (obj.contains("private_key")) private_key = QtStrings.trimmed(obj.string("private_key"))
        // The sing-box < 1.11 outbound keys a peer by server and server_port, and without peers carries it at the top level.
        val peers = obj.array("peers")
        if (peers.isNotEmpty()) {
            val first = (peers[0] as? JsonObject)?.copy() ?: JsonObject()
            if (!first.contains("address")) {
                if (first.contains("server")) first["address"] = first["server"]
                if (first.contains("server_port")) first["port"] = first["server_port"]
            }
            peer.parseFromJson(first)
            wireguardSplitTunnelWarn("peers[0].allowed_ips", jsonStringList(first["allowed_ips"], "peers[0].allowed_ips"))
            if (peers.size > 1 && ParseDiag.active()) {
                ParseDiag.warn("peers", vtr(R.string.validation_wg_peers, peers.size.toString()))
            }
        } else {
            val legacy = JsonObject()
            for ((from, to) in LEGACY_PEER_KEYS) {
                if (obj.contains(from)) legacy[to] = obj[from]
            }
            peer.parseFromJson(legacy)
        }
        // Listable: the core accepts a bare string as well as an array.
        if (obj.contains("address")) address = jsonStringList(obj["address"], "address")
        else if (obj.contains("local_address")) address = jsonStringList(obj["local_address"], "local_address")
        // The core and mihomo use 1408 when the MTU is left out.
        if (obj.contains("mtu")) mtu = obj.int("mtu")
        else mtu = 1408
        if (obj.contains("system")) system = obj.bool("system")
        if (obj.contains("workers")) worker_count = obj.int("workers")
        else if (obj.contains("worker_count")) worker_count = obj.int("worker_count")
        if (obj.contains("udp_timeout")) {
            val value = QtStrings.trimmed(obj.string("udp_timeout"))
            if (wireguardKeep("udp_timeout", value, Validation.Rules.duration())) udp_timeout = value
        }

        // Throne's amnezia_wg, Hiddify's awg, sing-box-extended's amnezia, or sing-box-lx's keys at the top level.
        val block = listOf("amnezia_wg", "awg", "amnezia").firstOrNull { obj.isObject(it) } ?: ""
        val source = if (block.isEmpty()) obj else obj.obj(block)
        val amnezia = JsonObject()
        for (key in WIREGUARD_AMNEZIA_KEYS) {
            if (source.contains(key)) amnezia[key] = source[key]
        }
        amneziaFromJson(amnezia)
        val prefix = if (block.isEmpty()) "" else "$block."
        // Hiddify and sing-box-lx build I1 as a decoy of this protocol before every handshake.
        val masquerade = QtStrings.trimmed(source.string("ip"))
        if (masquerade.isNotEmpty()) ParseDiag.warn(prefix + "ip", vtr(R.string.validation_wg_masquerade), masquerade)
        val fake = obj.obj("noise").obj("fake_packet")
        if (fake.bool("enabled")) {
            hiddifyNoise(
                "noise.fake_packet.mode", "noise.fake_packet.packets", wireguardJsonRange(fake["count"]), wireguardJsonRange(fake["size"]),
                fake.string("mode"), jsonStringList(fake["packets"], "noise.fake_packet.packets"),
            )
        }
        if (enable_amnezia) counterTags(prefix)

        fixAddress()
        address = wireguardDropBadAddresses(address)
        return true
    }

    /** wireguard::ExportToLink: `wg://<peer address>:<peer port>?...`, dial items before the peer items. */
    override fun exportToLink(): String {
        val url = LinkBuilder("wg")
        url.host = peer.address
        url.port = peer.port
        if (name.isNotEmpty()) url.fragment = name

        if (private_key.isNotEmpty()) url.addQueryItem("private_key", private_key)
        if (address.isNotEmpty()) url.addQueryItem("local_address", address.joinToString("-"))
        // Written even at 1420: readers that default to 1280 would otherwise pick their own.
        if (mtu > 0) url.addQueryItem("mtu", mtu.toString())
        if (system) url.addQueryItem("use_system_interface", "true")
        if (worker_count > 0) url.addQueryItem("workers", worker_count.toString())
        if (udp_timeout.isNotEmpty()) url.addQueryItem("udp_timeout", udp_timeout)

        if (enable_amnezia) {
            url.addQueryItem("enable_amnezia", "true")
            if (jc > 0) url.addQueryItem("jc", jc.toString())
            if (jmin > 0) url.addQueryItem("jmin", jmin.toString())
            if (jmax > 0) url.addQueryItem("jmax", jmax.toString())
            if (s1 > 0) url.addQueryItem("s1", s1.toString())
            if (s2 > 0) url.addQueryItem("s2", s2.toString())
            if (s3 > 0) url.addQueryItem("s3", s3.toString())
            if (s4 > 0) url.addQueryItem("s4", s4.toString())
            if (h1.isNotEmpty()) url.addQueryItem("h1", h1)
            if (h2.isNotEmpty()) url.addQueryItem("h2", h2)
            if (h3.isNotEmpty()) url.addQueryItem("h3", h3)
            if (h4.isNotEmpty()) url.addQueryItem("h4", h4)
            if (i1.isNotEmpty()) url.addQueryItem("i1", i1)
            if (i2.isNotEmpty()) url.addQueryItem("i2", i2)
            if (i3.isNotEmpty()) url.addQueryItem("i3", i3)
            if (i4.isNotEmpty()) url.addQueryItem("i4", i4)
            if (i5.isNotEmpty()) url.addQueryItem("i5", i5)
            if (header_protection_key.isNotEmpty()) url.addQueryItem("header_protection_key", header_protection_key)
            if (content_padding_addition.isNotEmpty()) url.addQueryItem("content_padding_addition", content_padding_addition)
            if (rekey_after_time.isNotEmpty()) url.addQueryItem("rekey_after_time", rekey_after_time)
            if (rekey_timeout.isNotEmpty()) url.addQueryItem("rekey_timeout", rekey_timeout)
            if (reject_after_time.isNotEmpty()) url.addQueryItem("reject_after_time", reject_after_time)
            if (keepalive_timeout.isNotEmpty()) url.addQueryItem("keepalive_timeout", keepalive_timeout)
            if (max_handshake_attempts.isNotEmpty()) url.addQueryItem("max_handshake_attempts", max_handshake_attempts)
            if (random_trailers) url.addQueryItem("random_trailers", "true")
            if (disable_cookies) url.addQueryItem("disable_cookies", "true")
        }

        url.addQueryItems(baseLinkQuery())
        url.addQueryItems(peer.exportToLink())
        return url.build()
    }

    /** wireguard::ExportToJson: no server/server_port; the peer carries them. */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "wireguard"
        if (name.isNotEmpty()) obj["tag"] = name
        obj.merge(dial.exportToJson())
        writeFields(obj, "worker_count")
        val peerObj = peer.exportToJson()
        if (peerObj.isNotEmpty()) obj["peers"] = JsonArray.of(peerObj)
        return obj
    }

    /** wireguard::ExportIdentity: keyed on the peer, which every parser fills; the JSON loader leaves the base server empty. */
    override fun exportIdentity(): JsonObject {
        if (peer.address.isEmpty()) return exportToJson()
        return jsonObjectOf("server" to Hosts.toAceHost(peer.address), "server_port" to peer.port)
    }

    /** wireguard::Build: the core's key for the worker count is `workers`. */
    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "wireguard"
        if (name.isNotEmpty()) obj["tag"] = name
        obj.merge(dial.build(ctx))
        writeFields(obj, "workers")
        // Android-only: the app cannot open a system TUN, so the core runs the endpoint on its userspace stack.
        obj.remove("system")
        val peerObj = peer.build(ctx)
        if (peerObj.isNotEmpty()) obj["peers"] = JsonArray.of(peerObj)
        return BuildResult(obj)
    }

    private fun writeFields(obj: JsonObject, workersKey: String) {
        if (private_key.isNotEmpty()) obj["private_key"] = private_key
        if (address.isNotEmpty()) obj["address"] = JsonValues.stringArray(address)
        if (mtu > 0) obj["mtu"] = mtu
        if (system) obj["system"] = system
        if (worker_count > 0) obj[workersKey] = worker_count
        if (udp_timeout.isNotEmpty()) obj["udp_timeout"] = udp_timeout
        val amnezia = amneziaToJson()
        if (amnezia.isNotEmpty()) obj["amnezia_wg"] = amnezia
    }

    /** wireguard::SetAddress and friends: the peer holds the address the profile list and the DNS resolver work with. */
    override fun setAddress(newAddr: String) {
        peer.address = newAddr
    }

    override fun getAddress(): String = peer.address

    override fun setPort(newPort: Int) {
        peer.port = newPort
    }

    override fun getPort(): String = peer.port.toString()

    /** wireguard::DisplayAddress. */
    override fun displayAddress(): String = Hosts.displayAddress(peer.address, peer.port)

    /** wireguard::DisplayType. */
    override fun displayType(): String = "WireGuard"

    /** wireguard::GetSecurity. */
    override fun security(): SecurityInfo = SecurityInfo("Encrypted", if (enable_amnezia) "AmneziaWG" else "", SecurityLevel.Secure)

    /** wireguard::IsEndpoint. */
    override fun isEndpoint(): Boolean = true

    /** wireguard::Validate: key lengths and every AmneziaWG value are only checked when the endpoint first dials, so this is the early signal. */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Error, "private_key", Validation.base64Key(private_key, 32))
        issues.addIssue(Severity.Error, "public_key", Validation.base64Key(peer.public_key, 32))
        issues.addIssue(Severity.Error, "pre_shared_key", Validation.base64Key(peer.pre_shared_key, 32, empty = Empty.Allowed))
        if (peer.reserved.isNotEmpty()) {
            issues.addIssue(Severity.Error, "reserved", WireGuardChecks.wireguardReserved(peer.reserved.joinToString(",")))
        }
        issues.addIssue(
            Severity.Error, "persistent_keepalive_interval", WireGuardChecks.wireguardKeepalive(peer.persistent_keepalive),
            peer.persistent_keepalive,
        )
        if (address.isEmpty()) {
            issues.addIssue(Severity.Error, "address", vtr(R.string.validation_wg_address_required))
        } else {
            issues.addIssue(
                Severity.Error, "address",
                Validation.eachItem(address.joinToString(","), Validation.Split.Comma, Validation.Rules.cidr()),
            )
        }
        issues.addIssue(Severity.Error, "udp_timeout", Validation.duration(udp_timeout))
        if (enable_amnezia) issues.addAll(amneziaIssues())
        // Android-only: build drops the flag.
        if (system) issues.addIssue(Severity.Warning, "system", vtr(R.string.validation_system_interface_android))
    }

    /** wireguard::AmneziaIssues: the AmneziaWG part of [validate], keyed by amnezia_wg field; it applies only with enable_amnezia. */
    fun amneziaIssues(): MutableList<Issue> {
        val issues = ArrayList<Issue>()
        for ((i, value) in listOf(s1, s2, s3, s4).withIndex()) {
            // Only positive values are emitted.
            val max = WireGuardChecks.AMNEZIA_PADDING_MAX[i]
            if (value > max) issues.addIssue(Severity.Error, "s${i + 1}", Validation.int(value.toString(), 0, max))
        }
        val headers = listOf(h1, h2, h3, h4)
        for ((i, header) in headers.withIndex()) {
            issues.addIssue(Severity.Error, "h${i + 1}", WireGuardChecks.amneziaRange(header), header)
        }
        issues.addIssue(Severity.Error, "h1", WireGuardChecks.amneziaHeaders(headers))
        for ((i, signature) in listOf(i1, i2, i3, i4, i5).withIndex()) {
            issues.addIssue(Severity.Error, "i${i + 1}", WireGuardChecks.amneziaSignature(signature))
        }
        issues.addIssue(Severity.Error, "header_protection_key", Validation.base64Key(header_protection_key, 32, empty = Empty.Allowed))
        issues.addIssue(
            Severity.Error, "header_protection_key",
            WireGuardChecks.amneziaHeaderProtection(header_protection_key, listOf(s1.toLong(), s2.toLong(), s3.toLong(), s4.toLong())),
        )
        for ((field, value) in listOf(
            "content_padding_addition" to content_padding_addition, "rekey_after_time" to rekey_after_time,
            "rekey_timeout" to rekey_timeout, "reject_after_time" to reject_after_time,
            "keepalive_timeout" to keepalive_timeout, "max_handshake_attempts" to max_handshake_attempts,
        )) {
            issues.addIssue(Severity.Error, field, WireGuardChecks.amneziaRange(value), value)
        }
        issues.addIssue(Severity.Warning, "jmin", WireGuardChecks.amneziaJunkSizes(jmin.toLong(), jmax.toLong()))
        return issues
    }

    /** wireguard::AmneziaToJson. */
    private fun amneziaToJson(): JsonObject {
        val obj = JsonObject()
        if (!enable_amnezia) return obj
        if (jc > 0) obj["jc"] = jc
        if (jmin > 0) obj["jmin"] = jmin
        if (jmax > 0) obj["jmax"] = jmax
        if (s1 > 0) obj["s1"] = s1
        if (s2 > 0) obj["s2"] = s2
        if (s3 > 0) obj["s3"] = s3
        if (s4 > 0) obj["s4"] = s4
        if (h1.isNotEmpty()) obj["h1"] = h1
        if (h2.isNotEmpty()) obj["h2"] = h2
        if (h3.isNotEmpty()) obj["h3"] = h3
        if (h4.isNotEmpty()) obj["h4"] = h4
        if (i1.isNotEmpty()) obj["i1"] = i1
        if (i2.isNotEmpty()) obj["i2"] = i2
        if (i3.isNotEmpty()) obj["i3"] = i3
        if (i4.isNotEmpty()) obj["i4"] = i4
        if (i5.isNotEmpty()) obj["i5"] = i5
        if (header_protection_key.isNotEmpty()) obj["header_protection_key"] = header_protection_key
        if (content_padding_addition.isNotEmpty()) obj["content_padding_addition"] = content_padding_addition
        if (rekey_after_time.isNotEmpty()) obj["rekey_after_time"] = rekey_after_time
        if (rekey_timeout.isNotEmpty()) obj["rekey_timeout"] = rekey_timeout
        if (reject_after_time.isNotEmpty()) obj["reject_after_time"] = reject_after_time
        if (keepalive_timeout.isNotEmpty()) obj["keepalive_timeout"] = keepalive_timeout
        if (max_handshake_attempts.isNotEmpty()) obj["max_handshake_attempts"] = max_handshake_attempts
        if (random_trailers) obj["random_trailers"] = true
        if (disable_cookies) obj["disable_cookies"] = true
        return obj
    }

    /** wireguard::AmneziaFromJson: any non-empty block switches AmneziaWG on. */
    private fun amneziaFromJson(obj: JsonObject) {
        if (obj.isEmpty()) return
        enable_amnezia = true
        if (obj.contains("jc")) jc = obj.int("jc")
        if (obj.contains("jmin")) jmin = obj.int("jmin")
        if (obj.contains("jmax")) jmax = obj.int("jmax")
        if (obj.contains("s1")) s1 = obj.int("s1")
        if (obj.contains("s2")) s2 = obj.int("s2")
        if (obj.contains("s3")) s3 = obj.int("s3")
        if (obj.contains("s4")) s4 = obj.int("s4")
        // Headers and ranges come as text, a number (uint32 headers fall outside QJsonValue::toInt's range) or a {from, to} object.
        if (obj.contains("h1")) h1 = wireguardJsonRange(obj["h1"])
        if (obj.contains("h2")) h2 = wireguardJsonRange(obj["h2"])
        if (obj.contains("h3")) h3 = wireguardJsonRange(obj["h3"])
        if (obj.contains("h4")) h4 = wireguardJsonRange(obj["h4"])
        if (obj.contains("i1")) i1 = obj.string("i1")
        if (obj.contains("i2")) i2 = obj.string("i2")
        if (obj.contains("i3")) i3 = obj.string("i3")
        if (obj.contains("i4")) i4 = obj.string("i4")
        if (obj.contains("i5")) i5 = obj.string("i5")
        if (obj.contains("header_protection_key")) header_protection_key = wireguardHeaderKey(QtStrings.trimmed(obj.string("header_protection_key")))
        if (obj.contains("content_padding_addition")) content_padding_addition = wireguardJsonRange(obj["content_padding_addition"])
        if (obj.contains("rekey_after_time")) rekey_after_time = wireguardJsonRange(obj["rekey_after_time"])
        if (obj.contains("rekey_timeout")) rekey_timeout = wireguardJsonRange(obj["rekey_timeout"])
        if (obj.contains("reject_after_time")) reject_after_time = wireguardJsonRange(obj["reject_after_time"])
        if (obj.contains("keepalive_timeout")) keepalive_timeout = wireguardJsonRange(obj["keepalive_timeout"])
        if (obj.contains("max_handshake_attempts")) max_handshake_attempts = wireguardJsonRange(obj["max_handshake_attempts"])
        if (obj.contains("random_trailers")) random_trailers = obj.bool("random_trailers")
        if (obj.contains("disable_cookies")) disable_cookies = obj.bool("disable_cookies")
    }

    /** wireguard::FixAddress: bare IPs get /32 or /128 (the core needs a prefix); empty items are dropped. */
    fun fixAddress() {
        val fixed = ArrayList<String>(address.size)
        for (addr in address) {
            var trimmed = QtStrings.trimmed(addr)
            if (trimmed.isEmpty()) continue
            if (!trimmed.contains("/")) trimmed += if (trimmed.contains(":")) "/128" else "/32"
            fixed.add(trimmed)
        }
        address = fixed
    }

    companion object {
        private val LEGACY_PEER_KEYS = listOf(
            "server" to "address", "server_port" to "port", "peer_public_key" to "public_key",
            "pre_shared_key" to "pre_shared_key", "reserved" to "reserved",
        )

        /** ParseAmneziaBool (wireguard.cpp). */
        @JvmStatic
        fun parseAmneziaBool(value: String): Boolean {
            val trimmed = QtStrings.trimmed(value).lowercase()
            return trimmed == "true" || trimmed == "1" || trimmed == "on" || trimmed == "yes"
        }
    }
}
