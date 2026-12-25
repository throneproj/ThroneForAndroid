package io.nekohasekai.sagernet.bg.test

import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.ProfileValidator
import io.nekohasekai.sagernet.bg.XrayGeoAssets
import io.nekohasekai.sagernet.bg.proto.CoreConfig
import io.nekohasekai.sagernet.bg.proto.CoreConfigs
import io.nekohasekai.sagernet.bg.proto.applyTo
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.completeWith
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.outbound.config.Fault
import io.nekohasekai.sagernet.outbound.config.GeneratedConfig
import io.nekohasekai.sagernet.outbound.config.PortLease
import io.nekohasekai.sagernet.outbound.config.Refusal
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.types.Custom
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.TestRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** kTestBatchSize (TestRunner.cpp:21): profiles per test build. */
internal const val TEST_BATCH_SIZE = 100

/**
 * Probes of one batch running at once (the desktop pool allows 10). Every probe is a whole sing-box, plus Xray when
 * needed, next to the running VPN instance in :bg, and a custom full config brings its own DNS, routes and rule-sets:
 * three keeps the peak around a few hundred MB on 2-4 GB phones while slow probes still overlap.
 */
internal const val MAX_PARALLEL_PROBES = 3

/** probe.ErrTestAborted: the core's text for a tag a stop kept from starting. */
internal const val ERROR_ABORTED = "test aborted"

internal const val ERROR_NO_RESULT = "no result"

/** The [error] of a core test. A stop breaks off the running ones too, which older cores report with errors of their own. */
internal fun testError(error: String?, stopped: Boolean): String =
    if (stopped && !error.isNullOrEmpty()) ERROR_ABORTED else error.orEmpty()

/** Core handlers run on Go threads, where an escaping exception would take the process down. */
internal inline fun guarded(block: () -> Unit) {
    try {
        block()
    } catch (e: Throwable) {
        Logs.w(e)
    }
}

/**
 * One core test of a test build (TestRunner::Target): the shared box over its candidates' tags, or a custom full
 * config measured through its default outbound.
 */
internal class TestProbe private constructor(
    private val core: CoreConfig,
    private val tagToProfileId: Map<String, Long>,
    private val fullConfigProfileId: Long,
) {
    val profileIds: List<Long> =
        if (fullConfigProfileId > 0) listOf(fullConfigProfileId) else tagToProfileId.values.toList()

    /** A full config reports its default outbound's tag, which stands for its profile (resolveEntID's fallback). */
    fun profileOf(tag: String?): Long? =
        if (fullConfigProfileId > 0) fullConfigProfileId else tag?.let { tagToProfileId[it] }

    /** The tags the test build gave the profiles [ids] in the shared box. */
    fun tagsOf(ids: Set<Long>): List<String> = tagToProfileId.filterValues { it in ids }.keys.toList()

    /** Whether a full config opens a cache file. */
    private val cached = fullConfigProfileId > 0 &&
        JsonInput.parseObject(core.coreConfig).obj("experimental").obj("cache_file").bool("enabled")

    /** What its core test reports, the shared box's candidates or the full config's default outbound, and the cache file. */
    fun tags(): List<String> = when {
        fullConfigProfileId <= 0 -> tagToProfileId.keys.toList()
        cached -> listOf(TestTags.defaultOutbound(core.coreConfig), TestTags.CACHE_FILE)
        else -> listOf(TestTags.defaultOutbound(core.coreConfig))
    }

    fun request(): TestRequest = TestRequest().apply {
        // The config's own cache file has what the user chose in its selectors, but the service's box may hold it.
        val busy = DataStore.serviceState.let { it.canStop || it == BaseService.State.Stopping }
        (if (cached && busy) withCacheFile("test.db") else core).applyTo(this)
        useDefaultOutbound = fullConfigProfileId > 0
    }

    private fun withCacheFile(path: String): CoreConfig {
        val config = JsonInput.parseObject(core.coreConfig)
        config.obj("experimental").obj("cache_file")["path"] = path
        return core.copy(coreConfig = config.toCompact())
    }

    companion object {
        /** The probes of a build (TestRunner.cpp:357-373); the shared box goes first, it carries most of the batch. */
        fun plan(generated: GeneratedConfig): List<TestProbe> = buildList {
            if (generated.outboundTags.isNotEmpty()) {
                add(TestProbe(CoreConfig.from(generated), generated.tagToProfileId, -1L))
            }
            for ((id, config) in generated.fullConfigs) add(TestProbe(CoreConfig(coreConfig = config), emptyMap(), id))
        }
    }
}

/**
 * Starts one core test and suspends until the core reports it done; throws when the probe box cannot be built. A stop
 * landing while the test starts may have re-armed the core's test context before the test took it, so it is repeated.
 */
internal suspend fun TestSession.awaitCore(start: (done: () -> Unit) -> Unit) {
    suspendCancellableCoroutine<Unit> { continuation ->
        start { continuation.completeWith(Result.success(Unit)) }
        if (cancelled) Mobile.stopTests()
    }
}

/**
 * One URL, IP or service result; [measured] is false for what the core never measured (skip, stop, probe failure).
 * [latency] is a [ProxyEntity.latency] code; a later URL result of a profile replaces the one before. [service] is the
 * `profiles.service_checks` document of a service check, "" when there is nothing to store.
 */
internal class ProbeResult(
    @JvmField val profileId: Long,
    @JvmField val latency: Int = 0,
    @JvmField val ip: String = "",
    @JvmField val country: String = "",
    @JvmField val error: String = "",
    @JvmField val measured: Boolean = true,
    @JvmField val service: String = "",
)

/**
 * What the build of [profiles] must leave out: the custom Xray full configs among them first get the geo assets their
 * rules read, then the core's check, as one config that cannot start takes the whole probe box down with it. A missing
 * asset leaves its profile unmeasured, never failed: it says nothing about the server, and failed results feed
 * auto_clear_unavailable.
 */
internal suspend fun TestSession.screenXrayFullConfigs(profiles: List<ProxyEntity>): Map<Long, Refusal> {
    val candidates = profiles.filter { it.outbound.isXrayFullConfig() }
    if (candidates.isEmpty() || cancelled) return emptyMap()
    val excluded = LinkedHashMap<Long, Refusal>()
    val needs = withContext(Dispatchers.IO) {
        candidates.associate { it.id to XrayGeoAssets.needed(listOf((it.outbound as Custom).config)) }
    }
    val missing = withContext(Dispatchers.IO) { XrayGeoAssets.missing(needs.values.flatten().toSet()) }
    val failures = if (missing.isEmpty()) emptyMap<String, String>() else ensureAssets(missing)
    for ((id, files) in needs) files.firstNotNullOfOrNull { failures[it] }?.let { excluded[id] = Refusal(it) }
    if (cancelled) return excluded
    val checked = candidates.filter { it.id !in excluded }
    val ctx = SettingsMapper.buildContext()
    for ((profile, verdict) in checked.zip(ProfileValidator.checkAll(checked) { ProfileValidator.check(it.outbound, ctx) })) {
        if (verdict.reason.isEmpty()) continue
        excluded[profile.id] = if (verdict.validity == ProfileValidator.Validity.Invalid) {
            Refusal("Invalid Xray ent ${profile.outbound.name}: ${verdict.reason}", Fault.Profile)
        } else {
            Refusal(XrayGeoAssets.describeFailure(verdict.reason, profile.displayName())?.also(::warn) ?: verdict.reason)
        }
    }
    return excluded
}

/**
 * A custom Xray outbound, and a full config that is a group's front proxy, read geo assets too; a failure is left to
 * the core, which fails the profiles that need the file, and the session leaves them unmeasured.
 */
internal suspend fun TestSession.ensureSharedXrayAssets(generated: GeneratedConfig) {
    val xrayConfigs = listOfNotNull(generated.xrayConfig) + generated.xrayFullConfigs
    if (xrayConfigs.isEmpty() || cancelled) return
    val missing = withContext(Dispatchers.IO) { XrayGeoAssets.missing(XrayGeoAssets.needed(xrayConfigs)) }
    if (missing.isNotEmpty()) ensureAssets(missing)
}

/**
 * runLatencyGroup (TestRunner.cpp:307-406) for URL, IP and service tests: batches of [batchSize] profiles, one test
 * build each, its probes at most [MAX_PARALLEL_PROBES] at a time; results are reported in arrival order, a chunk per
 * wake-up.
 */
internal abstract class LatencySweep(protected val session: TestSession) {

    protected open val batchSize: Int get() = TEST_BATCH_SIZE

    /** Starts the core test of [probe]; [emit] and [done] are called on Go threads. */
    protected abstract fun start(probe: TestProbe, emit: (ProbeResult) -> Unit, done: () -> Unit)

    /** Persists the measured results and reports every one. */
    protected abstract fun report(results: List<ProbeResult>)

    /** A candidate the generator rejected (BuildTestConfig: "Skipping invalid config"). */
    protected abstract fun invalid(profileId: Long, reason: String): ProbeResult

    private fun skipped(profileId: Long, skip: Refusal): ProbeResult =
        if (skip.fault == Fault.Profile) invalid(profileId, skip.text)
        else ProbeResult(profileId, error = skip.text, measured = false)

    suspend fun run(profiles: List<ProxyEntity>) {
        for (slice in profiles.chunked(batchSize)) {
            if (session.cancelled) break
            runBatch(slice)
        }
    }

    private suspend fun runBatch(batch: List<ProxyEntity>) = coroutineScope {
        val excluded = session.screenXrayFullConfigs(session.beginBatch(batch.map { it.id }))
        session.logSkipped(excluded)
        if (excluded.isNotEmpty()) report(excluded.map { (id, skip) -> skipped(id, skip) })
        val ids = batch.map { it.id }.filter { it !in excluded }
        if (ids.isEmpty()) return@coroutineScope
        val results = Channel<ProbeResult>(Channel.UNLIMITED)
        val gate = Semaphore(MAX_PARALLEL_PROBES)
        launch {
            try {
                runBuild(ids, batch, results, gate)
            } finally {
                results.close()
            }
        }
        while (true) {
            val chunk = arrayListOf(results.receiveCatching().getOrNull() ?: break)
            while (true) chunk.add(results.tryReceive().getOrNull() ?: break)
            report(chunk)
        }
    }

    /**
     * One test build over [ids] and its probes. A probe of several profiles whose box cannot start (one config that
     * fails takes the others down) is split in halves, each built and run on its own, down to the profile at fault; a
     * probe holds its [TestTags], then a [gate] permit, only while it runs, so the halves never wait on what their
     * parent holds. The halves' tags never meet; full configs that share a default outbound tag or open a cache file
     * take turns, and since the tags come first, one waiting for its turn holds no permit.
     */
    private suspend fun runBuild(
        ids: List<Long>,
        batch: List<ProxyEntity>,
        results: Channel<ProbeResult>,
        gate: Semaphore,
    ) {
        // The probe boxes bind the bridge ports late; leased until they and the halves' builds are over.
        val ports = PortLease()
        try {
            val generated = try {
                CoreConfigs.buildTest(ids, ports)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                GeneratedConfig.failure(e.readableMessage)
            }
            if (!generated.ok) {
                val error = generated.error ?: "config generation failed"
                Logs.w("Failed to build test config for batch: $error")
                ids.forEach { results.trySend(ProbeResult(it, error = error, measured = false)) }
                return
            }
            for ((id, skip) in generated.skipped) results.trySend(skipped(id, skip))
            session.logSkipped(generated.skipped)
            session.ensureSharedXrayAssets(generated)
            coroutineScope {
                for (probe in TestProbe.plan(generated)) launch {
                    val failure = TestTags.holding(probe.tags()) {
                        gate.withPermit { runProbe(probe, results) }
                    } ?: return@launch
                    val profileIds = probe.profileIds
                    if (profileIds.size > 1 && !session.cancelled) {
                        Logs.w("Test probe of ${profileIds.size} profiles could not start, testing it in halves: $failure")
                        val half = (profileIds.size + 1) / 2
                        launch { runBuild(profileIds.subList(0, half), batch, results, gate) }
                        launch { runBuild(profileIds.subList(half, profileIds.size), batch, results, gate) }
                    } else {
                        for (id in profileIds) {
                            val name = batch.firstOrNull { it.id == id }?.let { TestSession.displayNameOf(it) }.orEmpty()
                            results.trySend(ProbeResult(id, error = session.startFailure(name, failure), measured = false))
                        }
                    }
                }
            }
        } finally {
            ports.close()
        }
    }

    /** Runs [probe] and reports its profiles; the core's error, nothing reported, when its box could not start. */
    private suspend fun runProbe(probe: TestProbe, results: Channel<ProbeResult>): String? {
        val reported: MutableSet<Long> = ConcurrentHashMap.newKeySet()
        val emit: (ProbeResult) -> Unit = {
            reported.add(it.profileId)
            results.trySend(it)
        }
        if (session.cancelled) {
            probe.profileIds.forEach { emit(ProbeResult(it, error = ERROR_ABORTED, measured = false)) }
            return null
        }
        try {
            session.awaitCore { done -> start(probe, emit, done) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w("Test probe failed to start: ${e.readableMessage}")
            return e.readableMessage
        }
        for (id in probe.profileIds) if (id !in reported) emit(ProbeResult(id, error = ERROR_NO_RESULT, measured = false))
        return null
    }
}
