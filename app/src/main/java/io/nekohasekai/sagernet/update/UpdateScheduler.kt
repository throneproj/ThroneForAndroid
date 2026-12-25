package io.nekohasekai.sagernet.update

import android.content.Context
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteCoroutineWorker
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.bg.PeriodicJobs
import io.nekohasekai.sagernet.database.DataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** The Android-only daily update check (updateCheckAuto): a notification when a newer release exists. */
object UpdateScheduler {

    private const val WORK_NAME = "UpdateCheck"

    /** [enabled] overrides updateCheckAuto from a change listener, which runs before the new value is stored. */
    fun schedule(enabled: Boolean? = null) = PeriodicJobs.schedule(WORK_NAME, CheckTask::class.java) {
        if (BuildConfig.IN_APP_UPDATER && (enabled ?: DataStore.updateCheckAuto)) PeriodicJobs.Plan(TimeUnit.DAYS.toSeconds(1)) else null
    }

    class CheckTask(appContext: Context, params: WorkerParameters) : RemoteCoroutineWorker(appContext, params) {
        override suspend fun doRemoteWork(): Result {
            if (!BuildConfig.IN_APP_UPDATER || !DataStore.updateCheckAuto) return Result.success()
            val result = withContext(Dispatchers.IO) { UpdateChecker.check(applicationContext) }
            if (result is UpdateChecker.Result.Available) {
                val offer = result.offer
                if (offer.versionCode == 0L || offer.versionCode != DataStore.updateSkippedVersionCode) {
                    UpdateNotifications.available(applicationContext, offer)
                }
            }
            return Result.success()
        }
    }
}
