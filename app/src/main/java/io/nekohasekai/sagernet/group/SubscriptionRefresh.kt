package io.nekohasekai.sagernet.group

import android.net.Uri
import android.os.SystemClock
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.NetworkActions
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.GroupSort
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.database.SubUserInfo
import io.nekohasekai.sagernet.database.SubscriptionOptions
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.`import`.ImportReport
import io.nekohasekai.sagernet.outbound.`import`.ProfileImport
import io.nekohasekai.sagernet.outbound.`import`.ReportAction
import io.nekohasekai.sagernet.validation.vplural
import io.nekohasekai.sagernet.validation.vtr
import kotlinx.coroutines.delay
import java.util.concurrent.Callable

/** GroupUpdater::refresh, importDocuments and afterUrlTest (GroupUpdater.cpp:465-683) over the Room data layer. */
internal object SubscriptionRefresh {

    const val AUTOSELECTOR = "autoselector"

    /** kInsertChunk (GroupUpdater.cpp:23). */
    private const val INSERT_CHUNK = 500

    /** How long a replaced running profile waits for the service to finish stopping. */
    private const val RECONNECT_WAIT_MS = 15_000L

    private val BOM = Char(0xFEFF)

    /** [reported]: the import box went out, so the caller's own count line is skipped (MwArg::Quiet). */
    class ImportResult(@JvmField val gid: Long, @JvmField val count: Int, @JvmField val reported: Boolean = false)

    /**
     * GroupUpdater::Surface: where an update's problems go: the log only (automatic), the diff popup (manual
     * refresh), or a report box (a new subscription's first update).
     */
    enum class Surface { Log, Diff, Report }

    private fun str(id: Int, vararg args: Any): String = app.getString(id, *args)

    /** notice (GroupUpdater.cpp:166-176): a list of 1000 names or more collapses to one count line. */
    fun notice(names: List<String>, prefix: String, action: String): String {
        if (names.size >= 1000) return "$prefix $action ${names.size}\n"
        val sb = StringBuilder()
        for (name in names) sb.append(prefix).append(' ').append(name).append('\n')
        return sb.toString()
    }

    /** reportTitle (GroupUpdater.cpp). */
    private fun reportTitle(surface: Surface, groupName: String): String =
        if (surface == Surface.Report) vtr(R.string.validation_import_title_new, groupName) else vtr(R.string.validation_import_title_update, groupName)

    /** logImportReport (GroupUpdater.cpp). */
    private fun logImportReport(report: ImportReport) = Logs.w(report.text())

    /**
     * refresh and applyRefresh (GroupUpdater.cpp); [notifyErrors]: fetch failures also go to the callbacks. The parse
     * report goes to the log, and with [Surface.Diff] / [Surface.Report] to a popup.
     */
    suspend fun refresh(gid: Long, surface: Surface, notifyErrors: Boolean) {
        val group = GroupRepo.get(gid) ?: return
        if (group.archive) return
        val options = group.subOptions
        val url = group.url.trim()

        val (info, result, routing) = fetchAndParse(group, url, surface, notifyErrors) ?: return
        val parsed = result.outbounds
        // A filtered-out profile never reaches the database; an old one that no longer passes goes stale below.
        val filter = SubscriptionNameFilter.Filter(options, group.name)
        val countryRules = filter.countries.active
        val verdicts = if (countryRules) SubscriptionCountryVerdicts.load(gid) else HashMap<String, String>()
        val servers = if (!filter.active) parsed.map { Arrival(it) } else {
            val arrived = HashSet<String>()
            val admitted = parsed.mapNotNull { outbound ->
                // admitted: a country an earlier IP test found for the same content counts as known and is stamped on it.
                val content = if (countryRules) contentKey(outbound) else ""
                if (countryRules) arrived.add(content)
                val country = verdicts[content].orEmpty()
                if (filter.admits(outbound, country)) Arrival(outbound, content, country) else null
            }
            // Verdicts for content the subscription no longer sends would only grow the store.
            if (countryRules) verdicts.keys.retainAll(arrived)
            admitted
        }
        // Likewise when the filters leave nothing: a provider renaming its servers must not empty the group.
        if (servers.isEmpty()) {
            if (info.valid) saveMetadata(group, info)
            val message = str(R.string.subs_filtered_all_aborted, group.name, parsed.size)
            Logs.w(message)
            if (surface != Surface.Log) SubscriptionQueue.report(gid, reportTitle(surface, group.name), message, true)
            else if (notifyErrors) SubscriptionQueue.error(gid, message)
            return
        }

        val metadata = saveMetadata(group, info)

        // Deleted for good, for the route rules that named them.
        val removed = ArrayList<Long>()
        // Ids a running auto selector can no longer trust: deleted, or same id with new settings.
        val disturbed = ArrayList<Long>()
        val snapshot = loadSnapshot(gid, options, filter, disturbed, removed) ?: return
        val sticky = snapshot.sticky
        val stickyIds = snapshot.stickyIds
        val old = snapshot.old
        val working = snapshot.working
        val cleared = snapshot.cleared
        var stoppedRunning = snapshot.stopped
        val clearedHops = ArrayList(snapshot.clearedHops)
        var dbFailed = false
        val index = ContentIndex(old)
        val sink = ImportSink(gid, if (cleared) null else index)

        Logs.i(">>>>>>>> " + str(R.string.subs_processing))
        for (arrival in servers) sink.add(arrival.outbound, arrival.content, arrival.country)
        sink.finish(old)
        val running = ProfileManager.runningProfileId()
        val updatedRunning = running.takeIf { it > 0L && it in sink.updatedByName }
        Logs.i(">>>>>>>> " + str(R.string.subs_process_complete))
        val report = result.report()
        report.setImported(sink.stored())

        var changeText: String
        if (cleared) {
            changeText = if (sink.entries.size >= 1000) {
                "[+] ${sink.entries.size} profiles\n"
            } else {
                sink.entries.joinToString("") { "[+] ${it.display}\n" }
            }
        } else {
            val plan = SubscriptionReconcile.reconcile(old, sink.entries, index)
            disturbed.addAll(plan.updates)

            val stale = ArrayList<Long>()
            val keptWorking = ArrayList<Long>()
            for (id in plan.stale) (if (id in working) keptWorking else stale).add(id)

            val previousOrder = ProfileManager.memberIds(gid)
            val order = ArrayList(plan.order)
            for ((position, id) in sticky) order.add(minOf(position, order.size), id)

            val outcome = ProfileManager.batchDeleteProfiles(stale)
            if (!outcome.ok) {
                dbError(gid)
                dbFailed = true
            }
            disturbed.addAll(outcome.deleted)
            removed.addAll(outcome.deleted)
            outcome.stopped?.let { stoppedRunning = it }
            clearedHops.addAll(outcome.clearedHops)

            // Survivors of the deletion (the running profile, working ones) return to their previous position.
            val ordered = order.toHashSet()
            val previousPosition = HashMap<Long, Int>(previousOrder.size * 2)
            previousOrder.forEachIndexed { position, id -> previousPosition.putIfAbsent(id, position) }
            fun restore(id: Long): Boolean {
                if (!ordered.add(id)) return false
                order.add(minOf(previousPosition[id] ?: order.size, order.size), id)
                return true
            }
            val keptIds = outcome.kept.filter(::restore)
            val workingIds = keptWorking.filter(::restore)
            val survivors = ProfileManager.getProfiles(keptIds + workingIds).associateBy { it.id }
            val noticeKept = StringBuilder()
            for (id in keptIds) {
                survivors[id]?.let { noticeKept.append("[=] ").append(it.outbound.displayTypeAndName()).append('\n') }
            }
            val workingNames = workingIds.mapNotNull { survivors[it]?.outbound?.displayTypeAndName() }
            ProfileManager.setOrder(gid, order)

            var deletedNames: List<String> = plan.deleted
            if (keptWorking.isNotEmpty()) {
                val doomed = stale.toHashSet()
                deletedNames = old.filter { it.id in doomed }.map { it.display }
            }

            changeText = "\n" + str(
                R.string.subs_change_summary,
                plan.added.size, notice(plan.added, "[+]", "added"),
                plan.updates.size, notice(plan.updated, "[~]", "updated"),
                deletedNames.size, notice(deletedNames, "[-]", "deleted"),
            )
            if (noticeKept.isNotEmpty()) changeText += "\n" + str(R.string.subs_still_in_use, noticeKept.toString())
            if (workingNames.isNotEmpty()) {
                changeText += "\n" + str(R.string.subs_working_kept, notice(workingNames, "[=]", "kept"))
            }
            if (plan.added.isEmpty() && plan.updates.isEmpty() && deletedNames.isEmpty() && keptWorking.isEmpty()) {
                changeText = str(R.string.subs_nothing)
            }
        }
        changeText += GroupRepo.hopNotice(clearedHops)

        val filteredOut = parsed.size - servers.size
        if (filteredOut > 0) changeText += "\n" + str(R.string.subs_filtered_out, filteredOut) + "\n"
        val filtered = SubscriptionFilters.removeFlagged(gid, options) {
            ProfileManager.members(gid).filter { it.id !in stickyIds }
        }
        changeText += filtered.report
        disturbed.addAll(filtered.deleted)
        removed.addAll(filtered.deleted)
        filtered.stopped?.let { stoppedRunning = it }
        if (!filtered.ok) dbFailed = true

        // Country rules judge by an IP test: members with a known country are settled here, the rest once tested.
        // The tester always exists in :bg, so this pass is never final.
        var untested: List<Long> = emptyList()
        if (countryRules) {
            val countries = SubscriptionFilters.applyCountryRules(gid, filter.countries, verdicts, final = false)
            changeText += countries.report
            untested = countries.untested
            disturbed.addAll(countries.deleted)
            removed.addAll(countries.deleted)
            countries.stopped?.let { stoppedRunning = it }
            if (!countries.ok) dbFailed = true
        }

        SubscriptionRouteRebind.rebind(gid, removed, snapshot.routeNames)
        // The subscription's order replaced the list and the arrangement above; a kept sort places the rows again.
        if (disturbed.isNotEmpty() || ProfileManager.memberIds(gid) != snapshot.membersBefore) GroupSort.resortLater(gid)
        // Stamped only once the update went through, so an interrupted one is retried instead of counting as fresh.
        if (!urlChanged(gid, url)) {
            SagerDatabase.groupDao.setSubscriptionInfo(gid, System.currentTimeMillis() / 1000, metadata)
            GroupRepo.postUpdate(gid)
        }

        Logs.i("<<<<<<<< " + str(R.string.subs_change_of_log, group.name) + "\n" + changeText)
        if (report.hasProblems()) logImportReport(report)
        val diffPopup = surface == Surface.Diff && DataStore.subShowChangePopup
        var diffBody = changeText.trim().ifEmpty { str(R.string.subs_nothing) }
        if (diffPopup && report.hasProblems()) diffBody += "\n\n" + vtr(R.string.validation_import_problems) + "\n" + report.text()
        SubscriptionQueue.report(gid, str(R.string.subs_change_of, group.name), diffBody, diffPopup)
        if (!diffPopup && surface != Surface.Log && report.hasProblems()) {
            report.offerLinkedSubscriptions()
            SubscriptionQueue.report(gid, reportTitle(surface, group.name), report.text(), true, report.actions)
        }
        val stopped = stoppedRunning
        if (stopped != null) reconnectSuccessor(gid, stopped) else updatedRunning?.let(::reconnectUpdated)
        SubscriptionQueue.groupChanged(gid, disturbed)
        // GroupUpdater.cpp:996: only after an update that went through.
        if (routing.isNotEmpty() && !dbFailed) SubscriptionRoute.importRoute(gid, routing)

        if (untested.isNotEmpty()) {
            Logs.i(str(R.string.subs_country_testing, untested.size, group.name))
            // The URL test waits for the country test, so it skips the profiles that one removes.
            SubscriptionQueue.requestCountryTest(gid, untested)
            return
        }
        if (options.urlTest) SubscriptionQueue.requestUrlTest(gid, ProfileManager.memberIds(gid).filter { it !in stickyIds })
    }

    /** A parsed profile the filters let in; [content] is its content key when already computed, [country] a known exit country. */
    private class Arrival(@JvmField val outbound: Outbound, @JvmField val content: String = "", @JvmField val country: String = "")

    /**
     * The answer's subscription info, parse result and routing profile value ([SubscriptionRoute.valueOf], "" unless
     * the group imports it), null when the update stops here (already reported). The body dies with this frame
     * instead of living through the whole refresh.
     */
    private suspend fun fetchAndParse(
        group: ProxyGroup,
        url: String,
        surface: Surface,
        notifyErrors: Boolean,
    ): Triple<SubUserInfo, ProfileImport.Result, String>? {
        val gid = group.id
        val identity = RequestIdentity.resolve(group)
        val fetched = SubscriptionFetch.fetch(url, group.name, identity)
        // A new subscription still named after its host takes the server's file name (Remnawave: the user name).
        if (fetched.error == null && surface == Surface.Report && fetched.fileName.isNotEmpty()) {
            val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
            if (group.name == host && renameGroup(gid, host, fetched.fileName)) {
                group.name = fetched.fileName
                GroupRepo.postUpdate(gid)
            }
        }
        if (fetched.hwid.refused()) {
            hwidRefusal(group, identity.sendHwid, fetched.hwid, fetched.subInfo, surface, notifyErrors)
            return null
        }
        if (fetched.error != null) {
            if (surface == Surface.Report) {
                // The group is stored before the download: a failed one is fixed through its own TLS, HTTP and User Agent settings.
                val report = ImportReport()
                report.addFatal(vtr(R.string.validation_import_fetch_failed, fetched.error))
                report.addFatal(vtr(R.string.validation_import_first_download_failed, group.name))
                SubscriptionQueue.report(gid, reportTitle(surface, group.name), report.summary(), true)
            } else if (notifyErrors) {
                SubscriptionQueue.error(gid, fetched.error)
            }
            return null
        }
        val current = GroupRepo.get(gid) ?: return null
        if (current.url.trim() != url) {
            Logs.w(str(R.string.subs_url_changed, group.name))
            return null
        }
        // A body without a single profile is far likelier a broken or blocked response than an emptied subscription:
        // abort before the first write (no deletion, no update time). Parsing writes nothing, so it runs first.
        val info = fetched.subInfo
        val result = parse(fetched.body)
        if (result.outbounds.isEmpty()) {
            val probe = result.report()
            if (looksLikeWebPage(fetched.body)) probe.addFatal(str(R.string.subs_web_page))
            // Panels answer a device or quota limit with an empty list and an announcement saying why.
            if (info.valid) {
                if (info.announce.isNotEmpty()) probe.addFatal(str(R.string.subs_announcement_from, group.name, info.announce))
                saveMetadata(group, info)
            }
            val message = str(R.string.subs_empty_aborted)
            probe.addFatal(message)
            Logs.w("${group.name}: " + probe.text())
            probe.offerLinkedSubscriptions()
            if (surface != Surface.Log) SubscriptionQueue.report(gid, reportTitle(surface, group.name), probe.text(), true, probe.actions)
            else if (notifyErrors) SubscriptionQueue.error(gid, message)
            return null
        }
        val routing = if (current.importSubRoute) SubscriptionRoute.valueOf(fetched.routing, fetched.body) else ""
        return Triple(info, result, routing)
    }

    /**
     * reconnectSuccessor (GroupUpdater.cpp, #2051): the refresh deleted the running profile, so only an unambiguous
     * successor (same type and name) takes over; with none or several, the profile stays stopped.
     */
    private fun reconnectSuccessor(gid: Long, stopped: ProxyEntity) {
        val name = stopped.name.orEmpty()
        val matches = if (name.isEmpty()) emptyList() else {
            SagerDatabase.proxyDao.getNamesByGroup(gid).filter { it.type == stopped.type && it.name == name }
        }
        val display = stopped.outbound.displayTypeAndName()
        if (matches.size != 1) {
            Logs.w(str(R.string.subs_running_removed, display))
            return
        }
        Logs.i(str(R.string.subs_running_replaced, display))
        val successor = matches.first().id
        runOnDefaultDispatcher { startWhenStopped(stopped.id, successor) }
    }

    /**
     * reconnectUpdated (GroupUpdater.cpp, 35abd923): the running profile took a new server by name, so it restarts
     * with it when stopping the active profile is allowed; otherwise the change waits for its next start.
     */
    private fun reconnectUpdated(id: Long) {
        val profile = ProfileManager.getProfile(id) ?: return
        if (ProfileManager.runningProfileId() != id || !ProfileManager.runningUses(id)) return
        val display = profile.outbound.displayTypeAndName()
        if (!DataStore.allowStoppingActiveProfile) {
            Logs.i(str(R.string.subs_running_updated_later, display))
            return
        }
        Logs.i(str(R.string.subs_running_updated_reconnect, display))
        if (DataStore.selectedProxy != id) DataStore.selectedProxy = id
        SagerNet.reloadService()
    }

    /**
     * EngineHost's subscriptionReplacedRunning: the delete only asked the service to stop, so this waits for Stopped
     * before starting the successor. Whatever the user started meanwhile wins.
     */
    private suspend fun startWhenStopped(stoppedId: Long, successor: Long) {
        val deadline = SystemClock.elapsedRealtime() + RECONNECT_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val state = DataStore.serviceState
            if (state == BaseService.State.Stopped) {
                NetworkActions.replaceProfile(stoppedId, successor)
                DataStore.selectedProxy = successor
                try {
                    SagerNet.startService(NetworkActions.Start.RESTART)
                } catch (e: Exception) {
                    Logs.w(e)
                }
                return
            }
            if (state.started && DataStore.currentProfile != stoppedId) return
            delay(200)
        }
    }

    /** The group as the diff starts from it; [routeNames] is [SubscriptionRouteRebind.referencedNames]' result. */
    private class Snapshot(
        @JvmField val sticky: List<Pair<Int, Long>>,
        @JvmField val stickyIds: HashSet<Long>,
        @JvmField val membersBefore: List<Long>,
        @JvmField val routeNames: Map<Long, String>,
        @JvmField val old: ArrayList<OldEntry>,
        @JvmField val working: HashSet<Long>,
        @JvmField val cleared: Boolean,
        @JvmField val stopped: ProxyEntity?,
        @JvmField val clearedHops: List<GroupRepo.HopReference>,
    )

    /**
     * Loads the group once and runs "clear servers before updating"; null after a database error (already reported).
     * The loaded rows, with their parsed outbounds, die with this frame instead of living through the whole refresh.
     */
    private suspend fun loadSnapshot(
        gid: Long,
        options: SubscriptionOptions,
        filter: SubscriptionNameFilter.Filter,
        disturbed: MutableList<Long>,
        removed: MutableList<Long>,
    ): Snapshot? {
        // A stall depends on the user's network, so it costs no server. The filters win over keep_working.
        fun keptWorking(profile: ProxyEntity): Boolean = options.keepWorking &&
            (profile.isWorking() || profile.latency == ProxyEntity.LATENCY_STALLED) &&
            filter.admits(profile.type, profile.testCountry.orEmpty()) { profile.outbound.displayName() }
        // Auto selectors are local state, not servers the remote sent: keep them out of the diff.
        var members = ProfileManager.members(gid)
        val sticky = members.withIndex()
            .filter { it.value.type == AUTOSELECTOR }
            .map { it.index to it.value.id }
        val stickyIds = sticky.mapTo(HashSet()) { it.second }
        val membersBefore = members.map { it.id }
        members = members.filter { it.id !in stickyIds }

        val routeNames = SubscriptionRouteRebind.referencedNames(members)
        var cleared = false
        var stopped: ProxyEntity? = null
        var clearedHops: List<GroupRepo.HopReference> = emptyList()
        if (DataStore.subClear) {
            Logs.i(str(R.string.subs_clearing))
            val doomed = members.filter { !keptWorking(it) }
            val outcome = ProfileManager.batchDeleteProfiles(doomed.map { it.id })
            if (!outcome.ok) {
                val message = str(R.string.subs_db_error_retry)
                Logs.e(message)
                SubscriptionQueue.error(gid, message)
                return null
            }
            disturbed.addAll(outcome.deleted)
            removed.addAll(outcome.deleted)
            stopped = outcome.stopped
            clearedHops = outcome.clearedHops
            // A survivor still belongs to the subscription: fall through to the diff. A row gone meanwhile is none.
            val alive = ProfileManager.memberIds(gid).toHashSet()
            members = members.filter { it.id in alive }
            cleared = members.isEmpty()
        }

        val old = ArrayList<OldEntry>()
        val working = HashSet<Long>()
        if (!cleared) {
            for (profile in members) {
                old.add(
                    OldEntry(
                        profile.id, contentKey(profile), identityKey(profile), profile.outbound.displayTypeAndName(),
                        profile.outbound.name,
                    )
                )
                if (keptWorking(profile)) working.add(profile.id)
            }
        }
        return Snapshot(sticky, stickyIds, membersBefore, routeNames, old, working, cleared, stopped, clearedHops)
    }

    /**
     * importDocuments (GroupUpdater.cpp): a plain import into [gid] (<= 0: the current group). With problems the
     * import box goes out as a popup report; [emptyReason] replaces the generic "nothing found" when nothing is stored.
     * [fileNames]: each document's file base name, see [ProfileImport.parse].
     */
    suspend fun importDocuments(
        gid: Long,
        documents: List<String>,
        emptyReason: String = "",
        fileNames: List<String> = emptyList(),
    ): ImportResult {
        val target = if (gid > 0) gid else GroupRepo.currentId()
        val sink = ImportSink(target, null)
        val report = ImportReport()
        Logs.i(">>>>>>>> " + str(R.string.subs_processing))
        for ((i, document) in documents.withIndex()) {
            val result = parse(document, fileNames.getOrElse(i) { "" })
            report.addAll(result.reports)
            for (outbound in result.outbounds) sink.add(outbound)
        }
        sink.flush()
        Logs.i(">>>>>>>> " + str(R.string.subs_process_complete))
        val count = sink.stored()
        report.setImported(count)
        val lost = sink.entries.size - count
        if (lost > 0) report.addFatal(vplural(R.plurals.validation_import_not_saved, lost))
        if (count == 0) {
            if (emptyReason.isNotEmpty()) report.addFatal(emptyReason)
            else if (!report.hasProblems()) report.addFatal(vtr(R.string.validation_import_none))
        }
        if (!report.hasProblems()) {
            Logs.i(str(R.string.subs_imported, count))
            return ImportResult(target, count)
        }
        // The logged summary already carries the count.
        logImportReport(report)
        report.offerLinkedSubscriptions()
        SubscriptionQueue.report(target, vtr(R.string.validation_import_title), report.text(), true, report.actions)
        return ImportResult(target, count, reported = true)
    }

    /** The group's name when it is still [host], so a rename by the user meanwhile is kept. */
    private fun renameGroup(gid: Long, host: String, name: String): Boolean = SagerDatabase.instance.runInTransaction(Callable {
        val dao = SagerDatabase.groupDao
        val stored = dao.getById(gid) ?: return@Callable false
        if (stored.name != host) return@Callable false
        stored.name = name
        dao.update(stored) > 0
    })

    /** hwidRefusal (GroupUpdater.cpp): the body is the panel's placeholder or an error, so the group keeps its profiles. */
    private suspend fun hwidRefusal(
        group: ProxyGroup,
        sentHwid: Boolean,
        hwid: SubscriptionFetch.HwidAnswer,
        info: SubUserInfo,
        surface: Surface,
        notifyErrors: Boolean,
    ) {
        val report = ImportReport()
        val message = when {
            !sentHwid && hwid.required() -> {
                report.addAction(ReportAction(vtr(R.string.validation_hwid_send_action), ReportAction.SEND_HWID, group.id))
                vtr(R.string.validation_hwid_required, group.name)
            }

            hwid.limitReached -> vtr(R.string.validation_hwid_limit, group.name)
            hwid.blocked -> vtr(R.string.validation_hwid_blocked, group.name)
            else -> vtr(R.string.validation_hwid_rejected, group.name)
        }
        report.addFatal(message)
        if (info.valid) {
            if (info.announce.isNotEmpty()) report.addFatal(str(R.string.subs_announcement_from, group.name, info.announce))
            saveMetadata(group, info)
        }
        logImportReport(report)
        if (surface != Surface.Log) SubscriptionQueue.report(group.id, reportTitle(surface, group.name), report.text(), true, report.actions)
        else if (notifyErrors) SubscriptionQueue.error(group.id, message)
    }

    /** hwidImportRefusal (GroupUpdater.cpp): a one-off download has no group to send the HWID for. */
    fun hwidImportRefusal(sentHwid: Boolean, hwid: SubscriptionFetch.HwidAnswer): String = when {
        !sentHwid && hwid.required() -> vtr(R.string.validation_hwid_import_required)
        hwid.limitReached -> vtr(R.string.validation_hwid_import_limit)
        hwid.blocked -> vtr(R.string.validation_hwid_import_blocked)
        else -> vtr(R.string.validation_hwid_import_rejected)
    }

    /** afterCountryTest (GroupUpdater.cpp): the final pass of the country rules, then the URL test it held back. */
    suspend fun afterCountryTest(gid: Long) {
        val group = GroupRepo.get(gid) ?: return
        if (group.archive) return
        val options = group.subOptions
        val rules = CountryRules.parse(options.countryFilter)
        if (rules.active) {
            val countries = SubscriptionFilters.applyCountryRules(gid, rules, SubscriptionCountryVerdicts.load(gid), final = true)
            var report = countries.report
            if (countries.untested.isNotEmpty()) report += "\n" + str(R.string.subs_country_untested_kept, countries.untested.size)
            if (report.isNotEmpty()) {
                val heading = str(R.string.subs_after_country_test, group.name)
                Logs.i("<<<<<<<< $heading$report")
                SubscriptionQueue.report(gid, heading.removeSuffix(":"), report.trim(), false)
            }
            countries.stopped?.let { reconnectSuccessor(gid, it) }
            SubscriptionQueue.groupChanged(gid, countries.deleted)
        }
        if (options.urlTest) {
            val members = SagerDatabase.proxyDao.getNamesByGroup(gid).filter { it.type != AUTOSELECTOR }.map { it.id }
            SubscriptionQueue.requestUrlTest(gid, members)
        }
    }

    /**
     * afterUrlTest (GroupUpdater.cpp:1483-1495) of the run started at [testedSince] (seconds); a run that was stopped
     * or failed to start (not [completed]) removes nothing.
     */
    suspend fun afterUrlTest(gid: Long, testedSince: Long, completed: Boolean) {
        val group = GroupRepo.get(gid) ?: return
        if (group.archive) return
        val options = group.subOptions
        if (!options.urlTest || (!options.removeUnavailable && !options.sortByLatency)) return

        if (options.removeUnavailable && !completed) {
            Logs.i("The URL test of ${group.name} did not finish; no unavailable profiles were removed.")
        }
        val result = SubscriptionFilters.removeUnavailableAndSort(group, options, testedSince.takeIf { completed })
        if (result.report.isNotEmpty()) {
            val heading = str(R.string.subs_after_url_test, group.name)
            Logs.i("<<<<<<<< $heading${result.report}")
            SubscriptionQueue.report(gid, heading.removeSuffix(":"), result.report.trim(), false)
        }
        SubscriptionQueue.groupChanged(gid, result.deleted)
    }

    /** GroupUpdater.cpp:850-853: an edit of the group's URL meanwhile (or its deletion) makes the answer stale. */
    private fun urlChanged(gid: Long, url: String): Boolean = GroupRepo.get(gid)?.url?.trim() != url

    /** looksLikeWebPage (GroupUpdater.cpp:84-87): a CAPTCHA, bot check or block page instead of a subscription. */
    internal fun looksLikeWebPage(body: String): Boolean {
        val start = body.indexOfFirst { !it.isWhitespace() && it != BOM }
        if (start < 0) return false
        return body.startsWith("<!doctype html", start, ignoreCase = true) || body.startsWith("<html", start, ignoreCase = true)
    }

    /**
     * Stores what the answer said about the subscription (no update time) and returns the column text; a changed
     * profile-update-interval moves a group that follows it to another schedule.
     */
    private suspend fun saveMetadata(group: ProxyGroup, info: SubUserInfo): String {
        val metadata = info.toJsonString()
        SagerDatabase.groupDao.setSubscriptionMetadata(group.id, metadata)
        GroupRepo.postUpdate(group.id)
        if (info.serverInterval != group.subInfo.serverInterval && SubscriptionScheduler.followsServerInterval(group)) {
            SubscriptionScheduler.schedule()
        }
        return metadata
    }

    internal fun dbError(gid: Long) {
        val message = str(R.string.subs_db_error_corrupted)
        Logs.e(message)
        SubscriptionQueue.error(gid, message)
    }

    private fun parse(body: String, fileName: String = ""): ProfileImport.Result =
        ProfileImport.parse(body, SettingsMapper.xrayVlessPreference(), SettingsMapper.buildContext(), fileName)

    /** The stored JSON of a type this build cannot parse is kept as is (re-exporting would drop its fields). */
    internal fun contentKey(profile: ProxyEntity): String = SubscriptionReconcile.contentKey(
        if (profile.outbound.invalid) profile.outboundJson else profile.outbound.exportToJson().toCompact()
    )

    private fun contentKey(outbound: Outbound): String = SubscriptionReconcile.contentKey(outbound.exportToJson().toCompact())

    private fun identityKey(profile: ProxyEntity): String =
        SubscriptionReconcile.identityKey(profile.type, profile.outbound.exportIdentity().toCompact())

    /**
     * ImportSink (GroupUpdater.cpp:112-154): inserts in chunks, claiming old ids by identical content first. Against a
     * [ContentIndex] the rest waits for [finish], where the identity pairs update their old rows in place.
     */
    private class ImportSink(private val gid: Long, private val index: ContentIndex?) {
        val entries = ArrayList<NewEntry>()
        private val chunk = ArrayList<Outbound>()

        /** stored (GroupUpdater.cpp): rows that really reached the database, added or reused from the group. */
        fun stored(): Int = entries.count { it.id > 0 }
        private val entryIndex = ArrayList<Int>()

        /** The entries (by position) waiting for [finish], with their profiles. */
        private val pendingIndex = ArrayList<Int>()
        private val pending = ArrayList<Outbound>()

        /** Known exit countries by entry position, stamped on the rows that store them. */
        private val countries = HashMap<Int, String>()

        /** [content]: the arrival's content key when the caller already has it; [country]: its known exit country. */
        suspend fun add(outbound: Outbound, content: String = "", country: String = "") {
            val entry = NewEntry(outbound.displayTypeAndName())
            if (index != null) {
                entry.content = content.ifEmpty { contentKey(outbound) }
                index.noteArrival(entry.content)
                entry.contentKnown = index.knows(entry.content)
                val oldId = index.claim(entry.content)
                if (oldId != null) {
                    entry.id = oldId
                    entry.reused = true
                    entries.add(entry)
                    return
                }
                if (!entry.contentKnown) {
                    entry.identity = SubscriptionReconcile.identityKey(outbound.type, outbound.exportIdentity().toCompact())
                }
                entry.name = outbound.name
                if (country.isNotEmpty()) countries[entries.size] = country
                pendingIndex.add(entries.size)
                entries.add(entry)
                pending.add(outbound)
                return
            }
            if (country.isNotEmpty()) countries[entries.size] = country
            entryIndex.add(entries.size)
            entries.add(entry)
            chunk.add(outbound)
            if (chunk.size >= INSERT_CHUNK) flush()
        }

        /** The old ids that took an arrival's data by name alone: tested again like a new profile. */
        val updatedByName = HashSet<Long>()

        /** After the last [add]: the paired rows of [old] take their arrival's data, the other arrivals are inserted. */
        suspend fun finish(old: List<OldEntry>) {
            if (index != null) {
                SubscriptionReconcile.pair(old, entries, index)
                val updates = ArrayList<Int>()
                for (k in pending.indices) {
                    val position = pendingIndex[k]
                    if (entries[position].supersedes > 0L) {
                        updates.add(k)
                        continue
                    }
                    entryIndex.add(position)
                    chunk.add(pending[k])
                    if (chunk.size >= INSERT_CHUNK) flush()
                }
                flush()
                for (part in updates.chunked(INSERT_CHUNK)) {
                    val json = part.map { pending[it].exportToJson().toCompact() }
                    // The old row keeps its id, position, pin and traffic; its test results only when paired by identity.
                    SagerDatabase.instance.runInTransaction {
                        val byName = ArrayList<Long>()
                        part.forEachIndexed { i, k ->
                            val entry = entries[pendingIndex[k]]
                            val outbound = pending[k]
                            SagerDatabase.proxyDao.updateOutbound(entry.supersedes, outbound.type, outbound.name, json[i])
                            entry.id = entry.supersedes
                            if (entry.byName) byName.add(entry.supersedes)
                        }
                        if (byName.isNotEmpty()) SagerDatabase.proxyDao.clearTestResults(byName)
                        // Possibly another server: it takes the arrival's known country, like an inserted row.
                        for (k in part) {
                            val position = pendingIndex[k]
                            val entry = entries[position]
                            if (entry.byName) countries[position]?.let { stamp(entry.supersedes, it) }
                        }
                        updatedByName.addAll(byName)
                    }
                }
                pendingIndex.clear()
                pending.clear()
            }
            flush()
        }

        suspend fun flush() {
            if (chunk.isEmpty()) return
            try {
                val rows = ProfileManager.addProfileBatch(chunk, gid)
                val stamped = ArrayList<Pair<Long, String>>()
                rows.forEachIndexed { i, row ->
                    entries[entryIndex[i]].id = row.id
                    countries[entryIndex[i]]?.let { stamped.add(row.id to it) }
                }
                if (stamped.isNotEmpty()) {
                    SagerDatabase.instance.runInTransaction { for ((id, country) in stamped) stamp(id, country) }
                }
            } catch (e: Exception) {
                Logs.w(e)
            }
            chunk.clear()
            entryIndex.clear()
        }

        /** The test columns of a fresh (or cleared) row with only its exit country known. */
        private fun stamp(id: Long, country: String) {
            SagerDatabase.proxyDao.updateTestResult(id, 0, 0L, null, null, country, null, null)
        }
    }
}
