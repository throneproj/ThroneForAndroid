package io.nekohasekai.sagernet.bg.test

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ITestSessionCallback
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.app
import io.throneproj.mobile.Mobile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicInteger

/**
 * The :bg test engine behind ICoreService.startTest (the desktop TestRunner): one session at a time under a lock held
 * for the whole sweep; interactive sessions are refused while it is held, [queueUrlTests] waits for it.
 */
object TestEngine {

    /** How long a stopped session may take to wind down before its coroutines are cancelled. */
    private const val STOP_GRACE_MS = 15_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = Mutex()
    private val sessionIds = AtomicInteger()

    @Volatile
    private var current: TestSession? = null

    /** Starts a session and returns its id, or -1 while another session runs. */
    fun start(spec: TestSpec, callback: ITestSessionCallback): Int {
        if (!session.tryLock()) return -1
        val test = TestSession(sessionIds.incrementAndGet(), spec, callback)
        current = test
        test.job = scope.launch {
            try {
                test.run()
            } finally {
                finish(test)
            }
        }
        return test.id
    }

    /** How [stop] reaches the run of [startExclusive] in progress. */
    @Volatile
    private var exclusiveStop: (() -> Unit)? = null

    /**
     * Runs [block] on the engine's scope under the session lock, so no session overlaps it; false while one runs
     * (TestRunner::runChainStepTest's tryLock). [stop] and [stopExclusive] call [onStop] and stop the core's tests.
     */
    fun startExclusive(onStop: () -> Unit, block: suspend () -> Unit): Boolean {
        if (!session.tryLock()) return false
        exclusiveStop = onStop
        scope.launch {
            try {
                block()
            } finally {
                exclusiveStop = null
                session.unlock()
            }
        }
        return true
    }

    /** Stops the run of [startExclusive] in progress, if any; a session is left alone. */
    fun stopExclusive() {
        val onStop = exclusiveStop ?: return
        onStop()
        Mobile.stopTests()
    }

    /** TestRunner::stop: the core aborts what runs, the session starts nothing new and ends with onDone(cancelled). */
    fun stop() {
        val test = current
        if (test == null) {
            exclusiveStop?.invoke()
            Mobile.stopTests()
        } else stop(test)
    }

    /** profile_stop (mainwindow_profile_lifecycle.cpp:419-423): a test of the running box ends with the box. */
    fun onRunningClosed() {
        current?.takeIf { it.spec.testCurrent }?.let { stop(it) }
    }

    private fun stop(test: TestSession) {
        test.stop()
        scope.launch {
            delay(STOP_GRACE_MS)
            test.job?.cancel()
        }
    }

    /** The running session id, 0 when idle. */
    fun runningSession(): Int = current?.id ?: 0

    /** The stats bar tests one profile. Only profiles skipped by the sweep need the live instance. */
    suspend fun testProfileUrl(profileId: Long): Int? {
        check(session.tryLock()) { app.getString(R.string.test_panel_failure_busy) }
        try {
            val spec = TestSpec(TestSpec.KIND_URL, longArrayOf(profileId))
            return TestSession(sessionIds.incrementAndGet(), spec, null).runSingleUrl()
        } finally {
            session.unlock()
        }
    }

    /**
     * Waits for a running session to finish, then URL-tests [ids] and persists the results (desktop queueUrlTests);
     * cancelling the caller stops the tests. [onResult] gets each stored result on a test thread, a profile possibly
     * twice (a failure, then its Connect OK verdict), never a no-network one. False when the run was stopped or
     * failed.
     */
    suspend fun queueUrlTests(ids: List<Long>, onResult: ((ProxyEntity) -> Unit)? = null): Boolean =
        queue(TestSpec.KIND_URL, ids, onResult)

    /**
     * Waits for a running session to finish, then IP-tests [ids] and persists the results (desktop queueIpTests);
     * cancelling the caller stops the tests. False when the run was stopped or failed.
     */
    suspend fun queueIpTests(ids: List<Long>): Boolean = queue(TestSpec.KIND_IP, ids, null)

    private suspend fun queue(kind: Int, ids: List<Long>, onResult: ((ProxyEntity) -> Unit)?): Boolean {
        if (ids.isEmpty()) return true
        session.lock()
        val test = TestSession(sessionIds.incrementAndGet(), TestSpec(kind, ids.toLongArray()), null, onResult)
        current = test
        try {
            coroutineScope {
                val job = launch(Dispatchers.IO) { test.run() }
                test.job = job
                job.join()
            }
        } finally {
            finish(test)
        }
        return test.completed
    }

    private fun finish(test: TestSession) {
        if (current === test) current = null
        session.unlock()
    }
}
