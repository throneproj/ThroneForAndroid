package io.nekohasekai.sagernet.bg.test

import android.os.Parcelable
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.IChainStepCallback
import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.bg.XrayGeoAssets
import io.nekohasekai.sagernet.bg.proto.CoreConfig
import io.nekohasekai.sagernet.bg.proto.CoreConfigs
import io.nekohasekai.sagernet.bg.proto.applyTo
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.completeWith
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.outbound.config.ChainStepProbe
import io.nekohasekai.sagernet.outbound.config.PortLease
import io.nekohasekai.sagernet.outbound.types.Custom
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.TestRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.parcelize.Parcelize
import java.util.concurrent.ConcurrentHashMap

/** ChainStepResult (TestRunner.h): one probe's verdict, [latency] as [ProxyEntity.latency]. */
@Parcelize
class ChainStepResult(val hop: Int, val alone: Boolean, val latency: Int, val error: String) : Parcelable

/** ChainStepReport (TestRunner.h): a hop equal to the hop count is the group's landing proxy. */
@Parcelize
class ChainStepReport(
    val error: String = "",
    val invalidHops: IntArray = IntArray(0),
    val hasLanding: Boolean = false,
    val aborted: Boolean = false,
    val results: List<ChainStepResult> = emptyList(),
) : Parcelable

/**
 * TestRunner::runChainStepTest in :bg: URL-tests the chain editor's unsaved hops ([CoreConfigs.buildChainStepTest])
 * with the URL test settings, stores nothing and reports once. It holds the engine's session lock for the whole run,
 * so it is refused while a session runs and sessions wait for it.
 */
internal object ChainStepRunner {

    fun start(hops: List<Long>, groupId: Long, callback: IChainStepCallback): Boolean {
        val run = Run(hops, groupId)
        return TestEngine.startExclusive(run::stop) {
            var report = ChainStepReport(aborted = true)
            try {
                report = run.execute()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                report = ChainStepReport(error = e.readableMessage)
            } finally {
                try {
                    callback.onDone(report)
                } catch (e: Exception) {
                    Logs.w(e)
                }
            }
        }
    }

    private class Run(private val hops: List<Long>, private val groupId: Long) {

        @Volatile
        private var stopped = false

        fun stop() {
            stopped = true
        }

        /** Fetches the geo assets that custom Xray outbounds among the hops read; returns why some are missing. */
        private suspend fun ensureGeoAssets(): String {
            val xrayOutbounds = (CoreConfigs.group(groupId)?.wrap(hops) ?: hops).mapNotNull { id ->
                (ProfileManager.getProfile(id)?.outbound as? Custom)?.takeIf { it.isXray() }?.config
            }
            val missing = XrayGeoAssets.missing(XrayGeoAssets.needed(xrayOutbounds))
            return XrayGeoAssets.ensure(missing, abort = { stopped }).values.joinToString("\n")
        }

        suspend fun execute(): ChainStepReport {
            val geoProblem = ensureGeoAssets()
            if (stopped) return ChainStepReport(aborted = true)
            if (geoProblem.isNotEmpty()) return ChainStepReport(geoProblem)
            // The probe box binds the bridge ports late; leased until the test is over.
            val ports = PortLease()
            try {
                val step = CoreConfigs.buildChainStepTest(hops, groupId, ports)
                val invalidHops = step.invalidHops.sorted().toIntArray()
                val build = step.build
                if (step.error.isNotEmpty() || build == null || build.outboundTags.isEmpty()) {
                    return ChainStepReport(step.error, invalidHops, step.hasLanding)
                }
                if (stopped) return ChainStepReport(invalidHops = invalidHops, hasLanding = step.hasLanding, aborted = true)

                val request = TestRequest().apply {
                    CoreConfig.from(build).applyTo(this)
                    url = DataStore.testUrl
                    timeoutMs = DataStore.urlTestTimeoutMs
                    maxConcurrency = DataStore.testConcurrent
                    checkStall = DataStore.urlTestCheckStall
                    step.vpnEndpointTags.forEach { addVPNEndpointTag(it) }
                }
                val results = ConcurrentHashMap<ChainStepProbe, ChainStepResult>()
                try {
                    TestTags.holding(build.outboundTags) {
                        suspendCancellableCoroutine<Unit> { continuation ->
                            Mobile.startURLTest(
                                null, CoreRuntime.platform, request,
                                UrlTestResults({ stopped }, { tag, latency, error ->
                                    step.tagToProbe[tag]?.let { results[it] = ChainStepResult(it.hop, it.alone, latency, error) }
                                }) { continuation.completeWith(Result.success(Unit)) },
                            )
                            // A stop landing while the test starts may have re-armed the core's test context first.
                            if (stopped) Mobile.stopTests()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logs.w(e)
                    val error = e.message?.takeIf { it.isNotBlank() } ?: app.getString(R.string.chain_step_no_answer)
                    return ChainStepReport(error, invalidHops, step.hasLanding)
                }

                val (aborted, finished) = results.values.partition { ProxyEntity.isTestAborted(it.error) }
                return ChainStepReport("", invalidHops, step.hasLanding, aborted.isNotEmpty(), finished)
            } finally {
                ports.close()
            }
        }
    }
}
