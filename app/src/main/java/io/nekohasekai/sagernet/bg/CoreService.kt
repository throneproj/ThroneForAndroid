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
import io.nekohasekai.sagernet.bg.scan.StartMode
import io.nekohasekai.sagernet.bg.test.ChainStepRunner
import io.nekohasekai.sagernet.bg.test.ServiceDefinitions
import io.nekohasekai.sagernet.bg.test.TestEngine
import io.nekohasekai.sagernet.bg.test.TestSpec
import io.nekohasekai.sagernet.group.SubscriptionQueue
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf

// Always-bindable :bg host for the probe boxes, so the main process never loads the core.
class CoreService : Service() {

    private val binder = object : ICoreService.Stub() {

        override fun startTest(spec: TestSpec, cb: ITestSessionCallback): Int = TestEngine.start(spec, cb)

        override fun stopTests() = TestEngine.stop()

        override fun runningTestSession(): Int = TestEngine.runningSession()

        override fun startChainStepTest(hops: LongArray?, gid: Long, cb: IChainStepCallback): Boolean =
            ChainStepRunner.start(hops?.toList().orEmpty(), gid, cb)

        override fun stopChainStepTest() = TestEngine.stopExclusive()

        override fun refreshGroup(gid: Long, showDiff: Boolean) = SubscriptionQueue.refreshGroup(gid, showDiff)

        override fun refreshAll(onlyAllowed: Boolean) = SubscriptionQueue.refreshAll(onlyAllowed)

        override fun subscribeUrl(url: String, name: String?, autoUpdate: Boolean): Long =
            SubscriptionQueue.subscribeUrl(url, name.orEmpty(), autoUpdate)

        override fun importUrl(url: String, gid: Long) = SubscriptionQueue.importUrl(url, gid)

        override fun importFiles(paths: Array<String>?, gid: Long, fileNames: Array<String>?) =
            SubscriptionQueue.importFiles(paths?.toList().orEmpty(), gid, fileNames?.toList().orEmpty())

        override fun groupAction(gid: Long, action: String): String = SubscriptionQueue.groupAction(gid, action)

        override fun resolveProfiles(ids: LongArray?): String = SubscriptionQueue.resolveProfiles(ids?.toList().orEmpty())

        override fun registerSubscriptionCallback(cb: ISubscriptionCallback) = SubscriptionQueue.register(cb)

        override fun unregisterSubscriptionCallback(cb: ISubscriptionCallback) = SubscriptionQueue.unregister(cb)

        override fun warpRegister(
            tunnelType: String,
            proxy: String?,
            apiHosts: Array<String>?,
            tlsFragment: Boolean,
            tlsRecordFragment: Boolean,
            tlsFragmentFallbackDelay: String?,
        ): String = WarpRegistration.register(
            tunnelType, proxy.orEmpty(), apiHosts ?: emptyArray(),
            tlsFragment, tlsRecordFragment, tlsFragmentFallbackDelay.orEmpty(),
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
            nodeFilter: String?,
        ): String {
            val (id, error) =
                ScanEngine.startWarpFinder(profileId, draftType.orEmpty(), draftJson.orEmpty(), gid, nodeFilter.orEmpty())
            return jsonObjectOf("id" to id, "error" to error).toCompact()
        }

        override fun setWarpFinderNodeFilter(id: Long, nodeFilter: String?) =
            ScanEngine.setWarpFinderNodeFilter(id, nodeFilter.orEmpty())

        override fun pauseScan(id: Long) = ScanEngine.pause(id)

        override fun stopAllScans(persist: Boolean) = ScanEngine.stopAll(persist)

        override fun forgetWarpFinder(id: Long) = ScanEngine.forgetWarpFinder(id)

        override fun scanState(id: Long): String = ScanEngine.stateJson(id).orEmpty()

        override fun activeScans(): String = ScanEngine.activeJson()

        override fun deleteScan(scanId: Long, deleteResultList: Boolean): String = ScanEngine.deleteScan(scanId, deleteResultList)

        override fun ensureScanResultList(scanId: Long): Long = ScanEngine.ensureResultList(scanId)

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

    override fun onTimeout(startId: Int, fgsType: Int) = CoreForeground.onTimeout(this)

    override fun onDestroy() {
        CoreForeground.detach(this)
        super.onDestroy()
    }
}
