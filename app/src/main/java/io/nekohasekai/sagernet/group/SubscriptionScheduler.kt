package io.nekohasekai.sagernet.group

import android.content.Context
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteCoroutineWorker
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.PeriodicJobs
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import java.util.concurrent.ConcurrentHashMap

/**
 * The automatic subscription update (GroupUpdater::CheckAutoUpdate on PeriodicRunner, mainwindow_setup.cpp): each
 * group follows its own [interval] and is due that long after its last successful update or automatic attempt.
 * WorkManager polls at the common period of those intervals and the worker queues the due groups in :bg. Anything
 * [interval] reads changing calls [schedule]; a poll that finds the plan changed reschedules itself.
 *
 * WorkManager honours the initial delay only on the first enqueue, so the polls keep their own grid while manual
 * refreshes move the due times off it: a poll takes every group due before the middle of the next period, which never
 * skips a cycle and starts a group at most half a period early.
 */
object SubscriptionScheduler {

    const val MIN_INTERVAL_MINUTES = 30

    private const val WORK_NAME = "SubscriptionScheduler"

    /** autoAttempts (GroupUpdater.hpp): in :bg memory, so a new :bg process retries a failing group once. */
    private val attempts = ConcurrentHashMap<Long, Long>()

    enum class IntervalSource { SERVER, GROUP, GLOBAL }

    class AutoUpdate(val seconds: Long, val source: IntervalSource)

    /**
     * ResolveAutoUpdate (GroupUpdater.cpp:590-603), null = not updated automatically: the server's
     * profile-update-interval when followed and sent, else the group's interval, else sub_auto_update. A group's own
     * interval or respect-server choice stands while sub_auto_update is off; inherited ones follow it.
     */
    fun resolve(
        group: ProxyGroup,
        global: Int = DataStore.subAutoUpdate,
        respectServer: Boolean = DataStore.subRespectServerInterval,
    ): AutoUpdate? {
        if (group.url.isEmpty() || group.archive || group.skipAutoUpdate) return null
        val options = group.subOptions
        val globalOn = global >= MIN_INTERVAL_MINUTES
        val serverHours = group.subInfo.serverInterval
        if ((options.respectServerInterval ?: (globalOn && respectServer)) && serverHours > 0) {
            return AutoUpdate(serverHours * 3600L, IntervalSource.SERVER)
        }
        if (options.updateInterval > 0) {
            return AutoUpdate(maxOf(options.updateInterval, MIN_INTERVAL_MINUTES) * 60L, IntervalSource.GROUP)
        }
        return if (globalOn) AutoUpdate(global * 60L, IntervalSource.GLOBAL) else null
    }

    /** [resolve] in seconds, 0 = not updated automatically. */
    fun interval(
        group: ProxyGroup,
        global: Int = DataStore.subAutoUpdate,
        respectServer: Boolean = DataStore.subRespectServerInterval,
    ): Long = resolve(group, global, respectServer)?.seconds ?: 0L

    /** Whether [group]'s automatic update follows the server's interval when it sends one. */
    fun followsServerInterval(group: ProxyGroup): Boolean = group.subOptions.respectServerInterval
        ?: (DataStore.subAutoUpdate >= MIN_INTERVAL_MINUTES && DataStore.subRespectServerInterval)

    /** autoUpdateDue (GroupUpdater.cpp:519-523): a failed attempt waits the interval too. */
    private fun due(group: ProxyGroup, interval: Long): Long {
        val last = maxOf(group.subLastUpdate, attempts[group.id] ?: 0L)
        return if (last <= 0) 0 else last + interval
    }

    /** The groups updated automatically, with their intervals. */
    private fun automatic(): List<Pair<ProxyGroup, Long>> {
        val global = DataStore.subAutoUpdate
        val respectServer = DataStore.subRespectServerInterval
        return GroupRepo.all().map { it to interval(it, global, respectServer) }.filter { it.second > 0 }
    }

    private fun plan(): PeriodicJobs.Plan? =
        PeriodicJobs.poll(automatic().map { (group, interval) -> interval to due(group, interval) })

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    /** Plans the poll from the groups and the settings; there is none while nothing is updated automatically. */
    fun schedule() = PeriodicJobs.schedule(WORK_NAME, UpdateTask::class.java, ::plan)

    /**
     * CheckAutoUpdate (GroupUpdater.cpp:525-535) for a poll every [period] seconds: queues every group due before the
     * middle of the next period in tab order; returns how many.
     */
    private fun checkAutoUpdate(period: Long): Int {
        val now = nowSeconds()
        val horizon = now + period / 2
        var queued = 0
        for ((group, interval) in automatic()) {
            if (due(group, interval) > horizon) continue
            attempts[group.id] = now
            Logs.i(app.getString(R.string.subs_auto_update_running, group.displayName()))
            // Failures go to the log only (notifyErrors is off for a background refresh).
            SubscriptionQueue.refreshGroup(group.id, SubscriptionRefresh.Surface.Log, foreground = false)
            queued++
        }
        return queued
    }

    class UpdateTask(appContext: Context, params: WorkerParameters) : RemoteCoroutineWorker(appContext, params) {
        override suspend fun doRemoteWork(): Result {
            val period = inputData.getLong(PeriodicJobs.KEY_PERIOD, 0L)
            if (checkAutoUpdate(period.takeIf { it > 0 } ?: (MIN_INTERVAL_MINUTES * 60L)) > 0) SubscriptionQueue.awaitIdle()
            // The plan moved without a reschedule (a restored backup, a server interval, a removed group): follow it.
            if (plan()?.period != period) schedule()
            return Result.success()
        }
    }
}
