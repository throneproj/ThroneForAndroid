package io.nekohasekai.sagernet.bg.test

import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.outbound.config.exitsThroughVpn
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.URLTestHandler
import java.util.concurrent.ConcurrentHashMap

/** URL latency tests (runUrlProbe, TestRunner.cpp): results stream as the core reports them. */
internal class UrlTestRunner(session: TestSession) : LatencySweep(session) {

    override fun start(probe: TestProbe, emit: (ProbeResult) -> Unit, done: () -> Unit) {
        val request = probe.request().apply {
            url = session.options.url
            timeoutMs = session.options.timeoutMs
            maxConcurrency = session.options.concurrency
            checkStall = session.options.checkStall
        }
        // The probe box closes with the test, so the tunnel states are asked for up front.
        val vpn = probe.profileIds.filterTo(HashSet(), StoredProfiles()::exitsThroughVpn)
        probe.tagsOf(vpn).forEach(request::addVPNEndpointTag)
        val results = UrlTestResults(session::cancelled, { tag, latency, error ->
            probe.profileOf(tag)?.let { emit(ProbeResult(it, latency, error = error)) }
        }, done)
        Mobile.startURLTest(null, CoreRuntime.platform, request, results)
    }

    override fun report(results: List<ProbeResult>) = session.reportUrl(results)

    /** BuildTestConfig marks it SetLatency(-1): a failed test with the generator's reason. */
    override fun invalid(profileId: Long, reason: String) = ProbeResult(profileId, latency = -1, error = reason)

    companion object {
        /** The core's errInstanceNotRunning text. */
        const val ERROR_NOT_RUNNING = "instance is not running"
    }
}

/**
 * The one reader of the core's answers to a URL test: [report] gets a tag's result as a [ProxyEntity.latency] code with
 * the error text, 0 for an aborted test. A second result of a tag replaces its first: the VPN tunnel of a failed one is
 * up, or the server of a passed one froze under load.
 */
internal class UrlTestResults(
    private val stopped: () -> Boolean,
    private val report: (tag: String?, latency: Int, error: String) -> Unit,
    private val done: () -> Unit,
) : URLTestHandler {
    // Results may land on another Go thread than the tunnel states.
    private val failed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun onResult(tag: String?, latencyMs: Int, error: String?, inconclusive: Boolean) = guarded {
        val message = testError(error, stopped())
        val latency = when {
            message.isEmpty() -> latencyMs
            ProxyEntity.isTestAborted(message) -> 0
            inconclusive -> ProxyEntity.LATENCY_INCONCLUSIVE
            else -> -1
        }
        if (latency < 0) failed.add(tag.orEmpty())
        report(tag, latency, message)
    }

    override fun onStalled(tag: String?) = guarded { report(tag, ProxyEntity.LATENCY_STALLED, "") }

    override fun onVPNStatus(tag: String?, connected: Boolean, state: String?, err: String?) = guarded {
        if (connected && tag.orEmpty() in failed) report(tag, ProxyEntity.LATENCY_CONNECT_ONLY, "")
    }

    override fun onDone() = guarded(done)
}
