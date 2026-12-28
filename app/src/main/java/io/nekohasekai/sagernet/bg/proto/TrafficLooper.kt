package io.nekohasekai.sagernet.bg.proto

import android.database.sqlite.SQLiteException
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.aidl.TrafficDataBatch
import io.nekohasekai.sagernet.appwidget.Widgets
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.LiveStatsRecorder
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.GroupSort
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SortInput
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class TrafficLooper(val data: BaseService.Data, private val sc: CoroutineScope) {

    companion object {
        private const val TRAFFIC_BATCH_SIZE = 500

        /** The totals are stored every so many ticks of a second: a killed process loses the last minute at most. */
        private const val SAVE_TICKS = 60

        /** The same while the screen is off. The wait stands still while the phone sleeps, so it never wakes it. */
        private const val PARKED_SAVE_MS = 15 * 60_000L
    }

    /** One profile's totals: [rx]/[tx] as shown, [persistedRx]/[persistedTx] what the database already holds. */
    private class ProfileTraffic(val id: Long, var rx: Long, var tx: Long) {
        var persistedRx = rx
        var persistedTx = tx
        var changed = false
        var credited = false
    }

    private var job: Job? = null
    private val stateMutex = Mutex()
    private var trafficUpdater: TrafficUpdater? = null
    private val profiles = LinkedHashMap<Long, ProfileTraffic>()

    // A tag credits every profile its bytes pass through, and a profile sums the tags that carry it.
    private val tagProfiles = LinkedHashMap<String, List<ProfileTraffic>>()

    /** The tags that make up the totals. */
    private var totalTags = emptySet<String>()
    private var sessionTx = 0L
    private var sessionRx = 0L

    private data class LoopSnapshot(
        val speed: SpeedDisplayData,
        val trafficUpdates: ArrayList<TrafficData>,
    )

    /** Bytes a speed test stored for a profile counted here: they join its totals as already persisted. */
    private val credits = ProfileManager.CreditListener { profileId, rx, tx ->
        stateMutex.withLock {
            profiles[profileId]?.apply {
                this.rx += rx
                this.tx += tx
                persistedRx += rx
                persistedTx += tx
                credited = true
            }
        }
    }

    suspend fun stop() {
        ProfileManager.removeCreditListener(credits)
        job?.cancelAndJoin()
        job = null
        LiveStatsRecorder.stopped()
        stateMutex.withLock {
            // Polling pauses with the screen off; the core's counters outlive the box, so collect the rest now.
            try {
                collect()
            } catch (e: Throwable) {
                Logs.w(e)
            }
            save()
            val traffic = profiles.values.map { TrafficData(id = it.id, rx = it.rx, tx = it.tx) }
            if (traffic.isNotEmpty()) {
                val batches = traffic.chunked(TRAFFIC_BATCH_SIZE).map { TrafficDataBatch(ArrayList(it)) }
                data.binder.broadcast { callback -> batches.forEach { callback.cbTrafficUpdate(it) } }
            }
        }
        Logs.d("finally traffic post done")
    }

    /** Stores everything up to now; with the screen off the core still holds what moved since the last tick. */
    suspend fun flush() = stateMutex.withLock { if (collect()) save() }

    /** Writes what moved since the last write as increments, so traffic credited meanwhile (speed tests) stays. */
    private fun save() {
        val moved = profiles.values.filter { it.rx != it.persistedRx || it.tx != it.persistedTx }
        if (moved.isEmpty()) return
        try {
            SagerDatabase.instance.runInTransaction {
                for (item in moved) {
                    SagerDatabase.proxyDao.addTraffic(item.id, item.rx - item.persistedRx, item.tx - item.persistedTx)
                }
            }
        } catch (e: SQLiteException) {
            // The app's other process may write for longer than SQLite waits; the next save takes it along.
            Logs.w(e)
            return
        }
        for (item in moved) {
            item.persistedRx = item.rx
            item.persistedTx = item.tx
        }
        // At the save cadence, like the desktop: a list sorted by traffic moves once a minute at most.
        GroupSort.repositionLater(moved.map { it.id }, SortInput.TRAFFIC)
    }

    fun start() {
        ProfileManager.addCreditListener(credits)
        job = sc.launch { loop() }
    }

    suspend fun resetTraffic(profileIds: LongArray) {
        val targetIds = profileIds.asSequence().filter { it > 0L }.toHashSet()
        if (targetIds.isEmpty()) return

        stateMutex.withLock {
            collect()
            val updates = linkedMapOf<Long, TrafficData>()
            profiles.values.forEach { item ->
                if (item.id > 0L && item.id !in targetIds && item.changed) {
                    updates[item.id] = TrafficData(id = item.id, rx = item.rx, tx = item.tx)
                }
            }
            targetIds.forEach { id ->
                profiles[id]?.apply {
                    rx = 0L
                    tx = 0L
                    persistedRx = 0L
                    persistedTx = 0L
                    changed = false
                }
                updates[id] = TrafficData(id = id, rx = 0L, tx = 0L)
            }
            ProfileManager.resetTraffic(targetIds.toLongArray())
            val batches = updates.values.chunked(TRAFFIC_BATCH_SIZE).map { TrafficDataBatch(ArrayList(it)) }
            data.binder.broadcast(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND) { callback ->
                batches.forEach { callback.cbTrafficUpdate(it) }
            }
        }
    }

    private fun ensureUpdater(proxy: ProxyInstance): TrafficUpdater {
        trafficUpdater?.let { return it }
        profiles.clear()
        tagProfiles.clear()
        val credited = proxy.config.trafficProfiles
        for (profile in ProfileManager.getProfiles(credited.values.flatten().distinct())) {
            profiles[profile.id] = ProfileTraffic(profile.id, profile.rx, profile.tx)
        }
        for ((tag, ids) in credited) tagProfiles[tag] = ids.mapNotNull { profiles[it] }
        Logs.d("counting the traffic of ${credited.size} outbounds for ${profiles.size} profiles")
        totalTags = tagProfiles.keys - proxy.config.carriedTags
        return TrafficUpdater(proxy.box, tagProfiles.keys + CoreConfig.TAG_DIRECT).also { trafficUpdater = it }
    }

    /** One tick: the core's deltas credited to the profiles; false before the box is up. */
    private fun collect(): Boolean {
        val proxy = data.proxy ?: return false
        if (!proxy.isInitialized()) return false
        val updater = ensureUpdater(proxy)
        updater.updateAll()
        for (item in profiles.values) {
            item.changed = item.credited
            item.credited = false
        }
        for ((tag, items) in tagProfiles) {
            val stat = updater.stats[tag] ?: continue
            if (stat.rx == 0L && stat.tx == 0L) continue
            if (tag in totalTags) {
                sessionRx += stat.rx
                sessionTx += stat.tx
            }
            for (item in items) {
                item.rx += stat.rx
                item.tx += stat.tx
                item.changed = true
            }
        }
        return true
    }

    private suspend fun loop() {
        val delayMs = 1000L
        var ticks = 0

        while (currentCoroutineContext().isActive) {
            val proxy = data.proxy
            if (proxy == null || !proxy.isInitialized()) {
                delay(delayMs)
                continue
            }
            // Nothing shows the speed with the screen off: stop waking the core until it is on again (#18).
            val screenOn = data.notification?.screenOn
            if (screenOn != null && !screenOn.value) {
                flush()
                withTimeoutOrNull(PARKED_SAVE_MS) { screenOn.first { it } }
                continue
            }

            val snapshot = stateMutex.withLock {
                if (!collect()) return@withLock null
                currentCoroutineContext().ensureActive()
                if (++ticks % SAVE_TICKS == 0) save()
                val stats = trafficUpdater!!.stats
                var mainTxRate = 0L
                var mainRxRate = 0L
                for (tag in totalTags) {
                    val stat = stats[tag] ?: continue
                    mainTxRate += stat.txRate
                    mainRxRate += stat.rxRate
                }
                val direct = stats[CoreConfig.TAG_DIRECT]
                LiveStatsRecorder.record(mainRxRate, mainTxRate, direct?.rxRate ?: 0L, direct?.txRate ?: 0L, proxy.boxOrNull)
                val trafficUpdates = arrayListOf<TrafficData>()
                for (item in profiles.values) {
                    if (item.id > 0L && item.changed) {
                        trafficUpdates.add(TrafficData(id = item.id, rx = item.rx, tx = item.tx))
                    }
                }
                val snapshot = LoopSnapshot(
                    speed = SpeedDisplayData(
                        mainTxRate,
                        mainRxRate,
                        direct?.txRate ?: 0L,
                        direct?.rxRate ?: 0L,
                        sessionTx,
                        sessionRx,
                    ),
                    trafficUpdates = trafficUpdates,
                )
                if (data.state == BaseService.State.Connected &&
                    data.binder.hasCallback(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
                ) {
                    data.binder.broadcast(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND) { callback ->
                        callback.cbSpeedUpdate(snapshot.speed)
                        snapshot.trafficUpdates.chunked(TRAFFIC_BATCH_SIZE).forEach {
                            callback.cbTrafficUpdate(TrafficDataBatch(ArrayList(it)))
                        }
                    }
                }
                snapshot
            }
            if (snapshot == null) {
                delay(delayMs)
                continue
            }
            currentCoroutineContext().ensureActive()

            data.notification?.postNotificationSpeedUpdate(snapshot.speed)
            Widgets.pushSpeed(app, snapshot.speed.txRateProxy, snapshot.speed.rxRateProxy)

            delay(delayMs)
        }
    }
}
