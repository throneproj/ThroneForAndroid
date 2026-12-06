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
 * `reality-opts` ... the same way.
 */
class ClashProxy(@JvmField val node: JsonObject) {

    /** The `type` field lower-cased (the desktop matches it verbatim; the Android importer is case-insensitive). */
    val type: String get() = string("type").lowercase()

    fun has(key: String): Boolean = node.contains(key)

    /** Present and not null: an optional value (xhttpDownloadSettings) that otherwise takes the proxy's own. */
    fun present(key: String): Boolean = node.contains(key) && !node.isNull(key)

    /** load_opt<std::string>. */
    fun string(key: String): String = scalarText(node[key]) ?: ""

    /** load_opt<MyBool>. */
    fun bool(key: String): Boolean {
        val value = node[key]
        if (value == null || value === JsonNull) return false
        readBool(value)?.let { return it }
        if (ParseDiag.active()) ParseDiag.warn(key, vtr(R.string.validation_clash_expected_bool), nodeText(value))
        return false
    }

    /** load_opt<MyInt>. */
    fun int(key: String): Int {
        val value = node[key]
        if (value == null || value === JsonNull) return 0
        readInt(value)?.let { return it }
        if (ParseDiag.active()) ParseDiag.warn(key, vtr(R.string.validation_clash_expected_int), nodeText(value))
        return 0
    }

    /** A string or a sequence of strings (alpn, host-key, h2 host ...); scalars of other types are stringified. */
    fun strings(key: String): List<String> = textList(node[key], key)

    /**
     * WgReserved (clash.cpp) as the text Checks::WireguardReserved reads: a padded standard base64 string is mihomo's
     * []uint8 and a list of whole numbers the bytes themselves; any other value is kept as written. "" when absent.
     */
    fun reserved(key: String): String = when (val value = node[key]) {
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

    /** A nested option block; an empty view when the key is absent or not a mapping. */
    fun obj(key: String): ClashProxy = ClashProxy(if (node.isObject(key)) node.obj(key) else JsonObject())

    /**
     * std::map<std::string, std::string> (ws-opts headers), read in fkYAML's sorted key order: a null value is "", a
     * list or mapping drops its pair with a report on [key].
     */
    fun stringMap(key: String): Map<String, String> {
        val out = TreeMap<String, String>()
        if (!node.isObject(key)) return out
        val obj = node.obj(key)
        for (k in obj.keys().sorted()) {
            val value = obj[k]
            if (value == null || value === JsonNull) out[k] = "" else itemText(value, key)?.let { out[k] = it }
        }
        return out
    }

    /** std::map<std::string, std::vector<std::string>> (http-opts headers); a dropped item is reported on [key]. */
    fun stringListMap(key: String): Map<String, List<String>> {
        val out = TreeMap<String, List<String>>()
        if (!node.isObject(key)) return out
        val obj = node.obj(key)
        for (k in obj.keys().sorted()) out[k] = textList(obj[k], key)
        return out
    }

    companion object {
        /** clashScalarText (clash.cpp): null for null, a list or a mapping. */
        private fun scalarText(value: Any?): String? = when (value) {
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
