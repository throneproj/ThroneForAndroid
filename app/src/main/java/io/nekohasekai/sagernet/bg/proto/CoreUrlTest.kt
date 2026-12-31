package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.bg.test.TestTags
import io.nekohasekai.sagernet.bg.test.UrlTestResults
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.completeWith
import io.throneproj.mobile.Instance
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.TestRequest
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicReference

/**
 * The URL test through the running instance's `proxy` outbound (the connection bar's ISagerNetService.urlTest), as a
 * [ProxyEntity.latency] code; throws the error text of a failed one.
 */
suspend fun urlTestCurrent(
    instance: Instance, core: CoreConfig, url: String, timeoutMs: Int, vpnExit: Boolean, checkStall: Boolean,
): Int {
    val request = TestRequest().apply {
        testCurrent = true
        this.url = url
        this.timeoutMs = timeoutMs
        maxConcurrency = 1
        this.checkStall = checkStall
        if (vpnExit) addVPNEndpointTag(CoreConfig.TAG_PROXY)
    }
    val result = AtomicReference(0 to "url test produced no result")
    TestTags.holding(listOf(TestTags.ofCurrent(core.coreConfig), TestTags.CURRENT)) {
        suspendCancellableCoroutine<Unit> { continuation ->
            Mobile.startURLTest(
                instance, CoreRuntime.platform, request,
                UrlTestResults({ false }, { _, latency, error -> result.set(latency to error) }) {
                    continuation.completeWith(Result.success(Unit))
                },
            )
        }
    }
    val (latency, error) = result.get()
    if (latency == ProxyEntity.LATENCY_INCONCLUSIVE) Logs.w("URL test error: $error")
    else if (error.isNotEmpty()) throw IllegalStateException(error)
    return latency
}

/** What a probe box is started with: the config, its Xray half and the tags to measure. */
internal fun CoreConfig.applyTo(request: TestRequest) {
    request.coreConfig = coreConfig
    request.needXray = needXray
    request.xrayConfig = xrayConfig ?: ""
    request.xrayOutboundDNSStrategy = xrayDnsStrategy
    xrayFullConfigs.forEach(request::addXrayFullConfig)
    outboundTags.forEach(request::addOutboundTag)
}
