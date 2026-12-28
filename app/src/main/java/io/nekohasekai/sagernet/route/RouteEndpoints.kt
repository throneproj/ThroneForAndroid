package io.nekohasekai.sagernet.route

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.routeEndpointInnerHops
import io.nekohasekai.sagernet.validation.vtr

/** Whether the rule sends the networks a VPN endpoint announces into it; it comes and goes with that endpoint. */
val RouteRule.isEndpointRule: Boolean get() = type == RuleType.ENDPOINT_PREFERRED_BY.id

/** endpointRuleTargets (RouteProfile.cpp): the profiles that get an endpoint rule, inner hops right after their endpoint. */
fun RouteProfile.endpointRuleTargets(profiles: ProfileProvider): List<Long> {
    val withHops = innerHopEndpointIds
    return endpointIds.flatMap { id -> if (id in withHops) listOf(id) + profiles.routeEndpointInnerHops(id) else listOf(id) }.distinct()
}

/** SyncEndpointRules (RouteProfile.cpp): one endpoint rule per target; those there keep their place, new ones go last. */
fun RouteProfile.syncEndpointRules(profiles: ProfileProvider) {
    if (is_raw) return
    val missing = endpointRuleTargets(profiles).toMutableSet()
    rules = rules.filterTo(ArrayList()) { !it.isEndpointRule || missing.remove(it.outbound_id) }
    for (id in missing) rules.add(RouteRule().apply {
        type = RuleType.ENDPOINT_PREFERRED_BY.id
        outbound_id = id
        name = endpointRuleName(id, profiles)
    })
}

/** RouteItem::syncEndpointRules: endpoint rules follow the names of their profiles, numbered where a rule has that name already. */
fun RouteProfile.nameEndpointRules(profiles: ProfileProvider) {
    val (endpoints, others) = rules.partition { it.isEndpointRule }
    val taken = others.mapTo(HashSet()) { it.name }
    for (rule in endpoints) {
        val base = endpointRuleName(rule.outbound_id, profiles)
        var name = base
        var n = 2
        while (!taken.add(name)) name = "$base (${n++})"
        rule.name = name
    }
}

/** InnerHopOwner (RouteEditorCommon.cpp): the endpoint that [id] is an inner hop of, null when it is an endpoint itself. */
fun RouteProfile.innerHopOwner(id: Long, profiles: ProfileProvider): Long? =
    if (id in endpointIds) null else innerHopEndpointIds.firstOrNull { it in endpointIds && id in profiles.routeEndpointInnerHops(it) }

private fun endpointRuleName(id: Long, profiles: ProfileProvider): String =
    vtr(R.string.route_endpoint_rule_name, profiles.get(id)?.displayName() ?: "#$id")
