package io.nekohasekai.sagernet.bg.autoselector

import io.nekohasekai.sagernet.bg.test.TestEngine
import io.nekohasekai.sagernet.database.GroupSort
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.database.SortInput
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.outbound.config.AutoSelectorBuild
import io.nekohasekai.sagernet.outbound.config.AutoSelectorPlanner
import io.nekohasekai.sagernet.outbound.config.SelectorMember
import io.nekohasekai.sagernet.outbound.config.SelectorStore
import io.nekohasekai.sagernet.outbound.config.startPath
import io.nekohasekai.sagernet.outbound.types.AutoSelector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Callable

/** Auto-selector profiles in storage: load / save, and the ranking of mainwindow_autoselector.cpp. */
object AutoSelectorProfiles {

    const val TYPE = "autoselector"

    /** A fresh parse of the stored selector [id]; null when it is gone or not a selector. */
    fun load(id: Long): AutoSelector? = ProfileManager.getProfile(id)?.outbound as? AutoSelector

    /**
     * Lets [change] set its own fields in the stored selector [id], in one step: the editor in the other process may save
     * at any time. Returns the selector as stored, null when it is gone.
     */
    fun update(id: Long, change: (AutoSelector) -> Unit): AutoSelector? = SagerDatabase.instance.runInTransaction(Callable {
        val profile = ProfileManager.getProfile(id)
        val selector = profile?.outbound as? AutoSelector ?: return@Callable null
        change(selector)
        val json = selector.exportToJson().toCompact()
        if (json != profile.outboundJson) SagerDatabase.proxyDao.updateOutbound(id, selector.type, selector.name, json)
        selector
    })

    private fun savePool(id: Long, ranked: AutoSelector) {
        update(id) {
            it.pool = ranked.pool
            it.poolRankedAt = ranked.poolRankedAt
        }
    }

    /** ProfilesRepo::GetProfileIdsByType("autoselector"). */
    fun ids(): List<Long> {
        val ids = ArrayList<Long>()
        SagerDatabase.instance.query("SELECT `id` FROM `${ProxyEntity.TABLE}` WHERE `type` = ?", arrayOf(TYPE)).use {
            while (it.moveToNext()) ids.add(it.getLong(0))
        }
        return ids
    }

    /** The ids among [ids] that still exist. */
    fun existing(ids: Collection<Long>): Set<Long> =
        ids.distinct().chunked(ProfileManager.CHUNK).flatMapTo(HashSet()) { SagerDatabase.proxyDao.existingIds(it) }

    /** RunningSelectorOf (AutoSelectorPlan.cpp): the auto-selector a start of profile [profileId] runs, itself or a chain's selector hop. */
    fun runningSelectorOf(profileId: Long): Long? = StoredProfiles().startPath(profileId).selector?.first

    /**
     * The selector a start of profile [profileId] ranks first (AutoSelectorController::rankBeforeStart): its running
     * selector, unless that sits behind fixed hops, where a direct test says nothing about a member and the core ranks
     * them itself; null when there is none.
     */
    fun rankedSelectorOf(profileId: Long): Long? {
        val path = StoredProfiles().startPath(profileId)
        return path.selector?.first?.takeUnless { path.surround.viaUpstream }
    }

    /** Plans as a start of profile [startedId] does. */
    private fun planner(startedId: Long, store: SelectorStore = SettingsMapper.selectorStore()) =
        AutoSelectorPlanner(store, surround = StoredProfiles().startPath(startedId).surround)

    /**
     * onPoolExhausted behind fixed hops (AutoSelectorController.cpp) with DemoteAutoSelectorMembers: when the pool
     * holds more than one build, the members of the last build move behind the rest, so the next build tries the
     * others first. False when there is nothing else to try.
     */
    fun demoteLastBuilt(id: Long, startedId: Long): Boolean {
        val selector = load(id) ?: return false
        val plan = planner(startedId).plan(id, selector)
        if (!plan.ok || plan.pool.size <= plan.build.size) return false
        val demoted = selector.lastBuilt.toHashSet()
        val (tail, pool) = plan.pool.partition { it in demoted }
        update(id) { it.pool = (pool + tail).toMutableList() }
        return true
    }

    /**
     * AutoSelectorMonitor::PersistHealth (AutoSelectorMonitor.cpp:142-178): a probed member's average becomes its
     * profile's latency, the member in use (TCP or UDP) its best time, a dead one's -1 with the core's last error as the
     * test error, a stalled one's [ProxyEntity.LATENCY_STALLED]; softer states are inconclusive and keep their result.
     * Only changed latencies are written, and only the latency result, dated by the member's last probe so that a newer
     * test result stays: traffic and the other test columns stay too; kept sorts that read test results move the
     * changed ones. A member whose settings are no longer those in [build] keeps its result.
     */
    fun saveHealth(build: AutoSelectorBuild, members: List<AutoSelectorStatus.Member>) {
        val stallsValidSince = System.currentTimeMillis() / 1000 - AutoSelectorPlanner.resultValiditySecs(ProxyEntity.LATENCY_STALLED)
        val dao = SagerDatabase.proxyDao
        val dirty = ArrayList<Long>()
        SagerDatabase.instance.runInTransaction {
            val stored = StoredProfiles(ProfileManager.getProfiles(members.mapNotNull { build.members[it.tag] }))
            for (member in members) {
                val id = build.members[member.tag] ?: continue
                val carriesTraffic = member.selected || member.selectedUdp
                val latency = when {
                    // The core ranks the member carrying traffic by its best time, since that traffic inflates its average.
                    member.isUsable && carriesTraffic && member.minMs > 0 -> member.minMs
                    member.isUsable && member.averageMs > 0 -> member.averageMs
                    member.isDead -> -1
                    member.isStalled -> ProxyEntity.LATENCY_STALLED
                    else -> continue
                }
                if (stored.row(id)?.latency == latency || stored.pathKey(id) != build.memberKeys[id]) continue
                val error = if (member.isDead) member.lastError.ifEmpty { null } else null
                // A stalling server passes the core's small probes, so only the traffic it carries clears it early.
                val keepStallSince = if (latency > 0 && !carriesTraffic) stallsValidSince else Long.MAX_VALUE
                val written = dao.updateLatency(id, latency, member.lastProbeMs / 1000, error, keepStallSince)
                if (written > 0) dirty.add(id)
            }
        }
        GroupSort.repositionLater(dirty, SortInput.TEST_RESULT)
    }

    /** profile_start (mainwindow_profile_lifecycle.cpp:206-221): the plan succeeds and wants measurements first. */
    fun needsRanking(id: Long, startedId: Long): Boolean {
        val selector = load(id) ?: return false
        val plan = planner(startedId).plan(id, selector)
        return plan.ok && plan.needsRanking
    }

    /**
     * rankBeforeStart (AutoSelectorController.cpp:60-90): [needsRanking], and when the plan succeeds without wanting
     * measurements, the results stored since the last sweep (manual tests, persisted health) rerank the pool this
     * build takes.
     */
    fun needsRankingOrRerank(id: Long, startedId: Long): Boolean {
        val selector = load(id) ?: return false
        // PlanAndRerankAutoSelector: one planner, so the tracked groups are read and parsed once.
        val planner = planner(startedId)
        val plan = planner.plan(id, selector)
        if (!plan.ok) return false
        if (plan.needsRanking) return true
        planner.rerank(id, selector)
        savePool(id, selector)
        return false
    }

    /**
     * AutoSelectorController::rank (AutoSelectorController.cpp:121-190): URL-tests the candidates without a fresh
     * result plus [stale], unless another test session runs, then reranks and saves `pool` / `pool_ranked_at`.
     * [afterTests] waits for that session first, so that its results count. [onMeasuring] runs before the tests with
     * their count. With [startEarly], once enough candidates work ([AutoSelectorPlanner.startQuorum]) the pool is
     * reranked with the stale members not re-measured yet as untested and [startEarly] runs while the tests go on; the
     * full rerank is then the caller's ([rerankChanges]). Returns whether it started early.
     */
    suspend fun rank(
        id: Long,
        startedId: Long,
        stale: Collection<Long> = emptyList(),
        afterTests: Boolean = false,
        onMeasuring: suspend (Int) -> Unit = {},
        startEarly: (suspend () -> Unit)? = null,
    ): Boolean {
        if (afterTests) TestEngine.awaitFree()
        val sweep = withContext(Dispatchers.IO) {
            val selector = load(id) ?: return@withContext null
            val store = SettingsMapper.selectorStore()
            // Stale members do not count as working until this sweep re-measures them.
            val (unmeasured, working) = planner(startedId, store).unmeasuredCandidates(id, selector, stale)
            // A test dials a member through its own group alone, which may refuse it.
            val testable = AutoSelectorPlanner(store).rankingCandidates(id, selector).toHashSet()
            val quorum = if (startEarly != null) AutoSelectorPlanner.startQuorum(selector) else 0
            Sweep(selector, unmeasured.filter { it in testable }, working, quorum)
        } ?: return false
        // Another session may take minutes; the core finds a working member without this one.
        if (sweep.needed.isEmpty() || !afterTests && !TestEngine.isFree()) {
            val ranked = withContext(Dispatchers.IO) { rerank(id, startedId, stale) } ?: return false
            Logs.i("[Auto selector] Reusing existing test results; ranked ${ranked.size} profiles.")
            return false
        }
        Logs.i("[Auto selector] Measuring ${sweep.needed.size} not-yet-tested profiles...")
        onMeasuring(sweep.needed.size)
        val startedEarly = coroutineScope {
            val early = launch {
                sweep.quorumMet.await()
                val (found, remaining, untrusted) = sweep.takeEarlyStart(stale) ?: return@launch
                // The early build takes the working members first; the core probes the unmeasured rest itself.
                withContext(Dispatchers.IO) { rerank(id, startedId, untrusted) }
                Logs.i(
                    "[Auto selector] $found working profiles found; starting now while the remaining $remaining are " +
                        "still being measured."
                )
                startEarly?.invoke()
            }
            sweep.checkQuorum()
            TestEngine.queueUrlTests(sweep.needed, sweep::onResult)
            // An early start the sweep's end overtook is moot: the full ranking is ready now.
            val started = sweep.end()
            if (started) early.join() else early.cancel()
            started
        }
        if (startedEarly) return true
        val ranked = withContext(Dispatchers.IO) { rerank(id, startedId) } ?: return false
        Logs.i("[Auto selector] Ranked ${ranked.size} profiles.")
        return false
    }

    /**
     * RerankAutoSelectorPool: ranks the selector's members, [untrusted] as untested, and saves `pool` /
     * `pool_ranked_at`. Null when the selector is gone.
     */
    fun rerank(id: Long, startedId: Long, untrusted: Collection<Long> = emptyList()): List<Long>? {
        // Re-read: the selector may have been saved while the tests ran, and the store must see the new results.
        val selector = load(id) ?: return null
        val ranked = planner(startedId).rerank(id, selector, untrusted)
        savePool(id, selector)
        return ranked
    }

    /**
     * finishEarlySweep's rerank (AutoSelectorController.cpp:192-216) once every result is in: saves the full ranking
     * and tells whether it changes the build of [built], the members running now (AutoSelectorBuildChanged); false
     * without them.
     */
    fun rerankChanges(id: Long, startedId: Long, built: Collection<Long>?): Boolean {
        val selector = load(id) ?: return false
        val planner = planner(startedId)
        val ranked = planner.rerank(id, selector)
        savePool(id, selector)
        Logs.i("[Auto selector] Ranked ${ranked.size} profiles.")
        return built != null && planner.buildChanged(id, selector, built)
    }

    /**
     * One ranking sweep's results so far (AutoSelectorSweep). [onResult] runs on test threads, for a profile possibly
     * twice (a failure, then its Connect OK verdict), and may still run after [end].
     */
    private class Sweep(
        private val selector: AutoSelector,
        val needed: List<Long>,
        private val workingBefore: Int,
        /** 0 = never start early. */
        private val quorum: Int,
    ) {
        private val measured = HashSet<Long>()
        private val working = HashSet<Long>()
        private var ended = false
        private var startedEarly = false

        /** Completes once [quorum] candidates work. */
        val quorumMet = CompletableDeferred<Unit>()

        fun onResult(profile: ProxyEntity) {
            val member = SelectorMember(
                profile.id, profile.outbound, profile.latency, profile.latencyAt, profile.testCountry.orEmpty(), profile.serviceChecks,
            )
            val works = AutoSelectorPlanner.memberWorks(member, selector, System.currentTimeMillis() / 1000)
            synchronized(this) {
                measured.add(profile.id)
                if (works) working.add(profile.id) else working.remove(profile.id)
            }
            checkQuorum()
        }

        fun checkQuorum() {
            if (synchronized(this) { quorum > 0 && workingBefore + working.size >= quorum }) quorumMet.complete(Unit)
        }

        /**
         * Takes the early start unless the sweep ended first: the working count, how many are left to measure, and
         * the [stale] members not re-measured yet.
         */
        fun takeEarlyStart(stale: Collection<Long>): Triple<Int, Int, List<Long>>? {
            synchronized(this) {
                if (ended) return null
                startedEarly = true
                return Triple(workingBefore + working.size, maxOf(0, needed.size - measured.size), stale.filter { it !in measured })
            }
        }

        /** The tests are over; whether the selector started early. */
        fun end(): Boolean = synchronized(this) {
            ended = true
            startedEarly
        }
    }
}
