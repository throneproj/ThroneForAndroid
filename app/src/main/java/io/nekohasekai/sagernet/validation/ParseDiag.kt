package io.nekohasekai.sagernet.validation

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonNull
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.link.LinkQuery

/**
 * Configs::ParseDiag (include/configs/ParseDiagnostics.h): opt-in import diagnostics. The innermost live [Scope] on the
 * current thread collects every report; without one (database loads, clones) every call is a no-op, so the parsers
 * can report unconditionally and only an import pays for it. Parsing never suspends, so a thread-local is enough.
 */
object ParseDiag {

    private val current = ThreadLocal<Scope?>()

    class Scope : AutoCloseable {
        private val collected = ArrayList<Issue>()
        private val previous: Scope? = current.get()

        init {
            current.set(this)
        }

        fun hasError(): Boolean = Validation.hasError(collected)

        fun issues(): List<Issue> = collected

        fun take(): List<Issue> = ArrayList(collected).also { collected.clear() }

        internal fun add(issue: Issue) {
            collected.add(issue)
        }

        override fun close() {
            current.set(previous)
        }
    }

    @JvmStatic
    fun active(): Boolean = current.get() != null

    @JvmStatic
    fun report(issue: Issue) {
        current.get()?.add(issue)
    }

    @JvmStatic
    @JvmOverloads
    fun warn(field: String, message: String, value: String = "") {
        current.get()?.add(Issue(Severity.Warning, field, message, value))
    }

    @JvmStatic
    @JvmOverloads
    fun error(field: String, message: String, value: String = "") {
        val scope = current.get() ?: return
        scope.add(Issue(Severity.Error, field, message.ifBlank { vtr(R.string.validation_value_invalid) }, value))
    }

    /** Parser::scoped (SubscriptionParser.cpp): the scope covers [parse] only, its issues are appended to [issues]. */
    inline fun <T> scoped(issues: MutableList<Issue>, parse: () -> T): T {
        val scope = Scope()
        try {
            return parse()
        } finally {
            issues.addAll(scope.take())
            scope.close()
        }
    }
}

/** AcceptOptional (utils.cpp): import gate for an optional value; a non-empty rule [message] is reported as ignored. */
fun acceptOptional(field: String, message: String, value: String = ""): Boolean {
    if (message.isEmpty()) return true
    ParseDiag.warn(field, vtr(R.string.validation_value_ignored, message), value)
    return false
}

/** KeepOnImport (utils.cpp): only an import drops an optional value that breaks [rule], with a warning; database loads and clones keep every value. */
fun keepOnImport(field: String, value: String, rule: Rule): Boolean = !ParseDiag.active() || acceptOptional(field, rule(value), value)

/** KeepItemsOnImport (utils.cpp): the trimmed items [keepOnImport] keeps, without empty ones. */
fun keepItemsOnImport(field: String, items: List<String>, rule: Rule): MutableList<String> =
    items.map { QtStrings.trimmed(it) }.filterTo(ArrayList()) { it.isNotEmpty() && keepOnImport(field, it, rule) }

/** ReadChecked (utils.cpp): the trimmed text at [key] of the object reported as [at], else [current]; see [keepOnImport]. */
fun readChecked(obj: JsonObject, key: String, current: String, at: String = "", rule: Rule): String {
    if (!obj.contains(key)) return current
    val value = QtStrings.trimmed(obj.string(key))
    return if (!ParseDiag.active() || acceptOptional(at + key, rule(value), value)) value else current
}

fun readChecked(obj: JsonObject, key: String, current: Int, at: String = "", rule: Rule): Int {
    if (!obj.contains(key)) return current
    val value = obj.int(key)
    return if (!ParseDiag.active() || acceptOptional(at + key, rule(value.toString()), value.toString())) value else current
}

/** The trimmed link item, else [current] (reported when present but unusable). */
fun readQueryChecked(query: LinkQuery, key: String, current: String, rule: Rule): String {
    if (!query.has(key)) return current
    val value = QtStrings.trimmed(query.valueFully(key))
    return if (acceptOptional(key, rule(value), value)) value else current
}

/** HostPrefixed and DropBadAddresses (utils.cpp): bare IPs get /32 or /128, which the core needs; an import drops what still is no prefix. */
fun hostPrefixed(addresses: List<String>): MutableList<String> = addresses.map { QtStrings.trimmed(it) }.filter { it.isNotEmpty() }
    .map { if (it.contains('/')) it else it + if (it.contains(':')) "/128" else "/32" }
    .filterTo(ArrayList()) { keepOnImport("address", it, Validation.Rules.cidr()) }

private val LEGACY_COMBO_TEXT = mapOf(
    "нативный" to "native",
    "bbr v2" to "bbr2",
    "вариант bbr" to "bbr_variant",
    "bbr变体" to "bbr_variant",
    "标准bbr" to "bbr_standard",
)

/** LegacyComboValue (utils.cpp): older builds stored translated menu text; maps it back to one of [identifiers], else the trimmed value. */
fun legacyComboValue(value: String, identifiers: List<String>): String {
    val folded = QtStrings.trimmed(value).lowercase()
    for (candidate in listOf(LEGACY_COMBO_TEXT[folded] ?: folded, folded.replace(' ', '_'), folded.replace(" ", ""))) {
        if (candidate in identifiers) return candidate
    }
    return QtStrings.trimmed(value)
}

/** ReadQueryInt (utils.cpp): the item as a whole number in [min, max], else [current] (reported when present but unusable). */
fun readQueryInt(query: LinkQuery, key: String, current: Int, min: Int = 0, max: Int = Int.MAX_VALUE): Int {
    if (!query.has(key)) return current
    val text = QtStrings.trimmed(query.valueFully(key))
    if (!acceptOptional(key, Validation.int(text, min.toLong(), max.toLong()), text)) return current
    return Validation.toInt(text)?.toInt() ?: current
}

/** OutboundReferenceTag (utils.cpp): the tag of a sing-box outbound reference, a string or an object with a tag and parameters. */
fun outboundReferenceTag(value: Any?): String =
    if (value is JsonObject) value.string("tag") else JsonValues.toStringValue(value)

/**
 * JsonStringList (utils.cpp): sing-box Listable values, one string or an array of strings, without blank ones unless their
 * place matters ([keepBlank]); other JSON types are reported and skipped.
 */
fun jsonStringList(value: Any?, field: String, keepBlank: Boolean = false): MutableList<String> {
    if (value == null || value === JsonNull) return ArrayList()
    if (value !is String && value !is JsonArray) {
        ParseDiag.warn(field, vtr(R.string.validation_json_list_type))
        return ArrayList()
    }
    val items = ArrayList<String>()
    var skipped = false
    for (item in value as? JsonArray ?: listOf(value)) {
        if (item !is String) skipped = true else if (keepBlank || QtStrings.trimmed(item).isNotEmpty()) items.add(item)
    }
    if (skipped) ParseDiag.warn(field, vtr(R.string.validation_json_list_items))
    return items
}

/** JsonLines (utils.cpp): the same for PEM and other text the editors keep one line per item: trimmed lines, without empty ones. */
fun jsonLines(value: Any?, field: String): MutableList<String> =
    ArrayList(Validation.items(jsonStringList(value, field).joinToString("\n"), Validation.Split.Newline))
