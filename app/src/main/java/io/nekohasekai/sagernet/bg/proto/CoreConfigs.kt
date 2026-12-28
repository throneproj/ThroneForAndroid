package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.RouteManager
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.config.ChainStepBuild
import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import io.nekohasekai.sagernet.outbound.config.GeneratedConfig
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.outbound.config.PortLease
import io.nekohasekai.sagernet.outbound.config.ProfileGroup
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.RoutingInput
import io.nekohasekai.sagernet.route.RouteDns
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.scan.EndpointSources

/**
 * The config generator wired to the app: profiles come from the profile table, the settings and the build-time
 * globals from DataStore through [SettingsMapper], the route profile of the profile's group and the rule-set list from
 * RouteManager (main configs only; test configs read only the current profile's own DNS), the landing / front proxy
 * from the profile's group.
 */
object CoreConfigs {

    /** [stored] for one build: a profile whose endpoint source supplies an address is a clone dialing it (generateEndpointApply). */
    internal class DialedProfiles(private val stored: StoredProfiles) : ProfileProvider {
        private val applied = HashMap<Long, Outbound?>()

        override fun get(id: Long): Outbound? {
            if (id in applied) return applied[id]
            return stored.row(id)?.let { EndpointSources.apply(it) }.also { applied[id] = it }
        }

        override fun groupOf(id: Long): ProfileGroup? = stored.groupOf(id)

        override fun handshakeVia(id: Long): Long = stored.handshakeVia(id)
    }

    /** [dns]: the routing profile's own DNS, null for the global one; [settings] must be mapped with the same. */
    private fun generator(
        routing: RoutingInput = RoutingInput.DEFAULT,
        settings: GeneratorSettings,
        dns: RouteDns?,
        stored: StoredProfiles = StoredProfiles(),
    ): ConfigGenerator = ConfigGenerator(DialedProfiles(stored), settings, SettingsMapper.buildContext(dns), routing)

    /**
     * The main config of [profile]; throws with the generator's message when it cannot be built. [deferRuleSets]
     * is GeneratorSettings.deferRuleSets, for a start the user let go without its rule-sets. A config that will run
     * leases its bridge ports to [ports] (ConfigGenerator.build). [route] is the routing profile of the profile's group
     * (RouteIdFor, generate.cpp:2834), and the DNS is that very profile's. [bundledRuleSets] names the unpacked
     * bundled sets a config that will run may start from. [ruleTest] is RoutingInput.ruleTest.
     */
    fun buildMain(
        profile: ProxyEntity,
        deferRuleSets: Boolean = false,
        ports: PortLease? = null,
        route: RouteProfile = RouteManager.routeFor(profile.groupId),
        bundledRuleSets: Set<String> = emptySet(),
        ruleTest: Boolean = false,
    ): GeneratedConfig {
        val routing = SettingsMapper.routingInput(route, ruleTest)
        val dns = routing.profile?.activeDns()
        val settings = SettingsMapper.generatorSettings(dns)
            .copy(deferRuleSets = deferRuleSets, bundledRuleSets = bundledRuleSets)
        val stored = StoredProfiles()
        val generated = EndpointSources.scope {
            generator(routing, settings, dns, stored).build(profile.id, ports)
        }
        if (!generated.ok) error(generated.error ?: "config generation failed")
        for (selector in generated.allSelectors) selector.memberKeys = stored.pathKeys(selector.memberIds)
        return generated
    }

    /**
     * One test config for every candidate at once, each under its own group's landing / front proxy, with the DNS of
     * the current routing profile (BuildTestConfig sets ctx.dns); tests mix groups, so it stays the global one.
     */
    fun buildTest(profileIds: List<Long>, ports: PortLease? = null): GeneratedConfig {
        val dns = RouteManager.customDns(RouteManager.resolveRouteId(-1L))
        return EndpointSources.scope {
            generator(settings = SettingsMapper.generatorSettings(dns), dns = dns).buildTest(profileIds, ports)
        }
    }

    /**
     * The chain editor's hop test (BuildChainStepTestConfig): the unsaved [hops], top first, behind group [groupId]'s
     * front / landing proxy, with the DNS of [buildTest]; in :bg the core checks every hop as IsValid does.
     */
    fun buildChainStepTest(hops: List<Long>, groupId: Long, ports: PortLease? = null): ChainStepBuild {
        val dns = RouteManager.customDns(RouteManager.resolveRouteId(-1L))
        val routing = RoutingInput(
            RoutingInput.DEFAULT.profile, RoutingInput.DEFAULT.catalog, memberCheck = SettingsMapper.memberCheck(),
        )
        return EndpointSources.scope {
            generator(routing, SettingsMapper.generatorSettings(dns), dns).buildChainStepTest(hops, group(groupId), ports)
        }
    }

    /** The landing / front proxy (-1 when unset) and name of a group, null when it does not exist. */
    fun group(groupId: Long): ProfileGroup? {
        val group: ProxyGroup = (if (groupId > 0) SagerDatabase.groupDao.getById(groupId) else null) ?: return null
        val landing = group.landingProxyId.takeIf { it > 0 } ?: -1L
        val front = group.frontProxyId.takeIf { it > 0 } ?: -1L
        return ProfileGroup(groupId, landing, front, group.displayName())
    }
}
