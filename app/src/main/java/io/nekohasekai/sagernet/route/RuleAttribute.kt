package io.nekohasekai.sagernet.route

import androidx.annotation.StringRes
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.json.JsonArray
import kotlin.reflect.KMutableProperty1

/**
 * RouteRuleAttribute (RouteRule.h): one member of a rule. [scope] names the actions an option belongs to; a condition
 * has none. [key] is the name in rule JSON and shares, [label] the title of the row in the rule editor, 0 for a value
 * only the desktop edits.
 */
class RuleAttribute(
    private val member: KMutableProperty1<RouteRule, out Any>,
    @param:StringRes val label: Int,
    val scope: List<String> = emptyList(),
    private val json: Json = Json.Plain,
    val key: String = member.name,
) {
    enum class Json { Plain, Number, PositiveNumber, RuleSets, ByHand }

    private val default = get(RouteRule())

    val name: String get() = member.name
    val isList: Boolean get() = default is List<*>
    val isFlag: Boolean get() = default is Boolean

    /** Whether it narrows which connections the rule applies to. */
    val isMatch: Boolean get() = scope.isEmpty() && name != "action"

    fun appliesTo(action: String): Boolean = scope.isEmpty() || action in scope

    fun get(rule: RouteRule): Any = member.get(rule)

    @Suppress("UNCHECKED_CAST")
    fun set(rule: RouteRule, value: Any) = (member as KMutableProperty1<RouteRule, Any>).set(rule, value)

    /** get_current_value_string: a list as it is, any other value as one item, a flag as none. */
    @Suppress("UNCHECKED_CAST")
    fun values(rule: RouteRule): List<String> = when (val value = get(rule)) {
        is List<*> -> value as List<String>
        is Boolean -> emptyList()
        else -> listOf(value.toString())
    }

    /** set_field_value: items trimmed and empty ones dropped; no item clears the member. */
    fun setValues(rule: RouteRule, values: List<String>) {
        val items = values.map { it.trim() }
        set(rule, when {
            isList -> items.filterTo(ArrayList()) { it.isNotEmpty() }
            isFlag -> items.firstOrNull() == "true"
            else -> items.firstOrNull().orEmpty()
        })
    }

    /** is_attribute_at_default; port 0 is the core's "unset", any other text counts, or a bad value would be hidden with it. */
    fun isDefault(rule: RouteRule): Boolean = get(rule) == default || !isFlag && values(rule).all {
        it.isBlank() || json == Json.PositiveNumber && it.trim() == "0"
    }

    /** What get_rule_json's loop writes, null for nothing; the view form keeps rule-set URLs, the config form takes their tags. */
    fun toJson(rule: RouteRule, forView: Boolean): Any? {
        if (isFlag) return if (json != Json.ByHand && get(rule) == true) true else null
        val items = JsonArray()
        for (value in values(rule)) {
            val text = value.trim()
            if (text.isEmpty()) continue
            items.add(when (json) {
                Json.Plain -> text
                Json.Number -> QtStrings.toInt(text)
                Json.PositiveNumber -> QtStrings.toInt(text).takeIf { it > 0 } ?: continue
                Json.RuleSets -> if (forView) text else RuleSets.tagFor(text)
                Json.ByHand -> continue
            })
        }
        return if (items.isEmpty()) null else if (isList) items else items[0]
    }
}
