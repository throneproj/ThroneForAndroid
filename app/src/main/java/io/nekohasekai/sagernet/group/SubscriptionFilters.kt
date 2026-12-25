package io.nekohasekai.sagernet.group

import androidx.annotation.StringRes
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.bg.ProfileValidator
import io.nekohasekai.sagernet.bg.proto.CoreConfigs
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.GroupSort
import io.nekohasekai.sagernet.database.GroupSortAction
import io.nekohasekai.sagernet.database.GroupSortMethod
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SortInput
import io.nekohasekai.sagernet.database.SubscriptionOptions
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.scan.EndpointSources
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.ResolveRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** The post-update filters (GroupUpdater.cpp:183-296) and the manual group actions that need the core. */
internal object SubscriptionFilters {

    val NOTHING = ProfileManager.DeleteOutcome(true, emptyList(), emptyList())

    /**
     * [report]: the sections to append to the change text. [untested]: members with no known exit country, never
     * removed, as a failed test is no verdict.
     */
    class Outcome(
        @JvmField val report: String,
        @JvmField val deletion: ProfileManager.DeleteOutcome = NOTHING,
        @JvmField val untested: List<Long> = emptyList(),
    )

    /** Rows written per transaction. */
    private const val WRITE_CHUNK = 500

    private fun section(@StringRes heading: Int, names: List<String>): String =
        "\n" + app.getString(heading, names.size) + "\n" + SubscriptionRefresh.notice(names, "[-]", "removed")

    /**
     * Deletes [doomed] and reports [sections], those still in use and the groups that lost their front or landing
     * proxy; after a database error only that is reported.
     */
    private suspend fun delete(gid: Long, doomed: List<ProxyEntity>, sections: String): Outcome {
        val deletion = ProfileManager.batchDeleteProfiles(doomed.map { it.id }, asRead = doomed)
        if (!deletion.ok) {
            SubscriptionRefresh.dbError(gid)
            return Outcome("", deletion)
        }
        val kept = SubscriptionRefresh.keptNotice(ProfileManager.getProfiles(deletion.kept))
        return Outcome(sections + kept + GroupRepo.hopNotice(deletion.clearedHops), deletion)
    }

    /**
     * removeFlagged (GroupUpdater.cpp:208-264): each profile is listed under the first enabled action that claims it.
     * The [members] are loaded only when an action is enabled.
     */
    suspend fun removeFlagged(gid: Long, options: SubscriptionOptions, members: () -> List<ProxyEntity>): Outcome {
        if (!options.removeDuplicates && !options.removeInsecure && !options.removeInvalid) return Outcome("")

        val profiles = members()
        val flagged = HashSet<Long>()
        val doomed = ArrayList<ProxyEntity>()
        val sections = StringBuilder()
        fun claim(heading: Int, matches: (ProxyEntity) -> Boolean) {
            val names = ArrayList<String>()
            for (profile in profiles) {
                if (profile.id in flagged || !matches(profile)) continue
                flagged.add(profile.id)
                doomed.add(profile)
                names.add(profile.outbound.displayTypeAndName())
            }
            if (names.isNotEmpty()) sections.append(section(heading, names))
        }

        if (options.removeDuplicates) {
            // ProfileFilter::Uniq with keep_last=false: the first profile of each key survives.
            val keys = HashSet<String>()
            val keep = HashSet<Long>()
            for (profile in profiles) if (keys.add(profile.dedupKey())) keep.add(profile.id)
            claim(R.string.subs_removed_duplicates) { it.id !in keep }
        }
        if (options.removeInsecure) {
            val skipCert = DataStore.skipCert
            claim(R.string.subs_removed_insecure) { it.outbound.effectiveSecurity(skipCert).isInsecure }
        }
        if (options.removeInvalid) {
            val invalid = ProfileValidator.findInvalid(profiles.filter { it.id !in flagged })
            if (invalid == null) Logs.w(app.getString(R.string.subs_invalid_core_unreachable))
            else claim(R.string.subs_removed_invalid) { it.id in invalid }
        }

        return if (doomed.isEmpty()) Outcome("") else delete(gid, doomed, sections.toString())
    }

    /**
     * applyCountryRules (GroupUpdater.cpp): removes the members [rules] refuse, unless some still await their test and
     * this is not the [final] pass. A refused verdict is remembered only once its profile goes, so a refresh drops that
     * content before it is imported. [verdicts] is updated and stored.
     */
    suspend fun applyCountryRules(
        gid: Long,
        rules: CountryRules,
        verdicts: MutableMap<String, String>,
        final: Boolean,
    ): Outcome {
        val untested = ArrayList<Long>()
        val refused = ArrayList<ProxyEntity>()
        val refusedNames = ArrayList<String>()
        val refusedVerdicts = ArrayList<Pair<String, String>>()
        var accepted = 0
        for (profile in ProfileManager.members(gid)) {
            if (profile.type == SubscriptionRefresh.AUTOSELECTOR) continue
            val country = profile.testCountry.orEmpty().trim().uppercase(Locale.ROOT)
            if (country.isEmpty()) {
                untested.add(profile.id)
                continue
            }
            val content = SubscriptionRefresh.contentKey(profile)
            if (rules.accepts(country)) {
                accepted++
                verdicts[content] = country
                continue
            }
            refused.add(profile)
            refusedNames.add(profile.outbound.displayTypeAndName())
            refusedVerdicts.add(content to country)
        }

        var outcome = Outcome("")
        val decide = refused.isNotEmpty() && (final || untested.isEmpty())
        // Like a fetch the filters would empty: rules that accept none of the tested profiles are likelier wrong than meant.
        if (decide && accepted == 0) {
            outcome = Outcome("\n" + app.getString(R.string.subs_country_none_accepted, refused.size))
        } else if (decide) {
            outcome = delete(gid, refused, section(R.string.subs_removed_countries, refusedNames))
            if (outcome.deletion.ok) verdicts.putAll(refusedVerdicts)
        }
        SubscriptionCountryVerdicts.save(gid, verdicts)
        return Outcome(outcome.report, outcome.deletion, untested)
    }

    /**
     * removeUnavailableAndSort (GroupUpdater.cpp:518-545): the follow-ups of the subscription's URL test. Only what
     * [failed] it ([ProfileManager.stillUnavailable]) is removed, null removes nothing.
     */
    suspend fun removeUnavailableAndSort(group: ProxyGroup, options: SubscriptionOptions, failed: Map<Long, String>?): Outcome {
        var outcome = Outcome("")
        if (options.removeUnavailable && !failed.isNullOrEmpty()) {
            val doomed = ProfileManager.stillUnavailable(ProfileManager.members(group.id), failed)
            val names = doomed.map { it.outbound.displayTypeAndName() }
            if (doomed.isNotEmpty()) {
                outcome = delete(group.id, doomed, section(R.string.subs_removed_unavailable, names))
            }
        }
        if (options.sortByLatency && !GroupSort.sortProfiles(group.id, GroupSortAction(GroupSortMethod.BY_LATENCY))) {
            Logs.i(app.getString(R.string.subs_sort_skipped, group.name))
        }
        return outcome
    }

    /**
     * Remove Invalid (mainwindow_profiles.cpp:366-419) on group [gid] with the running-profile rule; unlike the
     * desktop's manual action it keeps everything while the core is unreachable. Returns the report text.
     */
    suspend fun removeInvalid(gid: Long): String {
        val profiles = ProfileManager.members(gid)
        val found = ProfileValidator.findInvalid(profiles)
            ?: return app.getString(R.string.subs_invalid_core_unreachable).also { Logs.w(it) }
        val invalid = profiles.filter { it.id in found }
        if (invalid.isEmpty()) return app.getString(R.string.subs_no_invalid)
        val sections = section(R.string.subs_removed_invalid, invalid.map { it.outbound.displayTypeAndName() })
        val outcome = delete(gid, invalid, sections)
        val deletion = outcome.deletion
        if (deletion.stopped == null && ProfileManager.runningUsesOther(deletion.deleted)) SubscriptionQueue.reloadNeeded()
        return outcome.report.trim().also { Logs.i(it) }
    }

    /** Resolve Domain for group (on_menu_resolve_domain_triggered): [resolveProfiles] over the members of [gid]. */
    suspend fun resolveDomains(gid: Long): String = resolve(ProfileManager.members(gid))

    /**
     * Resolve Domain for the profiles [ids] (on_menu_resolve_selected_triggered), from any groups; unknown ids are
     * skipped. Returns the report text.
     */
    suspend fun resolveProfiles(ids: List<Long>): String = resolve(ProfileManager.getProfiles(ids))

    /**
     * resolve_profile_domains (mainwindow_profiles.cpp): every profile whose server is a domain takes the first
     * address the core's dns-direct returns, never the system resolver, which the tun answers from FakeIP or
     * dns-remote while the VPN runs. Only answered domains are written back.
     */
    private suspend fun resolve(profiles: List<ProxyEntity>): String = withContext(Dispatchers.IO) {
        val targets = profiles.filter { profile ->
            val address = profile.outbound.getAddress()
            address.isNotEmpty() && !address.isIpAddress() &&
                EndpointSources.serverlessReason(profile) == EndpointSources.Serverless.None
        }
        val resolved = if (targets.isEmpty()) emptyMap<String, String>() else try {
            lookup(targets.map { it.outbound.getAddress() }.distinct())
        } catch (e: Exception) {
            val message = app.getString(R.string.resolve_domains_failed, e.readableMessage)
            Logs.w(message)
            return@withContext message
        }
        val changed = ArrayList<ProxyEntity>()
        for (part in targets.chunked(WRITE_CHUNK)) {
            SagerDatabase.instance.runInTransaction {
                // Read again: an edit made during the lookup stays.
                for (profile in ProfileManager.getProfiles(part.map { it.id })) {
                    val outbound = profile.outbound
                    val address = resolved[outbound.getAddress()] ?: continue
                    val before = profile.outboundJson
                    EndpointSources.replaceServer(outbound, address, 0)
                    profile.putOutbound(outbound)
                    if (profile.outboundJson == before) continue
                    SagerDatabase.proxyDao.updateOutbound(profile.id, profile.type, profile.name, profile.outboundJson)
                    changed.add(profile)
                }
            }
        }
        val byGroup = changed.groupBy({ it.groupId }, { it.id })
        GroupSort.repositionLater(byGroup, SortInput.CONFIG)
        for (groupId in byGroup.keys) GroupRepo.postReload(groupId)
        val report = app.getString(R.string.subs_resolved, changed.size, targets.size)
        Logs.i(report)
        report
    }

    /** Domain -> first address, through the running instance's dns-direct or a probe box of the test config. */
    private fun lookup(domains: List<String>): Map<String, String> {
        val probe = CoreConfigs.buildTest(emptyList())
        if (!probe.ok) error(probe.error.orEmpty())
        val request = ResolveRequest().apply {
            coreConfig = probe.coreConfig
            domains.forEach(::addDomain)
        }
        val results = Mobile.resolveDomains(CoreRuntime.running?.instance, CoreRuntime.platform, request)
        val resolved = HashMap<String, String>()
        while (results.hasNext()) {
            val result = results.next()
            val addresses = result.addresses()
            if (addresses.hasNext()) {
                resolved[result.domain] = addresses.next()
            } else {
                Logs.w(app.getString(R.string.resolve_domain_failed, result.domain, result.error))
            }
        }
        return resolved
    }
}
