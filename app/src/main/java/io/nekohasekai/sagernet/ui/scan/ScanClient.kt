package io.nekohasekai.sagernet.ui.scan

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ICoreService
import io.nekohasekai.sagernet.aidl.IScanCallback
import io.nekohasekai.sagernet.bg.CoreServiceClient
import io.nekohasekai.sagernet.bg.scan.ScanRunState
import io.nekohasekai.sagernet.bg.scan.StartMode
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.scan.IpListEntry
import io.nekohasekai.sagernet.scan.IpScan
import io.nekohasekai.sagernet.scan.ScanProfiles
import io.nekohasekai.sagernet.ui.iplist.EndpointSourceSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The main process's side of the :bg scan engine (ScanEngine, the desktop's ScanManager): starts, pauses and stops
 * saved resolver scans and WARP finder runs, and mirrors every run in [runs]. One IScanCallback registration feeds
 * [runs] and [results] while either is collected, so a screen that comes back re-attaches by collecting them.
 */
object ScanClient {

    /** ScanManager::StartResult: [targetsChanged] asks whether to start over, as the targets changed since the pause. */
    class StartResult(@JvmField val error: String, @JvmField val targetsChanged: Boolean = false) {
        val ok: Boolean get() = error.isEmpty() && !targetsChanged
    }

    /** A finder run's id (< 0), or why it did not start. */
    class FinderStart(@JvmField val id: Long, @JvmField val error: String)

    /** The registration outlives the last collector by this much (configuration changes). */
    private const val STOP_DELAY_MS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val mutableRuns = MutableStateFlow<Map<Long, ScanRunState>>(emptyMap())

    /**
     * Every run the engine has, by id: running ones, finder runs until forgotten, and the last state of saved scans that
     * ended while mirrored. A saved scan missing here is not running; its row tells the rest.
     */
    val runs: StateFlow<Map<Long, ScanRunState>> get() = mutableRuns

    private val mutableResults = MutableSharedFlow<Long>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Ids of runs whose results changed: a saved scan's result list, a finder's [ScanRunState.hits]. */
    val results: SharedFlow<Long> get() = mutableResults

    private val listenerLock = Any()
    private var listener: Job? = null
    private var stopper: Job? = null

    // Finder runs forgotten here: reports :bg sent before the forget reached it must not bring them back. Checked inside
    // the map updates, so a report racing the forget loses either way.
    private val forgotten: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    // Each finder's newest filter not yet sent; the sends go one at a time, so an older text never lands last.
    private val nodeFilters = ConcurrentHashMap<Long, String>()
    private val nodeFilterMutex = Mutex()

    init {
        scope.launch {
            combine(mutableRuns.subscriptionCount, mutableResults.subscriptionCount) { a, b -> a + b }
                .collect { subscribersChanged(it) }
        }
    }

    /** Run [id]'s state as it changes; null while the engine has none. */
    fun observe(id: Long): Flow<ScanRunState?> = runs.map { it[id] }.distinctUntilChanged()

    fun isRunning(id: Long): Boolean = runs.value[id]?.running == true

    // ------------------------------------------------------------------------------------------------ calls

    /** ScanManager::Start for saved scan [scanId]; blocks for the engine's checks. Resume falls back as on the desktop. */
    suspend fun start(scanId: Long, mode: StartMode): StartResult = withContext(Dispatchers.IO) {
        try {
            val reply = JsonInput.parseObject(CoreServiceClient.call { it.startScan(scanId, mode.code) }.orEmpty())
            StartResult(reply.string("error"), reply.bool("targetsChanged"))
        } catch (e: Exception) {
            Logs.w(e)
            StartResult(app.getString(R.string.scan_error_unreachable))
        }
    }

    /**
     * A WARP search for stored profile [profileId] that runs until enough hits pass [nodeFilter] (its text); the profile
     * itself is changed only by [applyWarpEndpoint].
     */
    suspend fun startWarpFinder(profileId: Long, nodeFilter: String): FinderStart =
        finder { it.startWarpFinder(profileId, "", "", 0L, -1L, nodeFilter) }

    /** A WARP search for an editor's unsaved [draft]: its type, outbound, id (0 for a new profile) and group. */
    suspend fun startWarpFinder(draft: ProxyEntity, nodeFilter: String): FinderStart {
        val type = draft.type
        val json = draft.outbound.exportToJson().toCompact()
        return finder { it.startWarpFinder(draft.id, type, json, draft.groupId, draft.handshakeVia, nodeFilter) }
    }

    /** ScanManager::SetWarpFinderNodeFilter for finder run [id]; the last of quick changes is the one that stays. */
    fun setWarpFinderNodeFilter(id: Long, nodeFilter: String) {
        if (id >= 0) return
        nodeFilters[id] = nodeFilter
        scope.launch {
            nodeFilterMutex.withLock {
                nodeFilters.remove(id)?.let { text ->
                    runCatching { CoreServiceClient.call { it.setWarpFinderNodeFilter(id, text) } }.onFailure { Logs.w(it) }
                }
            }
        }
    }

    private suspend fun finder(block: (ICoreService) -> String?): FinderStart = withContext(Dispatchers.IO) {
        try {
            val reply = JsonInput.parseObject(CoreServiceClient.call(block).orEmpty())
            FinderStart(reply.integer("id"), reply.string("error"))
        } catch (e: Exception) {
            Logs.w(e)
            FinderStart(0L, app.getString(R.string.scan_error_unreachable))
        }
    }

    /** ScanManager::Pause: a saved scan keeps its position for a resume; its state says stopping until it has. */
    fun pause(id: Long) = launchCall { it.pauseScan(id) }

    /** Stops run [id] (a finder run, or pauses a saved scan). */
    fun stop(id: Long) = pause(id)

    /** ScanManager::ForgetWarpFinder: stops finder run [id] if it still runs and drops its state. */
    fun forgetWarpFinder(id: Long) {
        if (id >= 0) return
        forgotten.add(id)
        nodeFilters.remove(id)
        mutableRuns.update { it - id }
        launchCall { it.forgetWarpFinder(id) }
    }

    /** Run [id]'s state from the engine now; a saved scan that does not run comes from its row. */
    suspend fun state(id: Long): ScanRunState? = withContext(Dispatchers.IO) {
        try {
            CoreServiceClient.call { it.scanState(id) }
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
    }

    /** Every run the engine has now, for one-off checks; screens collect [runs] instead. */
    suspend fun activeRuns(): List<ScanRunState> = withContext(Dispatchers.IO) {
        try {
            CoreServiceClient.call { it.activeScans() }
        } catch (e: Exception) {
            Logs.w(e)
            emptyList()
        }
    }

    /**
     * MainWindow::applyFoundWarpEndpoint in this process: points stored profile [profileId] at [entry] with the junk or
     * HTTP/2 fallback the run needed ([ScanRunState.warpJunk], [ScanRunState.warpHttp2]), clears its test results and
     * saves it. Returns "" or why not. An editor applies to its own draft with [ScanProfiles.applyWarpEndpoint] instead.
     */
    suspend fun applyWarpEndpoint(profileId: Long, entry: IpListEntry, junk: Boolean, http2: Boolean): String =
        withContext(Dispatchers.IO) {
            try {
                val profile = ProfileManager.getProfile(profileId) ?: return@withContext app.getString(R.string.scan_apply_gone)
                val name = profile.displayName()
                if (!ScanProfiles.applyWarpEndpoint(profile, entry, junk, http2)) {
                    return@withContext app.getString(R.string.scan_apply_not_warp, name)
                }
                val used = ProfileManager.runningUses(profileId)
                ProfileManager.clearTestResults(listOf(profileId))
                EndpointSourceSection.store(profileId, profile.endpointJson)
                ProfileManager.updateOutbound(profile)
                if (ProfileManager.getProfile(profileId) == null) return@withContext app.getString(R.string.scan_apply_gone)
                if (used) needReload()
                ""
            } catch (e: Exception) {
                Logs.w(e)
                e.readableMessage
            }
        }

    private fun launchCall(block: (ICoreService) -> Unit) {
        scope.launch {
            runCatching { CoreServiceClient.call(block) }.onFailure { Logs.w(it) }
        }
    }

    // ------------------------------------------------------------------------------------------------ state

    // A stopped scan has no live log; the last lines stay up until the next run (DialogScanInstance::refreshRun).
    private fun merge(old: ScanRunState?, new: ScanRunState): ScanRunState {
        if (old == null) return new
        return if (!new.running && new.log.isEmpty()) new.copy(log = old.log) else new
    }

    private fun ended(state: ScanRunState): ScanRunState = state.copy(
        running = false,
        stopping = false,
        status = if (state.finder) IpScan.Status.Failed else IpScan.Status.Paused,
        error = state.error.ifEmpty { app.getString(R.string.scan_error_service_died) },
    )

    private fun sync(old: Map<Long, ScanRunState>, states: List<ScanRunState>): Map<Long, ScanRunState> {
        val next = LinkedHashMap<Long, ScanRunState>()
        for (state in states) next[state.id] = merge(old[state.id], state)
        for ((id, state) in old) {
            if (id in next) continue
            when {
                !state.running -> next[id] = state
                // Ended while nothing listened; the row has the rest.
                !state.finder -> Unit
                // Only a restarted :bg loses a finder run it did not forget.
                else -> next[id] = ended(state)
            }
        }
        return next
    }

    // ------------------------------------------------------------------------------------------------ callbacks

    private fun subscriberCount(): Int = mutableRuns.subscriptionCount.value + mutableResults.subscriptionCount.value

    private fun subscribersChanged(count: Int) {
        synchronized(listenerLock) {
            if (count > 0) {
                stopper?.cancel()
                stopper = null
                if (listener == null) listener = scope.launch { listen() }
                return
            }
            if (listener == null || stopper != null) return
            val job = scope.launch(start = CoroutineStart.LAZY) {
                delay(STOP_DELAY_MS)
                synchronized(listenerLock) {
                    if (stopper !== coroutineContext[Job]) return@synchronized
                    stopper = null
                    if (subscriberCount() == 0) {
                        listener?.cancel()
                        listener = null
                    }
                }
            }
            stopper = job
            job.start()
        }
    }

    private suspend fun listen() {
        // A registration that lands after the listener stopped unregisters itself and is ignored meanwhile. The engine
        // delivers in order: onSync first, then every change.
        val active = AtomicBoolean(true)
        val callback = object : IScanCallback.Stub() {
            override fun onSync(states: List<ScanRunState>) {
                if (!active.get()) return
                mutableRuns.update { old -> sync(old, states.filter { it.id !in forgotten }) }
            }

            override fun onState(state: ScanRunState) {
                if (!active.get()) return
                mutableRuns.update { if (state.id in forgotten) it else it + (state.id to merge(it[state.id], state)) }
            }

            override fun onResults(id: Long) {
                if (!active.get() || id in forgotten) return
                mutableResults.tryEmit(id)
            }
        }
        val service = AtomicReference<ICoreService?>()
        val unbind = CoreServiceClient.bindPersistent(
            onConnected = { binder ->
                service.set(binder)
                scope.launch {
                    runCatching { binder.registerScanCallback(callback) }.onFailure { Logs.w(it) }
                    if (!active.get()) runCatching { binder.unregisterScanCallback(callback) }
                }
            },
            onDisconnected = {
                service.set(null)
                if (active.get()) mutableRuns.update { runs -> runs.mapValues { (_, state) -> if (state.running) ended(state) else state } }
            },
        )
        try {
            awaitCancellation()
        } finally {
            active.set(false)
            service.getAndSet(null)?.let { runCatching { it.unregisterScanCallback(callback) } }
            unbind()
        }
    }
}
