package io.nekohasekai.sagernet.ui.route

import io.nekohasekai.sagernet.database.RouteManager
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonWriter
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.route.RouteShare
import io.nekohasekai.sagernet.route.RuleType
import io.nekohasekai.sagernet.route.isEndpointRule

/** Copies routing rules between profiles as the JSON of a share, which the desktop reads and writes too (RouteRulesPage.cpp). */
internal object RuleClipboard {

    /** [text] holds the rules of [rules]: those of an endpoint and those whose server is gone are left out. */
    class Export(val text: String, val rules: List<RouteRule>)

    /** The rules as last copied: JSON holds only the name of a rule's server, and several can share it. */
    @Volatile
    private var copied: List<RouteRule> = emptyList()

    /** Reads the servers' names, so call it off the main thread. */
    fun export(rules: List<RouteRule>): Export {
        val (array, kept) = share(rules.filterNot { it.isEndpointRule })
        return Export(JsonWriter.writeIndented(array).trim(), kept)
    }

    fun setCopied(export: Export) {
        copied = export.rules.map { it.copy() }
    }

    /** importFromClipboard: the rules in [text], none and no reason when it holds no rule in JSON. Call it off the main thread. */
    fun read(text: String): RouteShare.ImportedRules {
        val array = ruleArray(text)
        if (array.isEmpty()) return RouteShare.ImportedRules(emptyList(), "", emptyList())
        val last = copied
        if (last.isNotEmpty() && JsonWriter.write(share(last).first) == JsonWriter.write(array)) {
            return RouteShare.ImportedRules(last.map { it.copy() }, "", emptyList())
        }
        return RouteShare.parseRuleArray(array, RouteManager.profileIdResolver())
    }

    private fun share(rules: List<RouteRule>): Pair<JsonArray, List<RouteRule>> {
        val names = HashMap<Long, String?>()
        val array = JsonArray()
        val kept = rules.filter { rule ->
            val obj = RouteShare.ruleObject(rule) { id -> names.getOrPut(id) { RouteManager.profileName(id) } }
            if (obj != null) array.add(obj)
            obj != null
        }
        return array to kept
    }

    /** An endpoint's rule belongs to the endpoints of the profile it came from. */
    private fun ruleArray(text: String): JsonArray {
        // Rules picked out of a config come without brackets, often with the comma that followed them.
        var input = text.trim().removeSuffix(",")
        if (input.startsWith("{")) input = "[$input]"
        val out = JsonArray()
        for (item in JsonInput.parseValue(input) as? JsonArray ?: return out) {
            if (item is JsonObject && RuleType.ofToken(item.string("type")) == RuleType.ENDPOINT_PREFERRED_BY) continue
            out.add(item)
        }
        return out
    }
}
