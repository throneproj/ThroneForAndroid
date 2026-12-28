package io.nekohasekai.sagernet.bg.scan

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.ProfileValidator
import io.nekohasekai.sagernet.bg.proto.CoreConfigs
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.RouteManager
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import io.nekohasekai.sagernet.outbound.config.GeneratedConfig
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.scan.EndpointSources

/** Configs::ScanTestTarget: [port] 0 keeps the profile's port. */
internal class ScanTestTarget(@JvmField val address: String, @JvmField val port: Int)

/** Configs::ScanTestBuild: [tagToTarget] maps each outbound tag to its index in the targets. */
internal class ScanTestBuild(
    @JvmField val error: String,
    @JvmField val build: GeneratedConfig? = null,
    @JvmField val tagToTarget: Map<String, Int> = emptyMap(),
)

/** BuildScanTestConfig and ValidateScanBase (generate_test.cpp) on Android's generator. Blocking; :bg only. */
internal object ScanTestConfigs {

    private const val SYNTHETIC_ID_BASE = -1_000_000L

    // scanBaseBlocker / scanCloneBlocker.
    private fun blocker(base: ProxyEntity?): String = when (EndpointSources.serverlessReason(base)) {
        EndpointSources.Serverless.Missing -> app.getString(R.string.endpoint_blocker_missing)
        EndpointSources.Serverless.NoServer -> app.getString(R.string.scan_blocker_no_server, base?.type.orEmpty())
        EndpointSources.Serverless.Realm -> app.getString(R.string.scan_blocker_realm)
        EndpointSources.Serverless.Gateway -> app.getString(R.string.scan_blocker_gateway)
        EndpointSources.Serverless.None -> ""
    }

    /** ValidateScanBase: IsValid on a throwaway copy, so the stored profile's results are never touched; "" = valid. */
    fun validateBase(base: ProxyEntity?): String {
        blocker(base).let { if (it.isNotEmpty()) return it }
        val clone = EndpointSources.deepClone(base!!.type, base.outbound) ?: return app.getString(R.string.scan_base_copy_failed)
        val dns = RouteManager.customDns(RouteManager.resolveRouteId(-1L))
        val ctx = SettingsMapper.buildContext(dns).copy(buildingTestConfig = true)
        val verdict = EndpointSources.scope { ProfileValidator.check(clone, ctx) }
        // The reason of a valid one is a global setting the scan's own build would fail on too.
        if (verdict.validity != ProfileValidator.Validity.Invalid) return verdict.reason
        Logs.w("Invalid ent ${clone.displayTypeAndName()}: ${verdict.reason}")
        return app.getString(R.string.scan_error_profile_invalid)
    }

    /**
     * BuildScanTestConfig: one probe box with [base] cloned onto each target (ids from -1000000 down), without the
     * group's landing / front proxy. A target the profile cannot be pointed at is left out.
     */
    fun build(base: ProxyEntity?, targets: List<ScanTestTarget>): ScanTestBuild = EndpointSources.scope {
        val blocker = blocker(base)
        if (blocker.isNotEmpty()) return@scope ScanTestBuild(blocker)
        val overrides = LinkedHashMap<Long, Outbound>()
        val synthToTarget = HashMap<Long, Int>()
        var nextId = SYNTHETIC_ID_BASE
        for ((index, target) in targets.withIndex()) {
            val item = EndpointSources.cloneWithServer(base!!.type, base.outbound, target.address, target.port) ?: continue
            val id = nextId--
            overrides[id] = item
            synthToTarget[id] = index
        }
        if (overrides.isEmpty()) {
            val error = if (targets.isNotEmpty()) app.getString(R.string.scan_error_cannot_point) else ""
            return@scope ScanTestBuild(error)
        }
        val stored = CoreConfigs.DialedProfiles(StoredProfiles())
        val profiles = object : ProfileProvider by stored {
            override fun get(id: Long): Outbound? = overrides[id] ?: stored.get(id)
            override fun handshakeVia(id: Long): Long = if (id in overrides) base!!.handshakeVia else stored.handshakeVia(id)
        }
        val dns = RouteManager.customDns(RouteManager.resolveRouteId(-1L))
        val build = ConfigGenerator(profiles, SettingsMapper.generatorSettings(dns), SettingsMapper.buildContext(dns))
            .buildScanTest(overrides.keys.toList())
        if (!build.ok) return@scope ScanTestBuild(build.error.orEmpty())
        // Unsupported or vanished candidates are still skipped rather than failing the box.
        if (build.outboundTags.isEmpty() && build.skipped.isNotEmpty()) {
            return@scope ScanTestBuild(build.skipped.values.first().text)
        }
        val tagToTarget = LinkedHashMap<String, Int>()
        for ((tag, id) in build.tagToProfileId) tagToTarget[tag] = synthToTarget[id] ?: -1
        ScanTestBuild("", build, tagToTarget)
    }
}
