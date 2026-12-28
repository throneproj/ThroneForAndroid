package io.nekohasekai.sagernet.route

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.OutboundFactory
import io.nekohasekai.sagernet.outbound.Protocols
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.canBeRouteEndpoint
import io.nekohasekai.sagernet.outbound.import.CoreSupport
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.types.Chain
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.vtr

/** The endpoints of a routing profile in its share: their profiles without keys and passwords (routeProfileEndpointToJson). */
object RouteEndpointShare {

    /**
     * What StripCredentials of each type clears in its exported JSON: secrets, what this device offers its network, and
     * paths on it. Only the types listed here are shared.
     */
    private val PRIVATE_KEYS: Map<String, List<String>> = mapOf(
        "chain" to emptyList(),
        "openvpn" to listOf(
            "username", "password", "static_key", "static_key_path", "otp_profile_id", "tls.client_key", "tls.client_key_path",
            "tls.control_wrap.key", "tls.control_wrap.key_path", "tls.certificate_path", "tls.client_certificate_path", "tls.crl_path",
        ),
        "openconnect" to listOf(
            "username", "password", "cookie", "otp_profile_id", "token", "form_entries.value", "tls.client_key", "tls.client_key_path",
            "tls.client_key_password", "tls.mca_key", "tls.mca_key_path", "tls.mca_key_password", "tls.certificate_authority_path",
            "tls.client_certificate_path", "tls.mca_certificate_path", "csd.wrapper_path", "hip.wrapper_path", "tncc.wrapper_path",
            "tncc.certificates.certificate_path",
        ),
        "ikev2" to listOf("pre_shared_key", "username", "password", "client_key", "eap_tls.client_key"),
        "sstp" to listOf("username", "password", "eap_tls.client_key", "tls.client_key", "tls.client_key_path"),
        "tailscale" to listOf("auth_key", "advertise_routes", "advertise_exit_node"),
        "netbird" to listOf("setup_key", "pre_shared_key"),
    )

    /** The endpoints of [p] that can be shared; the others are left out, their rules with them. */
    fun export(p: RouteProfile, profiles: ProfileProvider): JsonArray {
        val out = JsonArray()
        val withHops = p.innerHopEndpointIds
        for (id in p.endpointIds) exportEndpoint(id, id in withHops, profiles)?.let(out::add)
        return out
    }

    private fun exportEndpoint(id: Long, innerHops: Boolean, profiles: ProfileProvider): JsonObject? {
        if (!profiles.canBeRouteEndpoint(id)) return null
        val outbound = profiles.get(id) ?: return null
        val entry = jsonObjectOf("id" to id, "config" to (withoutSecrets(outbound) ?: return null))
        if (outbound is Chain) {
            val hops = JsonArray()
            for (hop in outbound.list) {
                val config = profiles.get(hop)?.takeIf { it !is Chain }?.let(::withoutSecrets) ?: return null
                hops.add(jsonObjectOf("id" to hop, "config" to config))
            }
            entry["hops"] = hops
        }
        if (innerHops) entry["inner_hops"] = true
        return entry
    }

    /** The ids that [endpoints], as [export] made them, give a rule of their own. */
    fun ruleTargets(endpoints: JsonArray): Set<Long> = endpoints.flatMapTo(HashSet()) { entry ->
        entry as JsonObject
        val hops = if (entry.bool("inner_hops")) entry.array("hops").map { (it as JsonObject).integer("id") } else emptyList()
        hops + entry.integer("id")
    }

    /** The exported JSON of [outbound] without its secrets, null for a type whose secrets are not known. */
    private fun withoutSecrets(outbound: Outbound): JsonObject? {
        val keys = PRIVATE_KEYS[outbound.type] ?: return null
        val json = outbound.exportToJson()
        for (key in keys) clear(json, key.split('.'))
        return json
    }

    /** Removes the member at [path], in every item where the path crosses a list, and the objects and lists this leaves empty. */
    private fun clear(value: JsonObject, path: List<String>) {
        val key = path.first()
        if (path.size == 1) {
            value.remove(key)
            return
        }
        val rest = path.drop(1)
        when (val inner = value[key]) {
            is JsonObject -> {
                clear(inner, rest)
                if (inner.isEmpty()) value.remove(key)
            }

            is JsonArray -> {
                val kept = JsonArray()
                for (item in inner) {
                    if (item is JsonObject) clear(item, rest)
                    if (item !is JsonObject || item.isNotEmpty()) kept.add(item)
                }
                if (kept.isEmpty()) value.remove(key) else value[key] = kept
            }
        }
    }

    /** routeProfileIdentityKey: the same for two profiles that differ only in name and secrets. */
    internal fun identityKey(outbound: Outbound): String {
        val json = withoutSecrets(outbound) ?: outbound.exportToJson()
        json.remove(if (json.contains("tag")) "tag" else "name")
        return json.toCompact()
    }
}

/**
 * The endpoints a shared routing profile brings (routeProfileEndpointsFromJson, RouteProfile.cpp): stored profiles with the
 * same settings, else [newProfiles] that [adopt] adds once the user agreed. A shared profile passes the checks of any
 * imported one, except that the keys and passwords it lacks are only a warning. It reads the database.
 */
class SharedEndpoints(entries: JsonArray, private val warnings: MutableList<String>) {
    private val ctx: BuildContext = SettingsMapper.buildContext()
    private val stored = StoredProfiles()
    private val added = ArrayList<Outbound>()
    private val addedKeys = HashMap<String, Long>()
    private val storedKeys = HashMap<String, Map<String, Long>>()

    /** The profiles in [added] go by [NEW_ID] and the ids below it until they are stored. */
    private val profiles = object : ProfileProvider by stored {
        override fun get(id: Long): Outbound? = if (id <= NEW_ID) added.getOrNull((NEW_ID - id).toInt()) else stored.get(id)
    }

    private val endpointIds = LinkedHashSet<Long>()
    private val innerHopIds = LinkedHashSet<Long>()

    /** The ids of the share, hops included, to the ones here. */
    private val localIds = HashMap<Long, Long>()

    val newProfiles: Int get() = added.size

    init {
        for (entry in entries) {
            // Older versions wrote a bare id, which says nothing on another device.
            if (entry is JsonObject) read(entry) else refuse("#$entry", vtr(R.string.endpoint_blocker_missing))
        }
    }

    /** The profile that takes the place of [sharedId] in endpoint rules, null when that endpoint was not taken over. */
    fun ruleTarget(sharedId: Long): Long? = localIds[sharedId]

    private fun read(entry: JsonObject) {
        val before = added.size
        val hops = HashMap<Long, Long>()
        for (hop in entry.array("hops")) {
            val shared = hop as? JsonObject ?: JsonObject()
            hops[shared.integer("id")] = take(shared.obj("config"), null) ?: return drop(before)
        }
        val id = take(entry.obj("config"), hops) ?: return drop(before)
        if (!profiles.canBeRouteEndpoint(id)) {
            refuse(profiles.get(id)?.displayTypeAndName().orEmpty(), vtr(R.string.route_endpoint_unusable))
            return drop(before)
        }
        endpointIds.add(id)
        if (entry.bool("inner_hops")) innerHopIds.add(id)
        localIds[entry.integer("id")] = id
        localIds.putAll(hops)
    }

    private fun drop(size: Int) {
        while (added.size > size) added.removeAt(added.lastIndex)
        addedKeys.values.removeAll { NEW_ID - it >= size }
    }

    /** routeProfileAdoptConfig: the profile for one shared config, null when it cannot be used; only a chain names [hops]. */
    private fun take(config: JsonObject, hops: Map<Long, Long>?): Long? {
        val type = config.string("type")
        val protocol = Protocols.find(type)
        val name = config.string("tag").ifEmpty { type }
        if (protocol?.create == null) return refuse(name, vtr(R.string.validation_hop_unsupported))
        // Only the chain of an endpoint itself has its hops translated to profiles here.
        if (protocol.refusal != 0 && (protocol.id != "chain" || hops == null)) return refuse(name, vtr(protocol.refusal))
        val outbound = OutboundFactory.newByType(type)
        val issues = ArrayList<Issue>()
        try {
            if (ParseDiag.scoped(issues) { outbound.parseFromJson(config) }) {
                val found = ArrayList<Issue>()
                outbound.stripForeignState(found)
                outbound.validate(found, ctx)
                CoreSupport.problem(outbound)?.let { found.addIssue(Severity.Error, "", it) }
                found.mapTo(issues) {
                    if (!lacksSecret(protocol.id, it)) it
                    else it.copy(severity = Severity.Warning, message = vtr(R.string.validation_route_endpoint_secrets, it.message))
                }
            } else if (!Validation.hasError(issues)) {
                issues.addIssue(Severity.Error, "", vtr(R.string.validation_import_unparsed))
            }
        } catch (e: RuntimeException) {
            issues.addIssue(Severity.Error, "", e.message ?: e.javaClass.simpleName)
        }
        if (outbound is Chain) {
            val here = outbound.list.map { hops?.get(it) ?: return refuse(outbound.displayTypeAndName(), vtr(R.string.chain_step_hop_missing)) }
            outbound.list = ArrayList(here)
        }
        val refused = Validation.hasError(issues)
        val key = RouteEndpointShare.identityKey(outbound)
        if (!refused) (addedKeys[key] ?: storedIds(protocol.id)[key])?.let { return it }
        for (issue in issues) {
            val text = if (issue.field.isEmpty()) issue.message else vtr(R.string.validation_route_issue, issue.field, issue.message)
            if (issue.severity == Severity.Error) refuse(outbound.displayTypeAndName(), text)
            else warnings.add(vtr(R.string.validation_route_endpoint_warning, outbound.displayTypeAndName(), text))
        }
        if (refused) return null
        added.add(outbound)
        return (NEW_ID - added.lastIndex).also { addedKeys[key] = it }
    }

    private fun refuse(name: String, reason: String): Long? {
        warnings.add(vtr(R.string.validation_route_endpoint_refused, name, reason))
        return null
    }

    /** routeProfileMatchLocal: the stored profiles of [type] by identity, the oldest of equal ones. */
    private fun storedIds(type: String): Map<String, Long> = storedKeys.getOrPut(type) {
        val ids = SagerDatabase.groupDao.allGroups().flatMap { SagerDatabase.proxyDao.getNamesByGroup(it.id) }
            .filter { Protocols.find(it.type)?.id == type }.map { it.id }
        ProfileManager.getProfiles(ids).sortedByDescending { it.id }.associate { RouteEndpointShare.identityKey(it.outbound) to it.id }
    }

    /** routeProfileStrippedSecret: whether [issue] is about a value the share leaves out. */
    private fun lacksSecret(type: String, issue: Issue): Boolean {
        if (issue.severity != Severity.Error) return false
        // The field also reports an unknown wrap type.
        if (issue.field == "tls.control_wrap.type") return type == "openvpn" && issue.value in CONTROL_WRAPS
        return issue.field in SECRET_FIELDS[type].orEmpty()
    }

    /** Adds [newProfiles] to group [groupId] and gives [profile], whose endpoint rules name [ruleTarget]s, its endpoints. */
    suspend fun adopt(profile: RouteProfile, groupId: Long) {
        val ids = LongArray(added.size)
        // A chain lists the ids its hops get.
        for (chains in listOf(false, true)) {
            val places = added.indices.filter { (added[it] is Chain) == chains }
            for (place in places) (added[place] as? Chain)?.let { chain -> chain.list = chain.list.mapTo(ArrayList()) { here(it, ids) } }
            ProfileManager.addProfileBatch(places.map { added[it] }, groupId).forEachIndexed { i, row -> ids[places[i]] = row.id }
        }
        profile.endpointIds = endpointIds.map { here(it, ids) }
        profile.innerHopEndpointIds = innerHopIds.map { here(it, ids) }
        for (rule in profile.rules) if (rule.isEndpointRule) rule.outbound_id = here(rule.outbound_id, ids)
        val now = StoredProfiles()
        profile.syncEndpointRules(now)
        profile.nameEndpointRules(now)
    }

    private fun here(id: Long, ids: LongArray): Long = if (id <= NEW_ID) ids[(NEW_ID - id).toInt()] else id

    private companion object {
        const val NEW_ID = -1_000_000L

        val CONTROL_WRAPS = setOf("tls_auth", "tls_crypt", "tls_crypt_v2")

        /** The fields whose checks fail for want of a secret; a restricted SSTP sign-in list can need the cleared account. */
        val SECRET_FIELDS = mapOf(
            "openvpn" to setOf("static_key", "tls.certificate", "tls.client_certificate"),
            "openconnect" to setOf("tls.client_certificate", "tls.mca_certificate"),
            "ikev2" to setOf("pre_shared_key", "username", "password", "client_key", "eap_tls.client_key"),
            "sstp" to setOf("username", "password", "auth_methods", "eap_tls.client_key", "tls.client_key"),
        )
    }
}
