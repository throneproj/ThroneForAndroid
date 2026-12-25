package io.nekohasekai.sagernet.bg.test

import android.database.SQLException
import android.os.RemoteException
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SpeedTestSettings
import io.nekohasekai.sagernet.aidl.ITestSessionCallback
import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.bg.XrayGeoAssets
import io.nekohasekai.sagernet.bg.proto.SpeedTestSnapshot
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.GroupSort
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SortInput
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.SpeedTestResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * One test sweep (TestRunner's session): resolves the profiles, runs the kind's runner, persists every result as it
 * lands (desktop result codes) and streams it to [client], shows the progress notification, and after a URL sweep that
 * ran to the end clears the unavailable profiles of the tested groups with `auto_clear_unavailable`. A URL failure
 * while the local network was down or changed is stored as [ProxyEntity.LATENCY_INCONCLUSIVE], never unavailable.
 */
internal class TestSession(
    val id: Int,
    val spec: TestSpec,
    client: ITestSessionCallback?,
    /** Gets each URL result once stored (TestRunner's ResultHook); set for auto-selector ranking. */
    private val onUrlStored: ((ProxyEntity) -> Unit)? = null,
) {

    /** The spec's values, else the desktop settings. */
    class Options(spec: TestSpec) {
        val url: String = spec.url.ifBlank { DataStore.testUrl }
        val timeoutMs: Int = spec.timeoutMs.takeIf { it > 0 } ?: DataStore.urlTestTimeoutMs
        val concurrency: Int = spec.concurrency.takeIf { it > 0 } ?: DataStore.testConcurrent
        // The removed "Only country" mode (4) runs as FULL, as on the desktop.
        val speedMode: Int = (spec.speedMode.takeIf { it >= 0 } ?: DataStore.speedTestMode)
            .takeIf { it in SpeedTestSettings.FULL..SpeedTestSettings.SIMPLE_DOWNLOAD } ?: SpeedTestSettings.FULL
        val speedTimeoutMs: Int = spec.speedTimeoutMs.takeIf { it > 0 } ?: DataStore.speedTestTimeoutMs
        val simpleDlUrl: String = spec.simpleDlUrl.ifBlank { DataStore.simpleDlUrl }

        /** The IP test's `exit_lookup_provider` id; "" or "auto" lets the core try several. */
        val ipProvider: String = DataStore.exitLookupProvider
    }

    /** The kind of the sweep that runs: [spec]'s, or the step's once a compound session began one. */
    @Volatile
    private var stepKind = spec.kind

    val kind: Int get() = stepKind

    val options by lazy { Options(spec) }

    /** A compound session's tested profiles by group, whose kept sorts move once it ends, by test result and traffic. */
    @Volatile
    private var compoundByResult: Map<Long, List<Long>> = emptyMap()

    @Volatile
    private var compoundByTraffic: Map<Long, List<Long>> = emptyMap()

    @Volatile
    var cancelled = false
        private set

    /** The engine's handle on the running sweep, cancelled when a stop does not wind it down in time. */
    @Volatile
    var job: Job? = null

    @Volatile
    private var client: ITestSessionCallback? = client

    /**
     * URL results stored as no-network (TestRunner's inconclusive_), counted in the log once the sweep ends; a Connect
     * OK verdict takes its profile out.
     */
    private val inconclusiveIds: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** The sweep ran to its end: it was neither stopped nor failed. */
    @Volatile
    var completed = false
        private set

    @Volatile
    var total = 0
        private set

    private val done = AtomicInteger()
    private val ok = AtomicInteger()
    private val failed = AtomicInteger()

    val doneCount: Int get() = done.get()
    val okCount: Int get() = ok.get()
    val failedCount: Int get() = failed.get()

    private val notification = TestNotification(this)

    /** Geo asset downloads that failed in this session, by file: each is tried once per session. */
    private val assetFailures = ConcurrentHashMap<String, String>()

    /** Why profiles were left untested for a geo asset, shown as a warning once the session ends. */
    private val assetProblems: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The profiles under test by id, for the names in the log. */
    @Volatile
    private var tested: Map<Long, ProxyEntity> = emptyMap()

    /** stop(): the core cancels the tests in flight, the sweep starts nothing new. */
    fun stop() {
        cancelled = true
        Mobile.stopTests()
    }

    suspend fun run() {
        notification.start()
        try {
            coroutineScope {
                val refresher = launch { notification.refreshLoop() }
                try {
                    if (spec.testCurrent) runCurrent() else runProfiles()
                    completed = !cancelled
                } finally {
                    refresher.cancel()
                }
            }
        } catch (e: CancellationException) {
            stop()
            throw e
        } catch (e: Exception) {
            Logs.w(e)
        } finally {
            repositionTested()
            notification.finish(assetProblems)
            notifyClient { it.onDone(id, cancelled) }
        }
    }

    /** TestRunner.cpp: kept sorts move once the run is over, so rows do not jump while results stream in. */
    private fun repositionTested() {
        if (spec.kind == TestSpec.KIND_COMPOUND) {
            GroupSort.repositionLater(compoundByResult, SortInput.TEST_RESULT)
            GroupSort.repositionLater(compoundByTraffic, SortInput.TRAFFIC)
            return
        }
        // the running connection's URL and IP results are shown, never stored; no sort reads a service check
        if (spec.testCurrent && kind != TestSpec.KIND_SPEED || kind == TestSpec.KIND_SERVICE) return
        val changed = tested.values.groupBy({ it.groupId }, { it.id })
        GroupSort.repositionLater(changed, SortInput.TEST_RESULT)
        // A speed test also credits the traffic it moved.
        if (kind == TestSpec.KIND_SPEED) GroupSort.repositionLater(changed, SortInput.TRAFFIC)
    }

    /**
     * Downloads what of [files] is missing, the progress in the notification; returns the files still missing with the
     * reason (a file that already failed in this session is not tried again).
     */
    suspend fun ensureAssets(files: Collection<String>): Map<String, String> {
        val failures = LinkedHashMap<String, String>()
        val pending = ArrayList<String>()
        for (file in files) {
            val known = assetFailures[file]
            if (known != null) failures[file] = known else pending.add(file)
        }
        if (pending.isEmpty()) return failures
        val fresh = try {
            XrayGeoAssets.ensure(pending, abort = { cancelled }) { notification.asset(XrayGeoAssets.progressText(it)) }
        } finally {
            notification.asset("")
        }
        for ((file, error) in fresh) {
            if (cancelled) {
                failures[file] = ERROR_ABORTED
            } else {
                assetFailures[file] = error
                failures[file] = error
                assetProblems.add(error)
            }
        }
        return failures
    }

    /** A profile left untested for a geo asset, for the warning at the end. */
    fun assetProblem(message: String) {
        assetProblems.add(message)
    }

    /** The core's error for a probe of [profileName] that could not start, a geo asset problem in words. */
    fun startFailure(profileName: String, error: String): String =
        XrayGeoAssets.describeFailure(error, profileName)?.also(::assetProblem) ?: error

    /** The core errors whose geo warning was given: one per Xray full config that did not start. */
    private val geoNotices: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * The core fails every profile dialing an Xray full config that did not start with that config's error; a missing
     * geo asset says nothing about the server, so such a result is left unmeasured and the asset warned about once.
     */
    private fun geoFailure(profileId: Long, error: String): String? {
        if (error.isEmpty()) return null
        val name = tested[profileId]?.let(::displayNameOf).orEmpty()
        val described = XrayGeoAssets.describeFailure(error, name) ?: return null
        if (geoNotices.add(error)) assetProblem(described)
        return described
    }

    private fun screenGeo(results: List<ProbeResult>): List<ProbeResult> = results.map { result ->
        val described = if (result.measured && !result.connectOnly) geoFailure(result.profileId, result.error) else null
        if (described == null) result else ProbeResult(result.profileId, error = described, measured = false)
    }

    // A VPN tunnel verdict can supersede an earlier failure for the same profile.
    private var lastUrlResult: ProbeResult? = null

    /** Single profile sweep for the stats bar, without panel notifications or automatic deletion. */
    suspend fun runSingleUrl(): Int? {
        val profile = resolve().singleOrNull() ?: return null
        tested = mapOf(profile.id to profile)
        UrlTestRunner(this).run(listOf(profile))
        val result = lastUrlResult ?: error(ERROR_NO_RESULT)
        if (!result.measured && isSkipReason(result.error)) return null
        if (result.measured) repositionTested()
        if (result.error.isNotEmpty() && !result.connectOnly && !result.inconclusive) error(result.error)
        return latencyCode(result)
    }

    private suspend fun runProfiles() {
        val profiles = resolve()
        tested = profiles.associateBy { it.id }
        if (notification.scope.isBlank()) {
            notification.scope = profiles.firstOrNull()?.let { GroupRepo.get(it.groupId)?.displayName() }.orEmpty()
        }
        started(profiles.size)
        when (kind) {
            TestSpec.KIND_URL -> {
                UrlTestRunner(this).run(profiles)
                // Ranking never deletes the selector's members.
                if (!cancelled && onUrlStored == null) clearUnavailable(autoClearable(profiles))
                logInconclusive()
            }

            TestSpec.KIND_IP -> IpTestRunner(this).run(profiles)
            TestSpec.KIND_SPEED -> SpeedTestRunner(this).run(profiles)
            TestSpec.KIND_SERVICE -> ServiceTestRunner(this).runChecks(profiles)
            TestSpec.KIND_COMPOUND -> runCompound(profiles)
        }
    }

    /**
     * runCompoundTests (TestRunner.cpp): each step tests only the profiles the one before passed, judged by the results
     * stored since the step began; the URL step's unavailable profiles are deleted once the run is over.
     */
    private suspend fun runCompound(profiles: List<ProxyEntity>) {
        if (profiles.isEmpty()) return
        compoundRefusal(profiles.size)?.let {
            Logs.w(it)
            return
        }
        var passed = profiles
        val clearable = ArrayList<Long>()
        if (spec.compoundUrl) {
            val since = epochSeconds()
            beginStep(TestSpec.KIND_URL, passed)
            UrlTestRunner(this).run(passed)
            compoundByResult = byGroup(passed)
            val stopped = cancelled
            val autoClear: Set<Long> =
                if (stopped || spec.compoundRemoveUnavailable) emptySet() else autoClearable(passed).toHashSet()
            val working = ArrayList<ProxyEntity>()
            for (profile in stored(passed)) {
                // A profile whose batch failed to build keeps an older verdict.
                if (profile.latencyAt < since) continue
                if (profile.isWorking()) {
                    working.add(profile)
                } else if (!stopped && profile.isUnavailable() &&
                    (spec.compoundRemoveUnavailable || profile.id in autoClear)
                ) {
                    clearable.add(profile.id)
                }
            }
            Logs.i(app.getString(R.string.compound_test_url_passed, working.size, passed.size))
            passed = working
        }
        if (spec.compoundServices && !cancelled && passed.isNotEmpty()) {
            if (passed.size > TestSpec.SERVICE_MAX_PROFILES) {
                Logs.i(app.getString(R.string.compound_test_fastest, TestSpec.SERVICE_MAX_PROFILES, passed.size))
                passed = passed.sortedBy { if (it.latency > 0) it.latency else Int.MAX_VALUE }
                    .take(TestSpec.SERVICE_MAX_PROFILES)
            }
            beginStep(TestSpec.KIND_SERVICE, passed)
            val since = epochSeconds()
            val checked = ServiceTestRunner(this, spec.compoundServiceIds).runChecks(passed)
            var reached = emptyList<ProxyEntity>()
            if (checked.isNotEmpty()) {
                reached = stored(passed).filter { ServiceTestRunner.reaches(it.serviceChecks, checked, since) }
                Logs.i(app.getString(R.string.compound_test_services_passed, reached.size, passed.size))
            }
            passed = reached
        }
        if (spec.compoundSpeed && !cancelled && passed.isNotEmpty()) {
            beginStep(TestSpec.KIND_SPEED, passed)
            SpeedTestRunner(this).run(passed)
            val speedTested = byGroup(passed)
            // A speed-tested profile was URL-tested too whenever the URL step ran.
            if (!spec.compoundUrl) compoundByResult = speedTested
            compoundByTraffic = speedTested
        }
        logInconclusive()
        clearUnavailable(clearable)
        Logs.i(app.getString(R.string.compound_test_finished))
    }

    /** Why runCompoundTests refuses the plan up front, null when it runs. */
    private fun compoundRefusal(count: Int): String? = when {
        !spec.compoundUrl && !spec.compoundServices && !spec.compoundSpeed -> "Compound test: no step is selected"
        spec.compoundServices && spec.compoundServiceIds.isEmpty() -> app.getString(R.string.compound_test_no_services)
        // Without a URL test first, every profile goes on to the service check.
        spec.compoundServices && !spec.compoundUrl && count > TestSpec.SERVICE_MAX_PROFILES ->
            app.getString(R.string.service_check_too_many, TestSpec.SERVICE_MAX_PROFILES)

        else -> null
    }

    /** A compound session's next step over [profiles]: the client re-seeds its rows and the counters start over. */
    private fun beginStep(kind: Int, profiles: List<ProxyEntity>) {
        stepKind = kind
        tested = profiles.associateBy { it.id }
        done.set(0)
        ok.set(0)
        failed.set(0)
        val ids = LongArray(profiles.size) { profiles[it].id }
        notifyClient { it.onStep(id, kind, ids) }
        started(profiles.size)
    }

    /** The stored rows of [profiles], in their order, with the results the last step saved. */
    private fun stored(profiles: List<ProxyEntity>): List<ProxyEntity> {
        val rows = ProfileManager.getProfiles(profiles.map { it.id }).associateBy { it.id }
        return profiles.mapNotNull { rows[it.id] }
    }

    private fun byGroup(profiles: List<ProxyEntity>): Map<Long, List<Long>> =
        profiles.groupBy({ it.groupId }, { it.id })

    private fun epochSeconds(): Long = System.currentTimeMillis() / 1000

    private fun logInconclusive() {
        val inconclusive = inconclusiveIds.size
        if (inconclusive > 0) {
            Logs.w(app.resources.getQuantityString(R.plurals.test_inconclusive, inconclusive, inconclusive))
        }
    }

    private suspend fun runCurrent() {
        started(1)
        val running = CoreRuntime.running
        running?.let { ProfileManager.getProfile(it.profileId) }?.let { tested = mapOf(it.id to it) }
        when (kind) {
            TestSpec.KIND_URL -> UrlTestRunner(this).runCurrent(running)
            TestSpec.KIND_SPEED -> SpeedTestRunner(this).runCurrent(running)
            TestSpec.KIND_SERVICE -> ServiceTestRunner(this).runCurrent(running)
            else -> reportIp(
                listOf(
                    ProbeResult(
                        running?.profileId ?: 0L,
                        error = app.getString(R.string.test_engine_ip_current_unsupported),
                        measured = false,
                    )
                )
            )
        }
    }

    /** The requested profiles that exist, in order, without auto-selectors (withoutAutoSelectors, TestRunner.cpp:25-35). */
    private fun resolve(): List<ProxyEntity> {
        val ids = spec.profileIds.distinct()
        val rows = ProfileManager.getProfiles(ids).associateBy { it.id }
        return ids.mapNotNull { rows[it] }.filter { it.type != TYPE_AUTO_SELECTOR }
    }

    private fun started(count: Int) {
        total = count
        notifyClient { it.onStarted(id, kind, count) }
        notification.changed()
    }

    /** TestRunner::runLatencyGroup: the tested profiles of the groups with `auto_clear_unavailable`. */
    private fun autoClearable(profiles: List<ProxyEntity>): List<Long> =
        byGroup(profiles).flatMap { (groupId, ids) ->
            if (GroupRepo.get(groupId)?.autoClearUnavailable == true) ids else emptyList()
        }

    /** Deletes those of [clearable] that are unavailable; the running one stays. */
    private suspend fun clearUnavailable(clearable: List<Long>) {
        if (clearable.isEmpty()) return
        val unavailable = try {
            clearable.chunked(ProfileManager.CHUNK).flatMap { ids ->
                SagerDatabase.proxyDao.getWithoutData(ids).filter { it.isUnavailable() }.map { it.id }
            }
        } catch (e: SQLException) {
            Logs.w(e)
            return
        }
        if (unavailable.isEmpty()) return
        Logs.i("URL test finished, clearing ${unavailable.size} unavailable profiles")
        ProfileManager.batchDeleteProfiles(unavailable, stopRunning = false)
    }

    // ------------------------------------------------------------------------------------------------ results

    /**
     * The URL result loop of runUrlProbe (TestRunner.cpp:385-417); the callback carries the latency code as stored. A
     * no-network result is stored without [onUrlStored], so a ranking sweep does not count it as measured. A Connect OK
     * verdict turns the failure, or the no-network result, its profile already reported into a success.
     */
    fun reportUrl(probed: List<ProbeResult>) {
        val results = screenGeo(probed)
        val stored = ArrayList<ProxyEntity>()
        persist(results) {
            val profile = ProfileManager.saveUrlTestResult(
                it.profileId, it.latency, it.error, it.connectOnly, it.inconclusive,
            )
            if (profile != null && !it.inconclusive) stored.add(profile)
        }
        val hook = onUrlStored
        // A failing hook must not end the session, whose other results are still to come.
        if (hook != null) for (profile in stored) runCatching { hook(profile) }.onFailure { Logs.w(it) }
        for (result in results) {
            lastUrlResult = result
            val latency = if (result.measured) latencyCode(result) else 0
            when {
                result.inconclusive -> {
                    inconclusiveIds.add(result.profileId)
                    counted(false, false)
                }

                result.connectOnly -> {
                    if (!inconclusiveIds.remove(result.profileId)) failed.decrementAndGet()
                    ok.incrementAndGet()
                    notification.changed()
                }

                else -> counted(ProxyEntity.isWorking(latency), ProxyEntity.isUnavailable(latency))
            }
            if (ProxyEntity.isUnavailable(latency)) Logs.w("[${nameOf(result.profileId)}] test error: ${result.error}")
            notifyClient { it.onUrlResult(result.profileId, latency, if (result.connectOnly) "" else result.error) }
        }
    }

    /** The running connection's URL test is shown, never stored; its error is logged (mainwindow_view.cpp:446-448). */
    fun reportCurrentUrl(result: ProbeResult) {
        if (result.error.isNotEmpty()) Logs.w("UrlTest error: ${result.error}")
        val latency = latencyCode(result)
        counted(ProxyEntity.isWorking(latency), ProxyEntity.isUnavailable(latency))
        notifyClient { it.onUrlResult(result.profileId, latency, if (result.connectOnly) "" else result.error) }
    }

    /** applyIpResult (TestRunner.cpp:144-157). */
    fun reportIp(probed: List<ProbeResult>) {
        val results = screenGeo(probed)
        persist(results) { ProfileManager.saveIpTestResult(it.profileId, it.ip, it.country, it.error) }
        for (result in results) {
            val success = result.measured && result.error.isEmpty()
            val failure = result.measured && !success && !ProxyEntity.isTestAborted(result.error)
            counted(success, failure)
            if (failure) Logs.w("[${nameOf(result.profileId)}] IP test error: ${result.error}")
            val error = if (result.measured) result.error else notMeasured(result.error)
            notifyClient {
                it.onIpResult(
                    result.profileId, if (success) result.ip else "", if (success) result.country else "", error,
                )
            }
        }
    }

    /** applyServiceResult (TestRunner.cpp:232-242): an aborted check stores nothing and keeps the previous one. */
    fun reportService(probed: List<ProbeResult>) {
        val results = screenGeo(probed)
        persist(results) { if (it.service.isNotEmpty()) ProfileManager.saveServiceResult(it.profileId, it.service) }
        for (result in results) {
            val success = result.measured && result.error.isEmpty()
            val failure = result.measured && !success && !ProxyEntity.isTestAborted(result.error)
            counted(success, failure)
            if (failure) Logs.w("[${nameOf(result.profileId)}] service check error: ${result.error}")
            val error = if (result.measured) result.error else notMeasured(result.error)
            notifyClient { it.onServiceResult(result.profileId, error) }
        }
    }

    /**
     * The speed result loop of TestRunner::runSpeedProbe: a cancelled, aborted or never-measured result stores nothing
     * and keeps the previous speeds; the callback carries the values as stored.
     */
    fun reportSpeed(profileId: Long, result: SpeedTestResult) {
        val error = result.error.orEmpty()
        geoFailure(profileId, error)?.let {
            reportSpeedUnmeasured(profileId, it)
            return
        }
        val dl = result.dlSpeed.orEmpty()
        val ul = result.ulSpeed.orEmpty()
        if (result.cancelled || !ProxyEntity.isSpeedMeasured(dl, ul, error)) {
            val reason = when {
                ProxyEntity.isTestAborted(error) -> error
                result.cancelled || cancelled -> ERROR_ABORTED
                else -> ERROR_NO_RESULT
            }
            reportSpeedUnmeasured(profileId, reason)
            return
        }
        if (error.isNotEmpty()) Logs.w("[${nameOf(profileId)}] speed test error: $error")
        val stored = try {
            ProfileManager.saveSpeedTestResult(profileId, dl, ul, error)
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
        counted(error.isEmpty(), error.isNotEmpty())
        notifyClient {
            if (stored != null) {
                it.onSpeedResult(
                    profileId, stored.dlSpeed.orEmpty(), stored.ulSpeed.orEmpty(), stored.latency,
                    stored.testCountry.orEmpty(), error,
                )
            } else if (error.isEmpty()) {
                it.onSpeedResult(profileId, dl, ul, 0, "", error)
            } else {
                it.onSpeedResult(profileId, ProxyEntity.SPEED_NA, ProxyEntity.SPEED_NA, 0, "", error)
            }
        }
    }

    /** A profile the speed test did not measure (stopped, skipped, probe failure): reported, nothing stored. */
    fun reportSpeedUnmeasured(profileId: Long, reason: String) {
        counted(false, false)
        notifyClient { it.onSpeedResult(profileId, "", "", 0, "", notMeasured(reason)) }
    }

    fun speedProgress(snapshot: SpeedTestSnapshot) {
        notification.speed(snapshot)
        notifyClient { it.onSpeedProgress(snapshot) }
    }

    /** Saves the measured results in one transaction, in order. */
    private fun persist(results: List<ProbeResult>, save: (ProbeResult) -> Unit) {
        if (results.none { it.measured }) return
        try {
            SagerDatabase.instance.runInTransaction {
                for (result in results) {
                    if (!result.measured) continue
                    try {
                        save(result)
                    } catch (e: Exception) {
                        Logs.w(e)
                    }
                }
            }
        } catch (e: Exception) {
            Logs.w(e)
        }
    }

    /** DisplayTypeAndName, as the desktop's result log lines name a profile. */
    private fun nameOf(profileId: Long): String =
        tested[profileId]?.let { ProxyEntity.parseOutbound(it.type, it.outboundJson).displayTypeAndName() }
            ?: profileId.toString()

    private fun counted(success: Boolean, failure: Boolean) {
        done.incrementAndGet()
        if (success) ok.incrementAndGet()
        if (failure) failed.incrementAndGet()
        notification.changed()
    }

    private inline fun notifyClient(block: (ITestSessionCallback) -> Unit) {
        val callback = client ?: return
        try {
            block(callback)
        } catch (e: RemoteException) {
            // The client is gone; the sweep goes on and keeps persisting.
            client = null
        } catch (e: Exception) {
            Logs.w(e)
        }
    }

    companion object {
        const val TYPE_AUTO_SELECTOR = "autoselector"

        /** ProxyEntity.displayName, parsed without caching it on [profile], which the session keeps until it ends. */
        fun displayNameOf(profile: ProxyEntity): String {
            val outbound = ProxyEntity.parseOutbound(profile.type, profile.outboundJson)
            return outbound.displayName().ifEmpty { outbound.displayType().ifEmpty { profile.type } }
        }

        /**
         * The latency code of a core result: ms, aborted = untested (0), a VPN tunnel that is up, a failure while the
         * local network was down, else failed (-1).
         */
        fun latencyCode(result: ProbeResult): Int = when {
            result.error.isEmpty() -> result.latency
            ProxyEntity.isTestAborted(result.error) -> 0
            result.connectOnly -> ProxyEntity.LATENCY_CONNECT_ONLY
            result.inconclusive -> ProxyEntity.LATENCY_INCONCLUSIVE
            else -> -1
        }

        /**
         * IP and speed results have no untested code, so one the core never measured (skip, stop, probe failure) reads
         * as aborted and keeps its reason.
         */
        fun notMeasured(reason: String): String =
            if (ProxyEntity.isTestAborted(reason)) reason else "$ERROR_ABORTED: $reason"
    }
}
