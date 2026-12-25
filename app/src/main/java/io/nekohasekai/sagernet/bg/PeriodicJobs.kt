package io.nekohasekai.sagernet.bg

import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.multiprocess.RemoteCoroutineWorker
import androidx.work.multiprocess.RemoteListenableWorker
import androidx.work.multiprocess.RemoteWorkManager
import androidx.work.multiprocess.RemoteWorkerService
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.runOnIoDispatcher
import java.util.concurrent.TimeUnit

/** The periodic jobs of the app: WorkManager wakes their workers in the :bg process while there is a network. */
object PeriodicJobs {

    /** The period a job was registered with, in its input data. */
    const val KEY_PERIOD = "period"

    /** In seconds. */
    class Plan(val period: Long, val initialDelay: Long = 0L)

    /**
     * Registers [worker] as job [name] the way [plan] says, or cancels the job when that is null. UPDATE (app start
     * included) registers it again whatever happened to it, and keeps the current period's start.
     */
    fun schedule(name: String, worker: Class<out RemoteCoroutineWorker>, plan: () -> Plan?) {
        runOnIoDispatcher {
            try {
                val workManager = RemoteWorkManager.getInstance(app)
                val planned = plan()
                if (planned == null) {
                    workManager.cancelUniqueWork(name).get()
                    return@runOnIoDispatcher
                }
                val request = PeriodicWorkRequest.Builder(worker, planned.period, TimeUnit.SECONDS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInitialDelay(planned.initialDelay, TimeUnit.SECONDS)
                    .setInputData(
                        Data.Builder()
                            .putString(RemoteListenableWorker.ARGUMENT_PACKAGE_NAME, app.packageName)
                            .putString(RemoteListenableWorker.ARGUMENT_CLASS_NAME, RemoteWorkerService::class.java.name)
                            .putLong(KEY_PERIOD, planned.period)
                            .build()
                    )
                    .build()
                workManager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.UPDATE, request).get()
            } catch (e: Throwable) {
                Logs.w("$name: scheduling failed", e)
            }
        }
    }

    /**
     * One poll for things that each have an interval and a time they are due next ([dueTimes]): the period is the
     * intervals' greatest common divisor, at least half an hour; null without any.
     */
    fun poll(dueTimes: List<Pair<Long, Long>>): Plan? {
        if (dueTimes.isEmpty()) return null
        val period = dueTimes.fold(0L) { divisor, (interval, _) -> gcd(divisor, interval) }.coerceAtLeast(30 * 60L)
        val next = dueTimes.minOf { (_, due) -> due }
        return Plan(period, (next - System.currentTimeMillis() / 1000).coerceIn(0L, period))
    }

    private tailrec fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)
}
