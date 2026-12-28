package io.nekohasekai.sagernet.group

import android.content.Context
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteCoroutineWorker
import io.nekohasekai.sagernet.bg.PeriodicJobs
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.RouteManager
import io.nekohasekai.sagernet.database.RouteRepo
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.fetchText
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnIoDispatcher
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.route.RouteShare
import io.nekohasekai.sagernet.route.RuleSets
import io.nekohasekai.sagernet.route.RuleType
import io.nekohasekai.sagernet.route.syncEndpointRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Callable

/** Remote route profiles (RouteUpdater.cpp) and their periodic auto update (route_auto_update). */
object RemoteRouteUpdater {

    /** route_auto_update is sign-encoded minutes and only takes effect from 30 (mainwindow_setup.cpp:1095-1096). */
    const val MIN_INTERVAL_MINUTES = 30

    private const val WORK_NAME = "RemoteRouteUpdater"

    /** The download of RouteUpdate::UpdateProfile (RouteUpdater.cpp): [url] through the rule-set mirror, read as a share. */
    fun fetch(url: String): RouteShare.Imported {
        if (url.isBlank()) return RouteShare.failure("remote URL is empty")
        val body = try {
            fetchText(RuleSets.mirrorLink(url.trim(), DataStore.rulesetMirror))
        } catch (e: Exception) {
            return RouteShare.failure(e.readableMessage)
        }
        refreshRuleSetList()
        return RouteShare.fromShareInput(body, RouteManager.profileIdResolver())
    }

    /** The swap of UpdateProfile: rules, default outbound and, while [p] has none, the name; [p] keeps its own DNS settings. */
    fun adopt(p: RouteProfile, fetched: RouteProfile) {
        replaceRules(p, fetched)
        if (p.name.isBlank()) p.name = fetched.name
        p.remote_last_update = System.currentTimeMillis() / 1000
    }

    private const val RULE_SET_LIST_MAX_AGE_MS = 10 * 60 * 1000L
    private val ruleSetListLock = Any()
    private var ruleSetListCheckedAt = 0L

    /**
     * The fetched rules' rule-set names are checked against srslist.h, so a stale copy would drop the rules that name
     * newly published sets. Refreshed at most once per [RULE_SET_LIST_MAX_AGE_MS] per process; a failure keeps the old copy.
     */
    private fun refreshRuleSetList() {
        synchronized(ruleSetListLock) {
            val now = System.currentTimeMillis()
            if (now - ruleSetListCheckedAt < RULE_SET_LIST_MAX_AGE_MS) return
            ruleSetListCheckedAt = now
            RouteRepo.refreshRuleSetList()?.let { Logs.w("before a remote routing profile update: $it") }
        }
    }

    /** What [update] did: the [error] that stopped it, else whether the profile now routes differently. */
    class Outcome(val error: String?, val changed: Boolean, val warnings: List<String>)

    /** Fetches the rules of [p], a profile as stored, into what is stored of it by then: an edit made meanwhile stays. */
    fun update(p: RouteProfile): Outcome {
        val fetched = fetch(p.remote_url)
        val changed = fetched.profile?.let { saveFetched(p, it) }
        val error = when {
            fetched.profile == null -> fetched.fatal
            changed == null -> "the routing profile was deleted or got another URL during the update"
            else -> null
        }
        val log = listOfNotNull(error) + fetched.warnings
        if (log.isNotEmpty()) Logs.w("Remote routing profile ${p.name}: ${log.joinToString("; ")}")
        return Outcome(error, changed == true, fetched.warnings)
    }

    /** Whether the profile now routes differently; null when it is gone or has another URL than [p] had. */
    private fun saveFetched(p: RouteProfile, fetched: RouteProfile): Boolean? = SagerDatabase.instance.runInTransaction(Callable {
        val stored = RouteManager.get(p.id)?.takeIf { it.remote_url == p.remote_url } ?: return@Callable null
        val updated = stored.copy()
        adopt(updated, fetched)
        if (stored.default_outbound_id != p.default_outbound_id) updated.default_outbound_id = stored.default_outbound_id
        RouteManager.save(updated)
        !RouteManager.sameRouting(stored, updated)
    })

    /**
     * Saves [edited], which the editor read as [original]; whether the profile now routes differently. The rules an
     * update or a subscription stored meanwhile go in, as if they had come after the edits.
     */
    fun saveEdited(edited: RouteProfile, original: RouteProfile?): Boolean = SagerDatabase.instance.runInTransaction(Callable {
        val stored = RouteManager.get(edited.id)
        if (stored != null && original != null) takeUpdate(edited, original, stored)
        RouteManager.save(edited)
        stored != null && !RouteManager.sameRouting(stored, edited)
    })

    private fun takeUpdate(edited: RouteProfile, original: RouteProfile, stored: RouteProfile) {
        // What the editor fetched itself is newer, or from the address it has now.
        if (edited.remote_last_update > stored.remote_last_update || edited.remote_url.trim() != stored.remote_url.trim()) return
        edited.remote_last_update = stored.remote_last_update
        if (RouteManager.sameRouting(original, stored)) return
        val update = stored.copy()
        if (edited.default_outbound_id != original.default_outbound_id) update.default_outbound_id = edited.default_outbound_id
        val wereOff = original.rules.filter { it.remote && it.disabled }.mapTo(HashSet()) { it.name }
        val switchedOn = edited.rules.filter { it.remote && !it.disabled && it.name in wereOff }.mapTo(HashSet()) { it.name }
        update.rules.removeAll { !it.remote }
        for (rule in update.rules) if (rule.name in switchedOn) rule.disabled = false
        replaceRules(edited, update)
    }

    /**
     * UI_update_all_remote_routes (RouteUpdater.cpp) for the profiles with auto update. An update that changed the
     * running routing profile asks for a reload.
     */
    private fun updateAll() {
        var updated = 0
        var failed = 0
        for (id in RouteManager.all().map { it.id }) {
            val p = RouteManager.get(id) ?: continue
            if (!p.is_remote || !p.auto_update || p.remote_url.isBlank()) continue
            Logs.i("Updating remote routing profile: ${p.name}")
            val outcome = update(p)
            if (outcome.error == null) updated++ else failed++
            if (outcome.changed && id == RouteManager.runningRouteId()) SubscriptionQueue.reloadNeeded()
        }
        Logs.i("Remote routing profiles: $updated updated, $failed failed")
    }

    /**
     * handle_add_remote_routes (mainwindow_deeplink.cpp:179-219): each entry is saved at once, prefilled from the
     * routeprofiles snapshot when it has the URL so it works offline, then fetched online in the background.
     * Returns the new profile ids; current_route_id is not changed.
     */
    fun addRemote(entries: List<RouteShare.RemoteEntry>, autoUpdate: Boolean): List<Long> {
        val ids = entries.map { entry ->
            val p = RouteProfile().apply {
                name = entry.name
                is_remote = true
                remote_url = entry.url
                auto_update = autoUpdate
            }
            val snapshot = RouteRepo.snapshot(entry.url)?.let { RouteShare.fromShareInput(it, RouteManager.profileIdResolver()).profile }
            if (snapshot != null) replaceRules(p, snapshot)
            RouteManager.save(p)
        }
        runOnIoDispatcher {
            for (id in ids) {
                val outcome = RouteManager.get(id)?.let(::update) ?: continue
                if (outcome.changed && id == RouteManager.activeRouteId()) needReload()
            }
        }
        return ids
    }

    /**
     * replaceRules (RouteUpdater.cpp): [fetched]'s rules become [p]'s remote ones, [p] takes its default outbound and
     * stops being raw. Local rules stay put, [p]'s endpoints with theirs too, since a remote source never brings any; the
     * fetched rules take the old remote slots in order, extras follow the last slot (the top when there was none: remote
     * takes precedence), and slots left over close up. Rules switched off locally stay off, matched by name. [fetched] is
     * left as it is.
     */
    internal fun replaceRules(p: RouteProfile, fetched: RouteProfile) {
        val remoteAt = ArrayList<Int>()
        val disabledNames = HashSet<String>()
        val rules = ArrayList<RouteRule>()
        p.rules.forEachIndexed { i, rule ->
            if (!rule.remote) {
                rules.add(rule)
            } else {
                remoteAt.add(i)
                if (rule.disabled) disabledNames.add(rule.name)
            }
        }
        p.is_raw = false
        p.raw_route = ""
        var next = if (remoteAt.isEmpty()) 0 else remoteAt.last() + 1
        var placed = 0
        for (rule in fetched.rules) {
            if (rule.type == RuleType.ENDPOINT_PREFERRED_BY.id) continue
            val copy = rule.copy().also {
                if (it.name in disabledNames) it.disabled = true
                it.remote = true
            }
            val at = if (placed < remoteAt.size) remoteAt[placed] else next++
            rules.add(minOf(at, rules.size), copy)
            placed++
        }
        p.rules = rules
        p.default_outbound_id = fetched.default_outbound_id
        p.syncEndpointRules(StoredProfiles())
    }

    /** The periodic update follows route_auto_update; there is none below [MIN_INTERVAL_MINUTES]. */
    fun schedule() = PeriodicJobs.schedule(WORK_NAME, UpdateTask::class.java) {
        val period = DataStore.routeAutoUpdate * 60L
        val sinceLast = System.currentTimeMillis() / 1000 - DataStore.routeAutoUpdateLast
        if (period < MIN_INTERVAL_MINUTES * 60L) null else PeriodicJobs.Plan(period, (period - sinceLast).coerceIn(0L, period))
    }

    class UpdateTask(appContext: Context, params: WorkerParameters) : RemoteCoroutineWorker(appContext, params) {
        override suspend fun doRemoteWork(): Result {
            val interval = DataStore.routeAutoUpdate
            // The setting changed without a reschedule (e.g. a restored backup): follow it from now on.
            if (inputData.getLong(PeriodicJobs.KEY_PERIOD, 0L) != interval * 60L) schedule()
            if (interval < MIN_INTERVAL_MINUTES) return Result.success()
            val now = System.currentTimeMillis() / 1000
            // A run within half an interval of the last one is a re-enqueue, not a new period.
            if (now - DataStore.routeAutoUpdateLast < interval * 60L / 2) return Result.success()
            DataStore.routeAutoUpdateLast = now
            withContext(Dispatchers.IO) { updateAll() }
            return Result.success()
        }
    }
}
