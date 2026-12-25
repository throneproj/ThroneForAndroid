package io.nekohasekai.sagernet.outbound.import

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonNull
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.vtr
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.TreeMap

/**
 * One Clash `proxies:` entry with the field conversions of the desktop's clash::from_node / load_opt
 * (src/configs/sub/clash.cpp): a string field also accepts a number or a boolean, a bool field (MyBool) accepts only
 * true/false/1/0 (mihomo refuses yes/no/on/off), an int field (MyInt) a whole number in int range, as a number or as
 * decimal text. A present value of another shape keeps the default and, during an import, is reported. Nested
 * option blocks are exposed as [ClashProxy] views themselves so the per-type parsers read `ws-opts`, `smux`,
 * `reality-opts` ... the same way. Keys are matched as mihomo's decoders match them ([KeyMatch]).
 */
class ClashProxy @JvmOverloads constructor(@JvmField val node: JsonObject, private val match: KeyMatch = KeyMatch.Fold) {

    /**
     * KeyMatch (clash.cpp): the spellings mihomo accepts for a field. Its proxy decoder ignores case and '_' against
     * '-', the obfs (plugin-opts, obfs-opts) and provider decoders only case, and yaml.v3, which reads the document's
     * own keys, neither.
     */
    enum class KeyMatch { Exact, Case, Fold }

    /** The `type` field lower-cased (the desktop matches it verbatim; the Android importer is case-insensitive). */
    val type: String get() = string("type").lowercase()

    /** The `network` field lower-cased; empty when the node names none, which mihomo and Xray take as plain tcp. */
    val network: String get() = string("network").lowercase()

    /**
     * clashFind: the key as the document writes it, the exact one, else the first (in fkYAML's sorted order) that
     * differs only in what the decoder ignores; null when there is none.
     */
    fun keyOf(name: String): String? {
        if (node.contains(name)) return name
        if (match == KeyMatch.Exact) return null
        var found: String? = null
        for (entry in node) {
            val key = entry.key
            if (keyEquals(key, name, match == KeyMatch.Fold) && (found == null || key < found)) found = key
        }
        return found
    }

    private fun value(key: String): Any? = keyOf(key)?.let { node[it] }

    fun has(key: String): Boolean = keyOf(key) != null

    /** Present and not null: an optional value (xhttpDownloadSettings) that otherwise takes the proxy's own. */
    fun present(key: String): Boolean = value(key).let { it != null && it !== JsonNull }

    fun isString(key: String): Boolean = value(key) is String

    fun isList(key: String): Boolean = value(key) is JsonArray

    /** load_opt<std::string>. */
    fun string(key: String): String = scalarText(value(key)) ?: ""

    /** load_opt<MyBool>. */
    fun bool(key: String): Boolean = optionalBool(key) ?: false

    /** Null when absent, null or, with a report, mistyped. */
    private fun optionalBool(key: String): Boolean? {
        val spelling = keyOf(key) ?: return null
        val value = node[spelling]
        if (value == null || value === JsonNull) return null
        readBool(value)?.let { return it }
        if (ParseDiag.active()) ParseDiag.warn(spelling, vtr(R.string.validation_clash_expected_bool), nodeText(value))
        return null
    }

    /** load_opt<MyInt>. */
    fun int(key: String): Int {
        val spelling = keyOf(key) ?: return 0
        val value = node[spelling]
        if (value == null || value === JsonNull) return 0
        readInt(value)?.let { return it }
        if (ParseDiag.active()) ParseDiag.warn(spelling, vtr(R.string.validation_clash_expected_int), nodeText(value))
        return 0
    }

    /**
     * Proxies::TcpOnly: mihomo's default for `udp`, off, passes the proxy's UDP on to later rules, which sing-box cannot
     * do, so only an explicit false turns UDP off.
     */
    val tcpOnly: Boolean by lazy(LazyThreadSafetyMode.NONE) { optionalBool("udp") == false }

    /** A string or a sequence of strings (alpn, host-key, h2 host ...); scalars of other types are stringified. */
    fun strings(key: String): List<String> {
        val spelling = keyOf(key) ?: return emptyList()
        return textList(node[spelling], spelling)
    }

    /**
     * WgReserved (clash.cpp) as the text Checks::WireguardReserved reads: a padded standard base64 string is mihomo's
     * []uint8 and a list of whole numbers the bytes themselves; any other value is kept as written. "" when absent.
     */
    fun reserved(key: String): String = when (val value = value(key)) {
        null, JsonNull -> ""
        is String -> {
            val bytes = if (value.toByteArray(Charsets.UTF_8).size % 4 == 0) Base64Strict.decode(value) else null
            bytes?.joinToString(",") { (it.toInt() and 0xFF).toString() } ?: value
        }
        is JsonArray -> {
            val bytes = value.map { readInt(it) }
            if (bytes.all { it != null }) bytes.joinToString(",") else value.joinToString(",") { nodeText(it) }
        }
        else -> nodeText(value)
    }

    /**
     * A nested option block; an empty view when the key is absent or not a mapping. plugin-opts and obfs-opts are
     * decoded by mihomo's obfs decoder, which folds only case.
     */
    fun obj(key: String): ClashProxy {
        val child = if (key == "plugin-opts" || key == "obfs-opts") KeyMatch.Case else match
        return ClashProxy(value(key) as? JsonObject ?: JsonObject(), child)
    }

    /**
     * std::map<std::string, std::string> (ws-opts headers), read in fkYAML's sorted key order: a null value is "", a
     * list or mapping drops its pair with a report on [key].
     */
    fun stringMap(key: String): Map<String, String> {
        val out = TreeMap<String, String>()
        val spelling = keyOf(key) ?: return out
        val obj = node[spelling] as? JsonObject ?: return out
        for (k in obj.keys().sorted()) {
            val value = obj[k]
            if (value == null || value === JsonNull) out[k] = "" else itemText(value, spelling)?.let { out[k] = it }
        }
        return out
    }

    /** std::map<std::string, std::vector<std::string>> (http-opts headers); a dropped item is reported on [key]. */
    fun stringListMap(key: String): Map<String, List<String>> {
        val out = TreeMap<String, List<String>>()
        val spelling = keyOf(key) ?: return out
        val obj = node[spelling] as? JsonObject ?: return out
        for (k in obj.keys().sorted()) out[k] = textList(obj[k], spelling)
        return out
    }

    /** clashTlsWrapper: mihomo wraps TLS only when a text of the block, or ShadowTLS's version, is set; another non-null value fails its decode. */
    fun tlsWrapper(key: String): Boolean {
        val opts = value(key)
        if (opts == null || opts === JsonNull) return false
        if (opts !is JsonObject) return true
        val view = ClashProxy(opts, match)
        for (field in TLS_WRAPPER_TEXTS.getValue(key)) {
            val value = view.value(field)
            if (value != null && value !== JsonNull && (scalarText(value)?.isNotEmpty() != false)) return true
        }
        if (key != "shadow-tls-opts") return false
        val value = view.value("version")
        return value != null && value !== JsonNull && readInt(value).let { it == null || it != 0 }
    }

    /**
     * ReportTlsWrapper (clash.cpp): mihomo runs ShadowTLS, Restls, JLS or TLSMirror in place of the entry's TLS
     * handshake (Trojan-Go's ss-opts inside it); reports the first one set as an error and returns whether there was one.
     * [protocol] is the name shown in the message ("VLESS", "Trojan" ...).
     */
    fun reportTlsWrapper(protocol: String): Boolean {
        if (tlsWrapper("shadow-tls-opts")) {
            ParseDiag.error("shadow-tls-opts", vtr(R.string.validation_clash_shadowtls_chain, protocol))
            return true
        }
        fun refuse(field: String, wrapper: String): Boolean {
            ParseDiag.error(field, vtr(R.string.validation_clash_tls_wrapper, protocol, wrapper))
            return true
        }
        if (tlsWrapper("restls-opts")) return refuse("restls-opts", "Restls")
        if (tlsWrapper("jls-opts")) return refuse("jls-opts", "JLS")
        if (type == "vmess" && tlsWrapper("tlsmirror-opts")) return refuse("tlsmirror-opts", "TLSMirror")
        if (type == "trojan" && obj("ss-opts").bool("enabled")) return refuse("ss-opts", "Shadowsocks")
        if (network == "xhttp") {
            // mihomo reads a null download-settings as none.
            val opts = obj("xhttp-opts")
            if (opts.present("download-settings")) {
                val download = opts.obj("download-settings")
                val field = "xhttp-opts.download-settings"
                if (download.tlsWrapper("shadow-tls-opts")) return refuse(field, "ShadowTLS")
                if (download.tlsWrapper("restls-opts")) return refuse(field, "Restls")
                if (download.tlsWrapper("jls-opts")) return refuse(field, "JLS")
            }
        }
        return false
    }

    companion object {
        private val TLS_WRAPPER_TEXTS = mapOf(
            "shadow-tls-opts" to listOf("password"),
            "restls-opts" to listOf("password", "version-hint", "restls-script"),
            "jls-opts" to listOf("username", "password"),
            "tlsmirror-opts" to listOf("primary-key"),
        )

        /** ProxyName (clash.cpp): a proxies entry's name as Proxies::name reads it; "" when there is none. */
        @JvmStatic
        fun proxyName(node: JsonObject): String = ClashProxy(node).string("name")

        /** clashKeyEquals: ASCII case only, where Go's strings.EqualFold also folds U+212A and U+017F onto 'k' and 's'. */
        private fun keyEquals(key: String, name: String, dashes: Boolean): Boolean {
            if (key.length != name.length) return false
            fun fold(c: Char): Char = when {
                dashes && c == '_' -> '-'
                c in 'A'..'Z' -> c + ('a' - 'A')
                else -> c
            }
            for (i in key.indices) if (fold(key[i]) != fold(name[i])) return false
            return true
        }

        /** clashScalarText (clash.cpp): null for null, a list or a mapping. */
        internal fun scalarText(value: Any?): String? = when (value) {
            is String -> value
            is Long -> value.toString()
            is Double -> formatDouble(value)
            is Boolean -> if (value) "true" else "false"
            else -> null
        }

        /** clashItemText (clash.cpp): a list or mapping is dropped with a report on [key], a null silently. */
        private fun itemText(value: Any?, key: String): String? {
            scalarText(value)?.let { return it }
            if (value != null && value !== JsonNull && ParseDiag.active()) {
                ParseDiag.warn(key, vtr(R.string.validation_clash_expected_text), nodeText(value))
            }
            return null
        }

        /** clashTextList (clash.cpp): a string is a one-item list, a sequence its text items, anything else empty. */
        private fun textList(value: Any?, key: String): List<String> = when (value) {
            is String -> listOf(value)
            is JsonArray -> value.mapNotNull { itemText(it, key) }
            else -> emptyList()
        }

        /** QString::number(v, 'g', 15): the exact value rounded half up to 15 digits; Java's %g rounds its shortest digits. */
        internal fun formatDouble(v: Double): String {
            if (v.isNaN()) return "nan"
            if (v.isInfinite()) return if (v < 0) "-inf" else "inf"
            if (v == 0.0) return "0"
            val rounded = BigDecimal(v).round(MathContext(15, RoundingMode.HALF_UP)).stripTrailingZeros()
            val digits = rounded.unscaledValue().abs().toString()
            // The decimal point's position: the value is 0.<digits> x 10^decpt.
            val decpt = digits.length - rounded.scale()
            val sign = if (v < 0) "-" else ""
            if (decpt > -4 && decpt <= 15) {
                return sign + when {
                    decpt <= 0 -> "0." + "0".repeat(-decpt) + digits
                    decpt < digits.length -> digits.substring(0, decpt) + "." + digits.substring(decpt)
                    else -> digits + "0".repeat(decpt - digits.length)
                }
            }
            val mantissa = if (digits.length > 1) digits[0] + "." + digits.substring(1) else digits
            val exp = decpt - 1
            return sign + mantissa + "e" + (if (exp < 0) "-" else "+") + Math.abs(exp).toString().padStart(2, '0')
        }

        /** clashReadInt (clash.cpp): a whole decimal number in int range, as a number or as trimmed text. */
        private fun readInt(value: Any): Int? = when (value) {
            is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
            is Double -> if (value.isFinite() && value == Math.floor(value) && value >= Int.MIN_VALUE && value <= Int.MAX_VALUE) value.toInt() else null
            is String -> value.trim().let { if (Regex("[+-]?[0-9]+").matches(it)) it.toIntOrNull() else null }
            else -> null
        }

        /** clashReadBool (clash.cpp): only true/false/1/0. */
        private fun readBool(value: Any): Boolean? = when (value) {
            is Boolean -> value
            is Long -> when (value) {
                0L -> false
                1L -> true
                else -> null
            }

            is String -> when (value.trim().lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }

            else -> null
        }

        /** clashNodeText (clash.cpp): the value as shown next to a report. */
        private fun nodeText(value: Any): String = when (value) {
            is String -> value
            is Long -> value.toString()
            is Double -> formatDouble(value)
            is Boolean -> if (value) "true" else "false"
            is JsonArray -> "[…]"
            is JsonObject -> "{…}"
            else -> ""
        }
    }
}
