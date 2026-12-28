package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.ServiceNotification
import io.nekohasekai.sagernet.bg.VpnAuthRuntime
import io.nekohasekai.sagernet.bg.XrayGeoAssets
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorRuntime
import io.nekohasekai.sagernet.bg.stopStep
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class ProxyInstance(profile: ProxyEntity, var service: BaseService.Interface? = null) :
    BoxInstance(profile) {

    var displayProfileName = ServiceNotification.genTitle(profile)

    /** An update of the profile or a reload left the restart to the switch that is on its way. */
    @Volatile
    var outdated = false

    // for TrafficLooper
    @Volatile
    var looper: TrafficLooper? = null

    override fun buildConfig() {
        super.buildConfig()
        // Before what else the start waits for, so that a change to any of them meanwhile gets the reload question.
        DataStore.currentProfile = profile.id
        DataStore.runningProfiles = config.involvedProfileIds.map { it.toString() }
        DataStore.runningRouteId = routeId
        Logs.d(config.coreConfig)
        if (config.needXray) Logs.d(config.xrayConfig ?: "")
        for (selector in config.allSelectors) {
            selector.rejected.forEach { (id, reason) -> Logs.w("auto selector: member $id left out: $reason") }
        }
    }

    override suspend fun init() {
        AutoSelectorRuntime.beforeStart(this)
        super.init()
    }

    override suspend fun onAssetProgress(progress: XrayGeoAssets.Progress?) {
        service?.data?.notification?.postStartProgress(progress?.let(XrayGeoAssets::progressText), progress?.percent ?: -1)
    }

    override fun launch() {
        super.launch() // start box
        AutoSelectorRuntime.onStarted(this)
        VpnAuthRuntime.onStarted(this)
        // Set before launch returns, on the thread close runs on: a close right after the start always finds it.
        looper = service?.let { TrafficLooper(it.data, CoroutineScope(Dispatchers.Default)) }
        looper?.start()
    }

    override fun close() {
        stopStep("auto selector") { AutoSelectorRuntime.onClosed(this) }
        stopStep("VPN sign-in") { VpnAuthRuntime.onClosed(this) }
        stopStep("box") { super.close() }
        stopStep("traffic") { runBlocking { looper?.stop() } }
        looper = null
    }
}
