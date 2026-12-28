package io.nekohasekai.sagernet.bg.autoselector

import androidx.annotation.StringRes
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.ServiceNotification
import io.nekohasekai.sagernet.bg.proto.ProxyInstance
import io.nekohasekai.sagernet.bg.test.TestEngine
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.group.SubscriptionQueue
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.outbound.config.AutoSelectorBuild
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

/**
 * The :bg side of the running auto-selectors. For the started profile's own: ranking before a start or a rebuild (profile_start,
 * mainwindow_profile_lifecycle.cpp:206-221; mainwindow_autoselector.cpp), the bookkeeping after a start (:305-327),
 * the exhausted-pool rebuild and the rebuild after a subscription refresh touched the running members
 * (on_subscription_group_changed). The running instance keeps serving while anything is measured, and a (re)start goes
 * ahead as soon as enough members work, rebuilt on the full ranking once every one is measured when that changes what
 * runs. For those of the routing rules as well: the monitor of the core's status (AutoSelectorMonitor: the status the UI
 * shows, PersistHealth) and pin / automatic / recheck applied to the running core.
 */
object AutoSelectorRuntime {

    private const val POLL_MS = 2000L
    private const val POLL_SCREEN_OFF_MS = 10_000L
    private const val HEALTH_PERSIST_MS = 60_000L
    private const val EXHAUSTED_GRACE_MS = 20_000L
    private const val REBUILD_BACKOFF_MIN_S = 60
    private const val REBUILD_BACKOFF_MAX_S = 600
    private const val SETTLE_POLL_MS = 250L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Logs.w(e) })
    private val lock = Any()

    private class Selector(val build: AutoSelectorBuild, val name: String) {
        var sample: AutoSelectorCore.Sample? = null
        var exhaustedSinceMs = 0L
    }

    private class Run(
        val service: BaseService.Interface,
        val proxy: ProxyInstance,
        val core: AutoSelectorCore,
        /** Unix ms; the core dates the stored results it was built with earlier. */
        val startedMs: Long,
        /** The started profile's own first; the others belong to routing rules. */
        val selectors: List<Selector>,
    ) {
        /** The only one that is rebuilt: for a rule the core goes through all of the profiles itself. */
        val main: Selector? = selectors.firstOrNull { !it.build.forRule }

        /** Member tag -> display name. */
        val names: Map<String, String> = proxy.config.outboundNames
        var monitor: Job? = null

        /** Polls at once: an action was applied or the screen came on. */
        val kick = Channel<Unit>(Channel.CONFLATED)
        var lastHealthPersistMs = System.currentTimeMillis()
    }

    /** [sweep] is the token of the sweep that shows it. */
    private class Measuring(val sweep: Any, val selectorId: Long, val selectorName: String, val count: Int)

    private var service: BaseService.Interface? = null
    private var startedProxy: ProxyInstance? = null
    private var run: Run? = null
    private var measuring: Measuring? = null

    /**
     * A token of the ranking sweep still running (rankingInFlight_): a start of any selector meanwhile does not rank,
     * as the test session would only take its sweep after this one.
     */
    private var sweep: Any? = null

    /** The profile of a ranked restart under way, so that its [beforeStart] skips ranking (rankedFor_); -1 = none. */
    private var rankedFor = -1L
    private var pending: Job? = null

    /** The profile that [pending] starts once its servers are measured. */
    private var pendingFor = 0L
    private var notice = ""
    private var noticeAtMs = 0L

    // Kept across builds like the desktop monitor's, so a pool that stays dead backs off 60 s -> 600 s.
    private var lastRebuildRequestMs = 0L
    private var rebuildBackoffS = 0

    /** Until then a usable member does not reset [rebuildBackoffS]. */
    private var backoffHeldUntilMs = 0L

    private var sent = AutoSelectorReport.IDLE
    private val updates = Channel<Pair<BaseService.Binder, AutoSelectorReport>>(Channel.CONFLATED)

    init {
        scope.launch {
            for ((binder, report) in updates) binder.broadcast { it.cbAutoSelectorUpdate(report) }
        }
    }

    /** The :bg process start: subscription refreshes prune the selectors that track the refreshed group. */
    fun install() {
        SubscriptionQueue.addGroupChangedListener { gid, disturbed -> onGroupChanged(gid, disturbed) }
    }

    /** What the callbacks carry. */
    fun report(): AutoSelectorReport = synchronized(lock) { compose() }

    /** The running selector [groupTag] with its member table, null when it does not run. */
    fun status(groupTag: String): AutoSelectorStatus? = synchronized(lock) {
        val run = run ?: return null
        val selector = run.selectors.firstOrNull { it.build.groupTag == groupTag } ?: return null
        val status = compose(run, selector)
        val sample = selector.sample ?: return status
        val ids = selector.build.members
        status.copy(members = sample.status.members.mapNotNull { member ->
            ids[member.tag]?.let { id -> member.copy(id = id, name = run.names[member.tag].orEmpty()) }
        })
    }

    // ------------------------------------------------------------------------------------------------ start path

    /**
     * ProxyInstance.init, before the config is built: ranks the selector the profile runs (itself or a chain's
     * selector hop) when its plan asks for measurements, until enough members work, and otherwise reranks its pool on
     * the stored results. Behind fixed hops a direct test says nothing about a member, so the core ranks them itself.
     */
    suspend fun beforeStart(proxy: ProxyInstance) {
        val service = proxy.service ?: return
        val profile = proxy.profile
        // Right after a sweep, ranking again would loop on a refused one, or undo an early start's untrusted order.
        val (justRanked, sweeping) = synchronized(lock) {
            this.service = service
            (rankedFor == profile.id).also { rankedFor = -1L } to (sweep != null)
        }
        val selectorId = if (profile.type != AutoSelectorProfiles.TYPE && !profile.isChain()) null
        else withContext(Dispatchers.IO) { runCatching { AutoSelectorProfiles.rankedSelectorOf(profile.id) }.getOrNull() }
        if (selectorId == null) {
            publish()
            return
        }
        if (justRanked) return
        val needed = withContext(Dispatchers.IO) {
            runCatching {
                // A sweep under way owns the pool order; the start builds from what it left.
                if (sweeping) AutoSelectorProfiles.needsRanking(selectorId, profile.id)
                else AutoSelectorProfiles.needsRankingOrRerank(selectorId, profile.id)
            }.onFailure { Logs.w(it) }.getOrDefault(false)
        }
        if (!needed) return
        service.settleBlock()
        measure(service, profile.id, selectorId, emptyList())
        val title = withContext(Dispatchers.IO) { ServiceNotification.genTitle(profile) }
        service.data.notification?.postNotificationTitle(title)
    }

    /** ProxyInstance.launch, the box started: last_built and last_built_at (:305-327), then the monitor. */
    fun onStarted(proxy: ProxyInstance) {
        val service = proxy.service ?: return
        val builds = proxy.config.allSelectors
        synchronized(lock) {
            this.service = service
            startedProxy = proxy
        }
        if (builds.isEmpty()) {
            publish()
            return
        }
        val box = proxy.boxOrNull ?: return
        val startedMs = System.currentTimeMillis()
        scope.launch(Dispatchers.IO) {
            val selectors = builds.map { build ->
                Selector(build, AutoSelectorProfiles.load(build.selectorId)?.displayName().orEmpty().ifEmpty { proxy.profile.displayName() })
            }
            val started = Run(service, proxy, AutoSelectorCore(box), startedMs, selectors)
            synchronized(lock) {
                if (startedProxy !== proxy) return@launch
                run?.monitor?.cancel()
                run = started
            }
            started.main?.build?.let { build ->
                val stored = AutoSelectorProfiles.update(build.selectorId) {
                    it.lastBuilt = build.memberIds.toMutableList()
                    it.lastBuiltAt = System.currentTimeMillis() / 1000
                }
                if (stored != null) Logs.i("[Auto selector] Running the best ${build.memberIds.size} of ${stored.pool.size} ranked profiles.")
            }
            publish()
            startMonitor(started)
        }
    }

    /** ProxyInstance.close: the monitor stops, the health is kept (AutoSelectorMonitor::Clear), a pending rebuild is dropped. */
    fun onClosed(proxy: ProxyInstance) {
        cancelPending()
        val closed = synchronized(lock) {
            if (startedProxy === proxy) startedProxy = null
            run?.takeIf { it.proxy === proxy }?.also { run = null }
        }
        if (closed != null) {
            closed.monitor?.cancel()
            persistHealth(closed)
        }
        publish()
    }

    /** BaseService ended stopped: a ranked restart that never got to start must not spare a later start its ranking. */
    fun serviceStopped() {
        synchronized(lock) { rankedFor = -1L }
    }

    /**
     * BaseService reload / switch of a running service: when the profile about to start runs an auto-selector ([beforeStart])
     * whose plan wants measurements, the running instance keeps serving while they run until enough members work, then
     * [proceed] restarts without ranking again (profile_start ranks before it stops the running profile). Anything else
     * proceeds at once.
     */
    fun restart(service: BaseService.Interface, proceed: () -> Unit) {
        cancelPending()
        val target = DataStore.selectedProxy
        val selectorId = if (service.data.state != BaseService.State.Connected) null
        else runCatching { AutoSelectorProfiles.rankedSelectorOf(target) }.getOrNull()
        if (selectorId == null) {
            proceed()
            return
        }
        launchPending(target) {
            val needed = withContext(Dispatchers.IO) {
                runCatching { AutoSelectorProfiles.needsRanking(selectorId, target) }.getOrDefault(false)
            }
            if (needed) measure(service, target, selectorId, emptyList())
            if (claim() && service.data.state.canStop) {
                // The user or a network went back to the running profile while the servers were measured.
                if (DataStore.selectedProxy != target) {
                    val proxy = service.data.proxy ?: return@launchPending
                    if (proxy.outdated && DataStore.selectedProxy == proxy.profile.id) return@launchPending service.reload()
                    service.data.notification?.postNotificationTitle(proxy.displayProfileName)
                    return@launchPending
                }
                if (needed) synchronized(lock) { rankedFor = target }
                proceed()
            }
        }
    }

    /** Whether a restart with [profileId] waits for its servers to be measured. */
    fun prepares(profileId: Long): Boolean = synchronized(lock) { pending != null && pendingFor == profileId }

    // ------------------------------------------------------------------------------------------------ actions

    /**
     * AutoSelectorMonitor::RequestSelect; [memberProfileId] < 0 goes back to automatic. The choice is stored first, so
     * the next build carries it even when the running core cannot take it any more.
     */
    fun select(groupTag: String, memberProfileId: Long) {
        val (run, build) = running(groupTag) ?: return post(R.string.autosel_notice_not_running)
        val memberId = if (memberProfileId < 0) -1L else memberProfileId
        val tag = if (memberId < 0) "" else build.tagOf(memberId) ?: return post(R.string.autosel_notice_not_in_pool)
        scope.launch(Dispatchers.IO) {
            // Stored as a profile id, not a tag: tags are positional within one build.
            AutoSelectorProfiles.update(build.selectorId) { it.pinnedID = memberId }
            try {
                run.core.select(groupTag, tag)
            } catch (e: Exception) {
                Logs.w(e)
                return@launch post(app.getString(R.string.autosel_notice_select_failed, e.readableMessage))
            }
            post(if (memberId < 0) R.string.autosel_notice_automatic else R.string.autosel_notice_pinned)
            run.kick.trySend(Unit)
        }
    }

    /** The editor's "Use automatic" (edit_autoselector.cpp:35-49): a running core holds its own copy of the pin. */
    fun releasePin(selectorId: Long) {
        current()?.selectors?.forEach { if (it.build.selectorId == selectorId) select(it.build.groupTag, -1) }
    }

    /** AutoSelectorMonitor::RequestRecheck: the core re-probes the members now. */
    fun recheck(groupTag: String) {
        val (run) = running(groupTag) ?: return post(R.string.autosel_notice_not_running)
        scope.launch(Dispatchers.IO) {
            try {
                run.core.recheck(groupTag)
            } catch (e: Exception) {
                Logs.w(e)
                return@launch post(app.getString(R.string.autosel_notice_recheck_failed, e.readableMessage))
            }
            post(R.string.autosel_notice_rechecking)
            run.kick.trySend(Unit)
        }
    }

    // ------------------------------------------------------------------------------------------------ rebuilds

    /**
     * Measures the members of [build] while [run] keeps serving, until enough work, then restarts it without ranking
     * again: with [stale] the unmeasured candidates plus [stale] (onPoolExhausted), without it (a group change) only when
     * the plan wants measurements (profile_start). Members behind fixed hops are never measured ([beforeStart]).
     */
    private fun rebuild(run: Run, build: AutoSelectorBuild, stale: Collection<Long>?) {
        val id = build.selectorId
        val profileId = run.proxy.profile.id
        launchPending(profileId) {
            val ranked = !build.upstream && (
                stale != null ||
                    withContext(Dispatchers.IO) { runCatching { AutoSelectorProfiles.needsRanking(id, profileId) }.getOrDefault(false) }
                )
            // A test that runs may be the subscription's own, which measures the new servers; the old ones serve until then.
            if (ranked) measure(run.service, profileId, id, stale.orEmpty(), afterTests = stale == null)
            if (claim() && current() === run && run.service.data.state.canStop) {
                if (ranked) synchronized(lock) { rankedFor = profileId }
                run.service.stopRunner(true)
            }
        }
    }

    /** on_subscription_group_changed (mainwindow_autoselector.cpp:33-65). */
    private fun onGroupChanged(gid: Long, disturbed: List<Long>) {
        if (gid < 0) return
        scope.launch(Dispatchers.IO) {
            val disturbedSet = disturbed.toHashSet()
            val changed = AutoSelectorProfiles.existing(disturbed)
            val running = current()
            val build = running?.main?.build
            var restart = false
            for (id in AutoSelectorProfiles.ids()) {
                if (AutoSelectorProfiles.load(id)?.gids?.contains(gid) != true) continue
                var prunedBuilt = false
                AutoSelectorProfiles.update(id) {
                    val alive = AutoSelectorProfiles.existing(it.pool + it.lastBuilt)
                    it.pool.retainAll(alive)
                    prunedBuilt = it.lastBuilt.retainAll(alive)
                } ?: continue
                if (build == null || build.selectorId != id) continue
                // A replaced member keeps its id, so only the disturbed set spots it.
                if (prunedBuilt || build.memberIds.any { it in disturbedSet } || build.carriers.any { it in changed }) {
                    restart = true
                }
            }
            if (!restart || running == null || build == null) {
                // The running config still dials a deleted chain hop, front proxy or routing outbound.
                val deleted = disturbed - changed
                if (ProfileManager.runningUsesOther(deleted)) SubscriptionQueue.reloadNeeded()
                return@launch
            }
            Logs.i("[Auto selector] The subscription replaced profiles it was running on — rebuilding.")
            post(R.string.autosel_notice_subscription)
            withContext(Dispatchers.Main) { if (current() === running) rebuild(running, build, null) }
        }
    }

    /**
     * on_auto_selector_exhausted (mainwindow_autoselector.cpp:67-82, AutoSelectorController::onPoolExhausted) behind the
     * monitor's network check. Behind fixed hops nothing is measured: the members that ran move behind the rest of the
     * pool and the next ones run, unless the pool holds no others.
     */
    private fun onExhausted(run: Run, build: AutoSelectorBuild) {
        if (SagerNet.underlyingNetwork == null) {
            Logs.w("[Auto selector] Every profile is failing, but this device has no network connection — keeping the current pool.")
            return
        }
        if (build.upstream) {
            scope.launch(Dispatchers.IO) {
                if (!AutoSelectorProfiles.demoteLastBuilt(build.selectorId, run.proxy.profile.id)) return@launch
                Logs.w(
                    "[Auto selector] Every running profile stopped working through the hops in front of it — rebuilding " +
                        "with the next candidates."
                )
                post(R.string.autosel_notice_exhausted_upstream)
                withContext(Dispatchers.Main) { if (current() === run) rebuild(run, build, null) }
            }
            return
        }
        Logs.w("[Auto selector] Every running profile stopped working — rebuilding from the next best candidates.")
        post(R.string.autosel_notice_exhausted)
        scope.launch(Dispatchers.IO) {
            val stale = AutoSelectorProfiles.load(build.selectorId)?.lastBuilt ?: build.memberIds
            withContext(Dispatchers.Main) { if (current() === run) rebuild(run, build, stale) }
        }
    }

    /**
     * rank_auto_selector with the "Measuring N profiles" state in the status and the service notification. Returns once
     * the selector may be built: as soon as enough members work, the sweep then going on and [finishEarly] after it,
     * else once every candidate is measured. While a sweep or another test session still runs it returns at once, and the
     * start builds from the pool as it stands, with [stale] ranked as untested; [afterTests] waits for that session
     * instead. [profileId] is the profile the start runs [selectorId] for.
     */
    private suspend fun measure(
        service: BaseService.Interface,
        profileId: Long,
        selectorId: Long,
        stale: Collection<Long>,
        afterTests: Boolean = false,
    ) {
        val token = Any()
        val claimed = synchronized(lock) { (sweep == null).also { if (it) sweep = token } }
        if (!claimed) {
            if (afterTests) TestEngine.awaitFree()
            // The members that just died must not lead the rebuild again.
            if (afterTests || stale.isNotEmpty()) withContext(Dispatchers.IO) {
                runCatching { AutoSelectorProfiles.rerank(selectorId, profileId, stale) }
                    .onFailure { Logs.w(it) }
            }
            return
        }
        val ready = CompletableDeferred<Unit>()
        // In the runtime's scope, not the caller's: after an early start the sweep outlives the call.
        val job = scope.launch(Dispatchers.IO) {
            var startedEarly = false
            try {
                val name = AutoSelectorProfiles.load(selectorId)?.displayName().orEmpty()
                    .ifEmpty { app.getString(R.string.autosel_title) }
                startedEarly = AutoSelectorProfiles.rank(
                    selectorId,
                    profileId,
                    stale,
                    afterTests,
                    onMeasuring = { count ->
                        synchronized(lock) { measuring = Measuring(token, selectorId, name, count) }
                        publish()
                        service.data.notification?.postNotificationTitle(
                            app.getString(R.string.autosel_notification_measuring, name, count)
                        )
                    },
                    startEarly = {
                        stopMeasuring(token)
                        ready.complete(Unit)
                    },
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
            } finally {
                releaseSweep(token)
                stopMeasuring(token)
                ready.complete(Unit)
            }
            if (startedEarly) finishEarly(service, profileId, selectorId)
        }
        try {
            ready.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            // The start was abandoned before the selector could run: nothing waits for the ranking any more. The token
            // goes now, so a start right after ranks anew instead of building on what this sweep left.
            releaseSweep(token)
            job.cancel()
            throw e
        }
    }

    /**
     * finishEarlySweep (AutoSelectorController.cpp:192-216): once the start the early ranking let through has settled,
     * reranks with every result in and, when that changes the build still running, restarts the selector on the full
     * ranking without ranking again.
     */
    private suspend fun finishEarly(service: BaseService.Interface, profileId: Long, selectorId: Long) {
        val proxy = settled(service)?.takeIf { it.profile.id == profileId }
        val built = proxy?.config?.autoSelector?.memberIds
        if (!AutoSelectorProfiles.rerankChanges(selectorId, profileId, built)) return
        withContext(Dispatchers.Main) {
            val data = service.data
            val same = data.proxy === proxy && data.state == BaseService.State.Connected && DataStore.selectedProxy == profileId
            // A pending restart (another profile, a rebuild) replaces this run anyway.
            if (!same || synchronized(lock) { pending != null }) return@withContext
            Logs.i("[Auto selector] Every profile is measured and the best ones changed — rebuilding with the full ranking.")
            synchronized(lock) { rankedFor = profileId }
            service.stopRunner(true)
        }
    }

    /**
     * Waits out a start or restart under way on [service] (BaseService state and start job are main-thread only): the
     * proxy running after it, null when the service ended stopped.
     */
    private suspend fun settled(service: BaseService.Interface): ProxyInstance? {
        while (true) {
            val (state, starting, proxy) = withContext(Dispatchers.Main) {
                Triple(service.data.state, service.data.connectingJob, service.data.proxy)
            }
            when (state) {
                BaseService.State.Connected -> return proxy
                // A restart's stop has no start job yet.
                BaseService.State.Connecting, BaseService.State.Stopping ->
                    if (starting != null) starting.join() else delay(SETTLE_POLL_MS)

                else -> return null
            }
        }
    }

    private fun releaseSweep(token: Any) {
        synchronized(lock) { if (sweep === token) sweep = null }
    }

    /** A cancelled sweep winding down must not clear the status of the sweep that replaced it. */
    private fun stopMeasuring(token: Any) {
        val cleared = synchronized(lock) { measuring?.takeIf { it.sweep === token }?.also { measuring = null } }
        if (cleared != null) publish()
    }

    private fun launchPending(profileId: Long, block: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(Dispatchers.Main.immediate, CoroutineStart.LAZY, block)
        synchronized(lock) {
            pending?.cancel()
            pending = job
            pendingFor = profileId
        }
        job.start()
    }

    /** The pending job takes itself out before it restarts, so the close it causes does not cancel it. */
    private suspend fun claim(): Boolean {
        val job = coroutineContext.job
        return synchronized(lock) { (pending === job).also { if (it) pending = null } }
    }

    private fun cancelPending() {
        synchronized(lock) {
            pending?.cancel()
            pending = null
        }
    }

    // ------------------------------------------------------------------------------------------------ monitor

    /** AutoSelectorMonitor::Loop: every 2 s, every 10 s while the screen is off. */
    private fun startMonitor(run: Run) {
        val job = scope.launch(Dispatchers.IO) {
            val screenOn = run.service.data.notification?.screenOn
            if (screenOn != null) launch { screenOn.drop(1).collect { if (it) run.kick.trySend(Unit) } }
            while (isActive) {
                val samples = try {
                    run.core.samples()
                } catch (e: Exception) {
                    Logs.w(e)
                    emptyMap()
                }
                if (samples.isNotEmpty()) onSamples(run, samples)
                withTimeoutOrNull(if (screenOn?.value == false) POLL_SCREEN_OFF_MS else POLL_MS) { run.kick.receive() }
            }
        }
        val attached = synchronized(lock) {
            (this.run === run).also { if (it) run.monitor = job }
        }
        if (!attached) job.cancel()
    }

    /** AutoSelectorMonitor::poll after the read: the exhausted-pool rule and the PersistHealth schedule. */
    private fun onSamples(run: Run, samples: Map<String, AutoSelectorCore.Sample>) {
        val now = System.currentTimeMillis()
        val idle = run.service.data.idlePaused(run.core.box)
        var exhausted = false
        var persist = false
        synchronized(lock) {
            if (this.run !== run) return
            for (selector in run.selectors) samples[selector.build.groupTag]?.let { selector.sample = it }
            run.main?.let { main -> samples[main.build.groupTag]?.let { exhausted = noteExhaustion(main, it.status, now, idle) } }
            persist = now - run.lastHealthPersistMs >= HEALTH_PERSIST_MS
        }
        // Nothing shows it while the screen is off, and a frozen UI process would only pile the callbacks up; the
        // screen coming on polls and publishes at once.
        if (run.service.data.notification?.screenOn?.value != false) publish()
        if (persist) persistHealth(run)
        if (exhausted) run.main?.let { onExhausted(run, it.build) }
    }

    /** Under [lock]. Whether the pool of [selector] has been down long enough to be rebuilt now. */
    private fun noteExhaustion(selector: Selector, status: AutoSelectorStatus, now: Long, idle: Boolean): Boolean {
        // "untested" has not failed, only not been reached; "suspect" passes the probes a re-rank would repeat.
        val usable = status.members.any { it.isUsable || it.state == AutoSelectorStatus.STATE_UNTESTED || it.isSuspect }
        // A suspended core (dropped Wi-Fi) must never count as an exhausted pool, nor one paused for device idle.
        val everythingDead = !usable && status.membersProbed > 0 && !status.suspended && !idle && status.corePhase != "starting"
        if (!everythingDead) {
            selector.exhaustedSinceMs = 0
        } else if (selector.exhaustedSinceMs == 0L) {
            selector.exhaustedSinceMs = now
        }
        var rebuild = false
        if (selector.exhaustedSinceMs != 0L && now - selector.exhaustedSinceMs >= EXHAUSTED_GRACE_MS &&
            (lastRebuildRequestMs == 0L || now - lastRebuildRequestMs >= rebuildBackoffS * 1000L)
        ) {
            lastRebuildRequestMs = now
            rebuildBackoffS = if (rebuildBackoffS == 0) REBUILD_BACKOFF_MIN_S else minOf(rebuildBackoffS * 2, REBUILD_BACKOFF_MAX_S)
            selector.exhaustedSinceMs = 0
            rebuild = true
            // After the rebuild they pass again until the core loads more through them.
            if (status.members.any { it.isStalled }) backoffHeldUntilMs = now + REBUILD_BACKOFF_MAX_S * 1000L
        }
        if (usable && now >= backoffHeldUntilMs) rebuildBackoffS = 0
        return rebuild
    }

    /** AutoSelectorMonitor::PersistHealth of the last samples. */
    private fun persistHealth(run: Run) {
        val results = synchronized(lock) {
            run.selectors.mapNotNull { selector ->
                val status = selector.sample?.status
                // A suspended core believes the local network is down, so nothing it reports describes the servers.
                // Measured through hops in front, a result says nothing about the profile on its own.
                if (status == null || status.suspended || selector.build.upstream) null
                // Only what this core probed itself.
                else selector.build to status.members.filter { it.lastProbeMs > run.startedMs }
            }.ifEmpty { return }.also { run.lastHealthPersistMs = System.currentTimeMillis() }
        }
        scope.launch(Dispatchers.IO) { for ((build, members) in results) AutoSelectorProfiles.saveHealth(build, members) }
    }

    // ------------------------------------------------------------------------------------------------ status

    private fun current(): Run? = synchronized(lock) { run }

    private fun running(groupTag: String): Pair<Run, AutoSelectorBuild>? {
        val run = current() ?: return null
        return run.selectors.firstOrNull { it.build.groupTag == groupTag }?.let { run to it.build }
    }

    private fun post(@StringRes text: Int) = post(app.getString(text))

    private fun post(text: String) {
        synchronized(lock) {
            notice = text
            noticeAtMs = System.currentTimeMillis()
        }
        publish()
    }

    /** Sends the report to every callback when it changed. */
    private fun publish() {
        val update = synchronized(lock) {
            val report = compose()
            if (report == sent) return
            sent = report
            val binder = service?.data?.binder ?: return
            binder to report
        }
        updates.trySend(update)
    }

    /** Under [lock]. What runs, the started profile's selector as the one being measured while there is one. */
    private fun compose(): AutoSelectorReport {
        val run = run
        var main = run?.main?.let { compose(run, it) }
        measuring?.let {
            if (main?.selectorId != it.selectorId) main = AutoSelectorStatus(selectorId = it.selectorId, selectorName = it.selectorName)
            main = main?.copy(phase = AutoSelectorStatus.PHASE_MEASURING, measuring = it.count)
        }
        val rules = run?.selectors.orEmpty().filter { it.build.forRule }.map { compose(run!!, it) }
        return AutoSelectorReport(listOfNotNull(main) + rules, notice, noticeAtMs)
    }

    /** AutoSelectorView of [selector] without its member table. */
    private fun compose(run: Run, selector: Selector): AutoSelectorStatus {
        val sample = selector.sample
        val build = selector.build
        // AutoSelectorMonitor::SetBuild: "starting" until the first poll.
        return (sample?.status ?: AutoSelectorStatus(corePhase = "starting")).copy(
            phase = AutoSelectorStatus.PHASE_RUNNING,
            groupTag = build.groupTag,
            forRule = build.forRule,
            selectorId = build.selectorId,
            selectorName = selector.name,
            selectedId = sample?.selectedTag?.let(build.members::get) ?: -1L,
            selectedName = sample?.selectedTag?.let { run.names[it] ?: it }.orEmpty(),
            pinnedId = sample?.pinnedTag?.let(build.members::get) ?: -1L,
            membersTotal = build.members.size,
            upstream = build.upstream,
            exhaustedSinceMs = selector.exhaustedSinceMs,
            tierLabels = build.tierLabels,
            members = emptyList(),
        )
    }
}
