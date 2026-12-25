package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.OutboundChecks
import io.nekohasekai.sagernet.outbound.Protocols
import io.nekohasekai.sagernet.outbound.common.upgradeXrayConfig
import io.nekohasekai.sagernet.outbound.config.MemberCheck
import io.nekohasekai.sagernet.outbound.config.isolateXrayConfig
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.types.Chain
import io.nekohasekai.sagernet.outbound.types.Custom
import io.throneproj.mobile.Mobile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Configs::CheckProfile (generate.cpp) in the :bg process: the core's CheckConfig on a profile's own build, for the
 * clean-ups, the tests, the scan's base profile and the members of an auto selector.
 */
object ProfileValidator : MemberCheck {

    /** Parallel core calls on the phone (the desktop uses 10 threads). */
    private const val PARALLELISM = 4

    /** [Unanswered]: the core could not be called (its library failed to load), which says nothing about the profile. */
    enum class Validity { Valid, Invalid, Unanswered }

    /**
     * A [Validity.Valid] with a [reason] fails for something outside the profile: the global fragment settings, or what
     * the core did not find ([refused]), a geo asset or the env section that only a start of the profile itself keeps.
     */
    class Verdict(@JvmField val validity: Validity, @JvmField val reason: String = "", val refused: Boolean = false)

    private val VALID = Verdict(Validity.Valid)

    /** [outbound] is neither a chain nor an auto selector. */
    fun check(outbound: Outbound, ctx: BuildContext, logLevel: String = DataStore.logLevel): Verdict {
        val xrayFullConfig = outbound.isXrayFullConfig()
        val viaXray = xrayFullConfig || outbound.isXray()
        val config = if (outbound is Custom && (xrayFullConfig || outbound.isFullConfig())) {
            outbound.configObject().also { if (it.isEmpty()) return Verdict(Validity.Invalid, "Custom full config is not valid JSON") }
        } else {
            val built = if (viaXray) outbound.buildXray(ctx) else outbound.buildChecked(ctx)
            if (!built.ok) {
                // It fails every fragmenting profile alike: "invalid" would delete them all.
                val ofSettings = built.error == OutboundChecks.fragmentSettingsError(ctx)
                return Verdict(if (ofSettings) Validity.Valid else Validity.Invalid, built.error)
            }
            jsonObjectOf((if (outbound.isEndpoint()) "endpoints" else "outbounds") to JsonArray.of(built.json))
        }
        val envDropped = xrayFullConfig && config.keys().any { it.equals("env", ignoreCase = true) }
        if (xrayFullConfig) {
            isolateXrayConfig(config)
            // Checked as buildOutboundChain runs it: Xray now refuses the legacy shapes this rewrites.
            upgradeXrayConfig(config)
        } else if (!viaXray) {
            config["log"] = jsonObjectOf("level" to logLevel)
        }
        val text = config.toCompact()
        return try {
            if (viaXray) Mobile.checkXrayConfig(text) else Mobile.checkConfig(text)
            VALID
        } catch (e: LinkageError) {
            Verdict(Validity.Unanswered, e.readableMessage)
        } catch (e: Exception) {
            val outside = envDropped || viaXray && XrayGeoAssets.isGeoError(e.readableMessage, text)
            Verdict(if (outside) Validity.Valid else Validity.Invalid, e.readableMessage, refused = outside)
        }
    }

    /** CheckProfiles: [check] on [items], the verdicts in their order; nothing more is asked once the core did not answer. */
    suspend fun <T> checkAll(items: List<T>, check: (T) -> Verdict): List<Verdict> = coroutineScope {
        val unanswered = AtomicBoolean()
        val permits = Semaphore(PARALLELISM)
        items.map { item ->
            async(Dispatchers.IO) {
                permits.withPermit {
                    if (unanswered.get()) Verdict(Validity.Unanswered)
                    else check(item).also { if (it.validity == Validity.Unanswered) unanswered.set(true) }
                }
            }
        }.awaitAll()
    }

    override fun rejected(members: List<Pair<Long, Outbound>>, ctx: BuildContext): Map<Long, String> {
        val logLevel = DataStore.logLevel
        val verdicts = runBlocking { checkAll(members) { (_, outbound) -> check(outbound, ctx, logLevel) } }
        // One member the core refuses would fail the whole start.
        return members.zip(verdicts).filter { (_, verdict) -> verdict.validity == Validity.Invalid || verdict.refused }
            .associate { (member, verdict) -> member.first to verdict.reason }
    }

    /**
     * The invalid ones of [profiles], without the chains that got another hop or an edited one meanwhile; null when the
     * core did not answer, so nothing may be removed.
     */
    suspend fun findInvalid(profiles: List<ProxyEntity>): Set<Long>? {
        val ctx = SettingsMapper.buildContext()
        val logLevel = DataStore.logLevel
        val chains = StoredProfiles(profiles).pathKeys(profiles.filter { it.isChain() }.map { it.id })
        val verdicts = checkAll(profiles) { validate(it, ctx, logLevel, HashSet()) }
        if (verdicts.any { it.validity == Validity.Unanswered }) return null
        val invalid = profiles.zip(verdicts).filter { (_, verdict) -> verdict.validity == Validity.Invalid }.map { it.first.id }
        val stored = StoredProfiles()
        return invalid.filterTo(HashSet()) { it !in chains || stored.pathKey(it) == chains[it] }
    }

    private fun validate(profile: ProxyEntity, ctx: BuildContext, logLevel: String, visiting: MutableSet<Long>): Verdict {
        val outbound = profile.outbound
        val verdict = when {
            // Auto selectors are planned by the generator; desktop-only types cannot be judged by this core: both are kept.
            profile.type == "autoselector" -> VALID
            outbound.invalid -> if (Protocols.find(profile.type)?.create == null) VALID else Verdict(Validity.Invalid, "Corrupted data")
            outbound is Chain -> validateHops(profile.id, outbound, ctx, logLevel, visiting)
            else -> check(outbound, ctx, logLevel)
        }
        if (verdict.reason.isNotEmpty()) {
            Logs.i("${if (verdict.validity == Validity.Invalid) "Invalid" else "Could not check"} ent ${profile.displayName()}: ${verdict.reason}")
        }
        return verdict
    }

    private fun validateHops(id: Long, chain: Chain, ctx: BuildContext, logLevel: String, visiting: MutableSet<Long>): Verdict {
        if (!visiting.add(id)) return Verdict(Validity.Invalid, "Invalid ent in chain: ID=$id")
        for (hopId in chain.list) {
            val hop = ProfileManager.getProfile(hopId) ?: return Verdict(Validity.Invalid, "Null ent in validator")
            val verdict = validate(hop, ctx, logLevel, visiting)
            if (verdict.validity == Validity.Unanswered) return verdict
            if (verdict.validity == Validity.Invalid) return Verdict(Validity.Invalid, "Invalid ent in chain: ID=$hopId")
        }
        visiting.remove(id)
        return VALID
    }
}
