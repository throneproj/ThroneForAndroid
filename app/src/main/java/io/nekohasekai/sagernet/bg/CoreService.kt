package io.nekohasekai.sagernet.bg

import android.app.Service
import android.content.Intent
import android.os.IBinder
import io.nekohasekai.sagernet.aidl.IChainStepCallback
import io.nekohasekai.sagernet.aidl.ICoreService
import io.nekohasekai.sagernet.aidl.IScanCallback
import io.nekohasekai.sagernet.aidl.ISubscriptionCallback
import io.nekohasekai.sagernet.aidl.ITestSessionCallback
import io.nekohasekai.sagernet.bg.scan.ScanEngine
import io.nekohasekai.sagernet.bg.scan.ScanRunState
import io.nekohasekai.sagernet.bg.scan.StartMode
import io.nekohasekai.sagernet.bg.test.ChainStepRunner
import io.nekohasekai.sagernet.bg.test.ServiceDefinitions
import io.nekohasekai.sagernet.bg.test.TestEngine
import io.nekohasekai.sagernet.bg.test.TestSpec
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.group.SubscriptionQueue
import io.nekohasekai.sagernet.group.SubscriptionRefresh.Surface
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf

// Always-bindable :bg host for the probe boxes, so the main process never loads the core.
class CoreService : Service() {

    private val binder = object : ICoreService.Stub() {

        override fun startTest(spec: TestSpec, cb: ITestSessionCallback): Int = TestEngine.start(spec, cb)

        override fun stopTests() = TestEngine.stop()

        override fun serviceConnected(): Boolean = DataStore.serviceState.connected

        override fun startChainStepTest(hops: LongArray?, gid: Long, cb: IChainStepCallback): Boolean =
            ChainStepRunner.start(hops?.toList().orEmpty(), gid, cb)

        override fun stopChainStepTest() = TestEngine.stopExclusive()

        override fun refreshGroup(gid: Long, first: Boolean) =
            SubscriptionQueue.refreshGroup(gid, if (first) Surface.Report else Surface.Diff, foreground = true)

        override fun refreshAll() = SubscriptionQueue.refreshAll()

        override fun subscribeUrl(url: String, name: String?, autoUpdate: Boolean): Long =
            SubscriptionQueue.subscribeUrl(url, name.orEmpty(), autoUpdate)

        override fun importUrl(url: String, gid: Long): Array<String> = SubscriptionQueue.importUrl(url, gid)

        override fun importFiles(paths: Array<String>, gid: Long, fileNames: Array<String>): Array<String> =
            SubscriptionQueue.importFiles(paths.toList(), gid, fileNames.toList())

        override fun groupAction(gid: Long, action: String): String = SubscriptionQueue.groupAction(gid, action)

        override fun resolveProfiles(ids: LongArray?): String = SubscriptionQueue.resolveProfiles(ids?.toList().orEmpty())

        override fun registerSubscriptionCallback(cb: ISubscriptionCallback) = SubscriptionQueue.register(cb)

        override fun unregisterSubscriptionCallback(cb: ISubscriptionCallback) = SubscriptionQueue.unregister(cb)

        override fun warpRegister(
            tunnelType: String,
            proxy: String?,
            apiHosts: Array<String>?,
            tlsFragmentMethod: String?,
            tlsFragmentFallbackDelay: String?,
        ): String = WarpRegistration.register(
            tunnelType, proxy.orEmpty(), apiHosts ?: emptyArray(),
            tlsFragmentMethod.orEmpty(), tlsFragmentFallbackDelay.orEmpty(),
        )

        override fun genQuicSignature(domain: String?): String = QuicSignature.generate(domain.orEmpty())

        override fun captureDiagnostics(
            durationMs: Int,
            contention: Boolean,
            trace: Boolean,
            attachmentPaths: Array<String>?,
            outputPath: String?,
        ): String = CoreDiagnostics.capture(
            durationMs, contention, trace, attachmentPaths ?: emptyArray(), outputPath.orEmpty()
        )

        override fun stopDiagnostics() = CoreDiagnostics.stop()

        override fun testRoute(requestJson: String?): String = RouteTester.test(requestJson.orEmpty())

        override fun describeServiceChecks(): String = ServiceDefinitions.prepare().list

        override fun startScan(scanId: Long, mode: Int): String {
            val result = ScanEngine.start(scanId, StartMode.of(mode))
            return jsonObjectOf("error" to result.error, "targetsChanged" to result.targetsChanged).toCompact()
        }

        override fun startWarpFinder(
            profileId: Long,
            draftType: String?,
            draftJson: String?,
            gid: Long,
            handshakeVia: Long,
            nodeFilter: String?,
        ): String {
            val (id, error) =
                ScanEngine.startWarpFinder(profileId, draftType.orEmpty(), draftJson.orEmpty(), gid, handshakeVia, nodeFilter.orEmpty())
            return jsonObjectOf("id" to id, "error" to error).toCompact()
        }

        override fun setWarpFinderNodeFilter(id: Long, nodeFilter: String?) =
            ScanEngine.setWarpFinderNodeFilter(id, nodeFilter.orEmpty())

        override fun pauseScan(id: Long) = ScanEngine.pause(id)

        override fun forgetWarpFinder(id: Long) = ScanEngine.forgetWarpFinder(id)

        override fun scanState(id: Long): ScanRunState? = ScanEngine.state(id)

        override fun activeScans(): List<ScanRunState> = ScanEngine.states()

        override fun registerScanCallback(cb: IScanCallback) = ScanEngine.register(cb)

        override fun unregisterScanCallback(cb: IScanCallback) = ScanEngine.unregister(cb)
    }

    override fun onCreate() {
        super.onCreate()
        CoreForeground.attach(this)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        CoreForeground.onStartCommand(this, startId)

    override fun onDestroy() {
        CoreForeground.detach(this)
        super.onDestroy()
    }
}
