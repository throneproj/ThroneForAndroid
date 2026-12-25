package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.SubscriptionOptions
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.Protocol
import io.nekohasekai.sagernet.outbound.Protocols
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * The filters of a subscription (SubscriptionFilter.cpp): name and type rules while a fetch is parsed, country rules
 * ([CountryRules]) after an IP test.
 */
internal object SubscriptionNameFilter {

    private const val FLAGS = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE

    /** FilterProtocols(), in the desktop's order; `type_exclude` stores their ids. */
    val PROTOCOLS: List<Protocol> = Protocols.ALL.filter { it.filterRank > 0 }.sortedBy { it.filterRank }

    /** Why [pattern] does not compile; null when it is blank or valid. */
    fun error(pattern: String): String? {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) return null
        return try {
            Pattern.compile(trimmed, FLAGS)
            null
        } catch (e: PatternSyntaxException) {
            e.description ?: e.message.orEmpty()
        }
    }

    /**
     * ImportFilter. A stored pattern that no longer compiles, an unknown protocol id or a bad country code is skipped
     * with a warning in the log, never read as matching everything.
     */
    class Filter(options: SubscriptionOptions, group: String) {
        private val include = compile(options.nameFilter, group)
        private val exclude = compile(options.nameExclude, group)
        private val types = HashSet<String>()
        val countries: CountryRules

        init {
            for (id in options.typeExclude) {
                if (PROTOCOLS.none { it.id == id }) {
                    // The desktop also lists types that never become a profile here.
                    if (Protocols.ALL.any { it.id == id && it.create == null }) continue
                    Logs.w("$group: " + app.getString(R.string.subs_filter_unknown_type, id))
                    continue
                }
                types.add(id)
                Protocols.ALL.filter { it.filterAs == id }.mapTo(types) { it.id }
            }
            val badCodes = ArrayList<String>()
            countries = CountryRules.parse(options.countryFilter, badCodes)
            if (badCodes.isNotEmpty()) {
                Logs.w("$group: " + app.getString(R.string.subs_filter_bad_countries, badCodes.joinToString(", ")))
            }
        }

        val active: Boolean get() = include != null || exclude != null || types.isNotEmpty() || countries.active

        /**
         * judge: the type first, then the exclusion, then the inclusion on the display name, then the exit [country]
         * an earlier test found ("" when unknown).
         */
        fun admits(type: String, country: String, name: () -> String): Boolean {
            if (type in types) return false
            if (include != null || exclude != null) {
                val display = name()
                if (exclude != null && exclude.matcher(display).find()) return false
                if (include != null && !include.matcher(display).find()) return false
            }
            return countries.accepts(country)
        }

        fun admits(outbound: Outbound, country: String): Boolean = admits(outbound.type, country) { outbound.displayName() }
    }

    private fun compile(pattern: String, group: String): Pattern? {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) return null
        return try {
            Pattern.compile(trimmed, FLAGS)
        } catch (e: PatternSyntaxException) {
            Logs.w("$group: " + app.getString(R.string.subs_filter_ignored, trimmed, e.description ?: e.message.orEmpty()))
            null
        }
    }
}
