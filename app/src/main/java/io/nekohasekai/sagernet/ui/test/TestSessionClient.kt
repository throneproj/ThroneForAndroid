package io.nekohasekai.sagernet.ui.test

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ICoreService
import io.nekohasekai.sagernet.aidl.ITestSessionCallback
import io.nekohasekai.sagernet.bg.CoreServiceClient
import io.nekohasekai.sagernet.bg.proto.SpeedTestSnapshot
import io.nekohasekai.sagernet.bg.test.TestSpec
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Main-process side of a test session: binds the :bg CoreService for the session, starts it with
 * `ICoreService.startTest` and mirrors every [ITestSessionCallback] event in [state] (at most every 100 ms).
 * :bg persists the results; this only mirrors them. The object outlives activities, so the panel survives rotation.
 */
object TestSessionClient {

    const val RANK_LIMIT = 10

    private const val PUBLISH_INTERVAL_MS = 100L
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val STOP_TIMEOUT_MS = 15_000L

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Logs.w(e) }
    )
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    private val mutableState = MutableStateFlow(TestUiState())

    val state: StateFlow<TestUiState> get() = mutableState

    /** The panel's expanded flag, kept here so it survives the fragment. */
    @Volatile
    var panelExpanded = false

    private var model: TestSessionModel? = null
    private var publishJob: Job? = null
    private var lastPublish = 0L

    /** Tests every member of group [groupId] in list order; a compound test runs [plan]. */
    fun startGroup(kind: Int, groupId: Long, plan: CompoundPlan? = null): Boolean {
        val m = begin(kind, "", groupId, false) ?: return false
        prepare(m) {
            val group = GroupRepo.get(groupId)
            val ids = if (group == null) emptyList() else ProfileManager.memberIds(groupId)
            planned(TestSpec(kind, ids.toLongArray(), scopeLabel = group?.displayName().orEmpty()), plan)
        }
        return true
    }

    /** Tests [profileIds] (a selection or one profile); pass their [groupId] to offer "Sort" afterwards. */
    fun startProfiles(kind: Int, profileIds: List<Long>, groupId: Long = 0L, plan: CompoundPlan? = null): Boolean {
        val m = begin(kind, "", groupId, false) ?: return false
        prepare(m) {
            val ids = profileIds.distinct()
            val label = if (ids.size == 1) {
                ProfileManager.getProfile(ids[0])?.let(::profileLabel).orEmpty()
            } else {
                app.getString(R.string.test_panel_scope_selected, ids.size)
            }
            planned(TestSpec(kind, ids.toLongArray(), scopeLabel = label), plan)
        }
        return true
    }

    private fun planned(spec: TestSpec, plan: CompoundPlan?): TestSpec = plan?.applyTo(spec) ?: spec

    /** Tests the running connection (speed or service check). */
    fun startCurrent(kind: Int): Boolean {
        val label = app.getString(R.string.test_panel_scope_current)
        val m = begin(kind, label, 0L, true) ?: return false
        prepare(m) {
            // The engine ignores profileIds of a test-current spec; the id only keys the row.
            val runningId = ProfileManager.runningProfileId()
            TestSpec(
                kind, if (runningId > 0) longArrayOf(runningId) else LongArray(0), testCurrent = true,
                scopeLabel = label,
            )
        }
        return true
    }

    /** Stops the running session; the engine reports the remaining profiles as aborted. */
    fun stop() {
        var target: TestSessionModel? = null
        var service: ICoreService? = null
        synchronized(lock) {
            val m = model ?: return
            if (!m.running || m.stopRequested) return
            m.stopRequested = true
            m.stopping = true
            if (m.service == null && m.unbind == null) {
                // Still resolving the scope: nothing reached :bg yet.
                finishLocked(m, cancelled = true, failure = TestFailure.NONE)
                return
            }
            // Without a session id startTest is still in flight; its completion sends the stop.
            service = if (m.session != 0) m.service else null
            target = m
            publishLocked()
        }
        val m = target ?: return
        service?.let(::stopRemote)
        scope.launch {
            delay(STOP_TIMEOUT_MS)
            synchronized(lock) { if (m.running) finishLocked(m, cancelled = true, failure = TestFailure.NONE) }
        }
    }

    /** Stops whatever session :bg runs (one this process does not own, e.g. after the UI process restarted). */
    fun stopBackgroundSession() {
        scope.launch(Dispatchers.IO) {
            runCatching { CoreServiceClient.call { it.stopTests() } }.onFailure { Logs.w(it) }
        }
    }

    /** Hides a finished session. */
    fun dismiss() {
        synchronized(lock) {
            if (model?.running == true) return
            model = null
            publishJob?.cancel()
            publishJob = null
            mutableState.value = TestUiState()
        }
    }

    /** The profiles the last test found unavailable count as removed once they are deleted or have another result. */
    fun pruneFailed() {
        scope.launch(Dispatchers.IO) {
            val (m, failed) = synchronized(lock) {
                model?.takeIf { !it.running && it.kind == TestSpec.KIND_URL }?.let { it to it.failedIds() }
            } ?: return@launch
            val gone = failed - ProfileManager.unavailableAmong(failed).toHashSet()
            if (gone.isEmpty()) return@launch
            synchronized(lock) {
                m.markRemoved(gone)
                if (model === m) publishLocked()
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ session

    private fun begin(kind: Int, label: String, groupId: Long, testCurrent: Boolean): TestSessionModel? {
        synchronized(lock) {
            if (model?.running == true) return null
            val m = TestSessionModel(kind, label, groupId, testCurrent)
            model = m
            publishJob?.cancel()
            publishJob = null
            publishLocked()
            return m
        }
    }

    private fun prepare(m: TestSessionModel, resolve: suspend () -> TestSpec) {
        scope.launch(Dispatchers.IO) {
            val spec = try {
                val resolved = resolve()
                val speedMode = DataStore.speedTestMode
                val speedTimeoutMs = DataStore.speedTestTimeoutMs
                val concurrency = DataStore.testConcurrent
                synchronized(lock) {
                    if (!m.running) return@launch
                    m.speedMode = speedMode
                    m.speedTimeoutMs = speedTimeoutMs
                    m.concurrency = concurrency
                    if (resolved.scopeLabel.isNotEmpty()) m.scopeLabel = resolved.scopeLabel
                    m.setIds(resolved.profileIds)
                    publishLocked()
                }
                resolved
            } catch (e: Exception) {
                Logs.w(e)
                synchronized(lock) { finishLocked(m, cancelled = true, failure = TestFailure.UNREACHABLE) }
                return@launch
            }
            if (!spec.testCurrent && spec.profileIds.isEmpty()) {
                synchronized(lock) { finishLocked(m, cancelled = false, failure = TestFailure.EMPTY) }
                return@launch
            }
            connect(m, spec)
        }
    }

    private fun connect(m: TestSessionModel, spec: TestSpec) {
        val callback = SessionCallback(m)
        val unbind = try {
            CoreServiceClient.bindPersistent(
                onConnected = { service -> onConnected(m, spec, callback, service) },
                onDisconnected = {
                    synchronized(lock) {
                        if (m.running) finishLocked(m, cancelled = true, failure = TestFailure.CORE_DIED) else release(m)
                    }
                },
            )
        } catch (e: Exception) {
            Logs.w(e)
            synchronized(lock) { finishLocked(m, cancelled = true, failure = TestFailure.UNREACHABLE) }
            return
        }
        synchronized(lock) {
            m.unbind = unbind
            if (!m.running) release(m)
        }
        scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            synchronized(lock) {
                if (m.running && m.service == null) finishLocked(m, cancelled = true, failure = TestFailure.UNREACHABLE)
            }
        }
    }

    private fun onConnected(m: TestSessionModel, spec: TestSpec, callback: SessionCallback, service: ICoreService) {
        synchronized(lock) {
            // A reconnection after :bg restarted: the session already ended with CORE_DIED.
            if (m.service != null || !m.running) return
            m.service = service
            if (m.stopRequested) {
                finishLocked(m, cancelled = true, failure = TestFailure.NONE)
                return
            }
        }
        scope.launch(Dispatchers.IO) {
            val session = try {
                service.startTest(spec, callback)
            } catch (e: Exception) {
                Logs.w(e)
                -2
            }
            var stopNow = false
            synchronized(lock) {
                if (!m.running) {
                    stopNow = session > 0
                } else when {
                    session > 0 -> {
                        if (m.session == 0) m.session = session
                        m.preparing = false
                        stopNow = m.stopRequested
                        publishLocked()
                    }

                    session == -1 -> finishLocked(m, cancelled = false, failure = TestFailure.BUSY)
                    else -> finishLocked(m, cancelled = true, failure = TestFailure.UNREACHABLE)
                }
            }
            if (stopNow) stopRemote(service)
        }
    }

    private fun stopRemote(service: ICoreService) {
        scope.launch(Dispatchers.IO) {
            runCatching { service.stopTests() }.onFailure { Logs.w(it) }
        }
    }

    private fun finishLocked(m: TestSessionModel, cancelled: Boolean, failure: TestFailure) {
        if (!m.running) return
        m.finish(cancelled || m.stopRequested, failure)
        if (model === m) {
            publishJob?.cancel()
            publishJob = null
            publishLocked()
        }
        release(m)
        // :bg has already deleted what auto_clear_unavailable covers.
        pruneFailed()
    }

    private fun release(m: TestSessionModel) {
        val unbind = m.unbind ?: return
        m.unbind = null
        m.service = null
        main.post(unbind)
    }

    // ------------------------------------------------------------------------------------------------ publishing

    private fun schedulePublishLocked() {
        if (publishJob != null) return
        val wait = PUBLISH_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastPublish)
        if (wait <= 0) {
            publishLocked()
            return
        }
        publishJob = scope.launch {
            delay(wait)
            synchronized(lock) {
                publishJob = null
                publishLocked()
            }
        }
    }

    private fun publishLocked() {
        val m = model ?: return
        lastPublish = SystemClock.elapsedRealtime()
        mutableState.value = m.snapshot()
        val missing = m.takeMissingNames()
        if (missing.isNotEmpty()) resolveNames(m, missing)
    }

    private fun resolveNames(m: TestSessionModel, ids: List<Long>) {
        scope.launch(Dispatchers.IO) {
            val found = try {
                ProfileManager.getProfiles(ids).associate { it.id to profileLabel(it) }
            } catch (e: Exception) {
                Logs.w(e)
                emptyMap()
            }
            synchronized(lock) {
                m.putNames(ids.associateWith { found[it].orEmpty() })
                if (model === m) schedulePublishLocked()
            }
        }
    }

    private fun profileLabel(profile: ProxyEntity): String =
        profile.name?.takeIf { it.isNotBlank() } ?: profile.displayName()

    private fun event(m: TestSessionModel, block: TestSessionModel.() -> Unit) {
        synchronized(lock) {
            if (!m.running) return
            m.block()
            if (model === m) schedulePublishLocked()
        }
    }

    private class SessionCallback(private val m: TestSessionModel) : ITestSessionCallback.Stub() {

        override fun onStarted(session: Int, kind: Int, total: Int) {
            synchronized(lock) {
                if (!m.running) return
                m.onStarted(session, total)
                if (model === m) publishLocked()
            }
        }

        override fun onUrlResult(profileId: Long, latency: Int, error: String?) =
            event(m) { onUrlResult(profileId, latency, error.orEmpty()) }

        override fun onIpResult(profileId: Long, ip: String?, country: String?, error: String?) =
            event(m) { onIpResult(profileId, ip.orEmpty(), country.orEmpty(), error.orEmpty()) }

        override fun onSpeedProgress(snapshot: SpeedTestSnapshot?) {
            if (snapshot != null) event(m) { onSpeedProgress(snapshot) }
        }

        override fun onSpeedResult(
            profileId: Long, dl: String?, ul: String?, latency: Int, country: String?, error: String?,
        ) = event(m) { onSpeedResult(profileId, dl.orEmpty(), ul.orEmpty(), latency, country.orEmpty(), error.orEmpty()) }

        override fun onServiceResult(profileId: Long, error: String?) =
            event(m) { onServiceResult(profileId, error.orEmpty()) }

        override fun onDone(session: Int, cancelled: Boolean) {
            synchronized(lock) { finishLocked(m, cancelled, TestFailure.NONE) }
        }

        override fun onStep(session: Int, kind: Int, profileIds: LongArray?) {
            synchronized(lock) {
                if (!m.running) return
                m.beginStep(kind, profileIds ?: LongArray(0))
                if (model === m) publishLocked()
            }
        }
    }
}
