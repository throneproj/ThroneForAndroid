package io.nekohasekai.sagernet.group

import android.net.Uri
import android.os.RemoteCallbackList
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ISubscriptionCallback
import io.nekohasekai.sagernet.bg.CoreForeground
import io.nekohasekai.sagernet.bg.proto.ProxyInstance
import io.nekohasekai.sagernet.bg.test.TestEngine
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.outbound.`import`.ImportReport
import io.nekohasekai.sagernet.outbound.`import`.ReportAction
import io.nekohasekai.sagernet.validation.vtr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The :bg subscription job queue behind ICoreService (GroupUpdater, GroupUpdater.cpp:321-446): jobs run one at a
 * time in FIFO order; a group is queued at most once; a batch refuses to start while the previous one runs.
 * Jobs requested over AIDL keep CoreService in the foreground; an update reports through [callbacks], the others
 * return or throw their result.
 */
object SubscriptionQueue {

    const val STATE_IDLE = 0
    const val STATE_QUEUED = 1
    const val STATE_RUNNING = 2

    const val ACTION_REMOVE_INVALID = "remove_invalid"
    const val ACTION_RESOLVE_DOMAINS = "resolve_domains"

    /** The directory of [importFiles] payloads, under the app's cache directory. */
    const val IMPORT_DIR = "import"

    private const val FOREGROUND_REASON = "subscriptions"
    private const val MAX_UNHEARD = 64

    val callbacks = RemoteCallbackList<ISubscriptionCallback>()

    /** SubscriptionGroupChanged: [disturbed] profiles were deleted or changed in place (auto selectors re-plan). */
    fun interface GroupChangedListener {
        fun onGroupChanged(gid: Long, disturbed: List<Long>)
    }

    private val groupChangedListeners = CopyOnWriteArrayList<GroupChangedListener>()

    fun addGroupChangedListener(listener: GroupChangedListener) {
        groupChangedListeners.addIfAbsent(listener)
    }

    private class Job(val gid: Long, val batch: Boolean, val foreground: Boolean, val run: suspend () -> Unit)

    // Guards the queue and the state events: a callback registered meanwhile never sees them out of order.
    private val lock = Any()
    private val queue = ArrayDeque<Job>()
    private val pending = HashSet<Long>()
    private var pendingBatch = 0
    private var draining = false
    private var runningGid = -1L

    /** A report, or without a [title] an error. */
    private data class Message(val gid: Long, val title: String?, val text: String, val actions: String = "") {
        fun sendTo(callback: ISubscriptionCallback) =
            if (title == null) callback.onError(gid, text) else callback.onReport(gid, title, text, actions)
    }

    /** What was said while no window was registered, and the service that then needed a reload. */
    private val unheard = LinkedHashSet<Message>()
    private var unheardReload: WeakReference<ProxyInstance>? = null

    /** Queued or running jobs plus URL-test follow-ups not yet queued. */
    private val outstanding = MutableStateFlow(0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ------------------------------------------------------------------------------------------------ callbacks

    fun register(callback: ISubscriptionCallback) {
        synchronized(lock) {
            callbacks.register(callback)
            for (gid in pending) {
                runCatching { callback.onState(gid, if (gid == runningGid) STATE_RUNNING else STATE_QUEUED) }
            }
            for (message in unheard) runCatching { message.sendTo(callback) }
            unheard.clear()
            // Since then the service may have started anew, with the changes.
            val outdated = unheardReload?.get()
            if (outdated != null && outdated === DataStore.baseService?.data?.proxy) runCatching { callback.onReloadNeeded() }
            unheardReload = null
        }
    }

    fun unregister(callback: ISubscriptionCallback) {
        callbacks.unregister(callback)
    }

    private inline fun broadcast(action: (ISubscriptionCallback) -> Unit) {
        synchronized(callbacks) {
            val count = callbacks.beginBroadcast()
            try {
                for (i in 0 until count) {
                    try {
                        action(callbacks.getBroadcastItem(i))
                    } catch (_: Exception) {
                    }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
    }

    private fun stateLocked(gid: Long, state: Int) = broadcast { it.onState(gid, state) }

    /** Reaches the user now or when the next window registers. */
    private fun tell(message: Message) {
        synchronized(lock) {
            if (callbacks.registeredCallbackCount > 0) broadcast(message::sendTo)
            else if (unheard.size < MAX_UNHEARD) unheard.add(message)
        }
    }

    /** A box for the user. */
    internal fun report(gid: Long, title: String, text: String, actions: List<ReportAction> = emptyList()) =
        tell(Message(gid, title, text, ReportAction.toJson(actions)))

    internal fun error(gid: Long, message: String) = tell(Message(gid, null, message))

    /** The running config is older than what it was built from. */
    internal fun reloadNeeded() {
        val running = DataStore.baseService?.data?.proxy ?: return
        synchronized(lock) {
            if (callbacks.registeredCallbackCount > 0) broadcast { it.onReloadNeeded() } else unheardReload = WeakReference(running)
        }
    }

    internal fun groupChanged(gid: Long, disturbed: List<Long>) {
        for (listener in groupChangedListeners) {
            runCatching { listener.onGroupChanged(gid, disturbed) }.onFailure { Logs.w(it) }
        }
    }

    // ------------------------------------------------------------------------------------------------ entry points

    /** RefreshGroup (GroupUpdater.cpp) with the Surface its changes and problems go to. */
    internal fun refreshGroup(gid: Long, surface: SubscriptionRefresh.Surface, foreground: Boolean) {
        val queued = synchronized(lock) {
            if (gid in pending) return@synchronized false
            pending.add(gid)
            enqueueLocked(Job(gid, batch = false, foreground) { SubscriptionRefresh.refresh(gid, surface, foreground) })
            true
        }
        if (!queued) Logs.i(app.getString(R.string.subs_already_queued, groupLabel(gid)))
    }

    /** RefreshAll (GroupUpdater.cpp:347-365) for "Update all": every subscription group in tab order except archived ones. */
    fun refreshAll() {
        val groups = GroupRepo.all()
        val refused = synchronized(lock) {
            if (pendingBatch > 0) return@synchronized true
            for (group in groups) {
                if (group.url.isEmpty() || group.archive) continue
                val gid = group.id
                if (gid in pending) continue
                pending.add(gid)
                pendingBatch++
                enqueueLocked(Job(gid, batch = true, foreground = true) { SubscriptionRefresh.refresh(gid, SubscriptionRefresh.Surface.Log, notifyErrors = true) })
            }
            false
        }
        if (refused) {
            val message = app.getString(R.string.subs_batch_running)
            Logs.i(message)
            error(-1L, message)
        }
    }

    /**
     * SubscribeUrl (GroupUpdater.cpp) and the addsub deep link: a subscription group named [name] (the URL host when
     * blank) that skips automatic updates unless [autoUpdate]; its first refresh is queued without the change window,
     * its problems (a failed download included) go to a report popup. Returns the group id, -1 for an empty address;
     * throws when the group cannot be stored.
     */
    fun subscribeUrl(url: String, name: String, autoUpdate: Boolean): Long {
        val content = url.trim()
        if (content.isEmpty()) return -1L
        val group = try {
            runBlocking {
                GroupRepo.add(
                    ProxyGroup(
                        name = name.trim().ifEmpty { runCatching { Uri.parse(content).host }.getOrNull().orEmpty() },
                        url = content,
                        skipAutoUpdate = !autoUpdate,
                    )
                )
            }
        } catch (e: Exception) {
            Logs.w(e)
            error(e.readableMessage)
        }
        refreshGroup(group.id, SubscriptionRefresh.Surface.Report, foreground = true)
        if (autoUpdate) SubscriptionScheduler.schedule()
        return group.id
    }

    /**
     * ImportUrl (GroupUpdater.cpp:381-390): one fetch with the global identity into group [gid]; returns what
     * [SubscriptionRefresh.importDocuments] does.
     */
    fun importUrl(url: String, gid: Long): Array<String> = runQueued {
        val content = url.trim()
        val identity = RequestIdentity.resolve(null)
        val fetched = SubscriptionFetch.fetch(content, Uri.parse(content).host.orEmpty(), identity)
        if (fetched.hwid.refused()) {
            val refusal = ImportReport()
            refusal.addFatal(SubscriptionRefresh.hwidImportRefusal(identity.sendHwid, fetched.hwid))
            Logs.w(refusal.text())
            return@runQueued arrayOf(vtr(R.string.validation_import_title), refusal.text(), "")
        }
        fetched.error?.let { error(it) }
        val emptyReason = if (SubscriptionRefresh.looksLikeWebPage(fetched.body)) vtr(R.string.validation_import_web_page) else ""
        SubscriptionRefresh.importDocuments(gid, listOf(fetched.body), downloaded = true, emptyReason = emptyReason)
    }

    /**
     * ImportText / ImportFiles (GroupUpdater.cpp) for the texts the main process wrote to [paths] (under
     * cacheDir/[IMPORT_DIR]), as one import with one report; the files are deleted. [fileNames] are the base names of
     * the user's files the texts came from, "" for other text.
     */
    fun importFiles(paths: List<String>, gid: Long, fileNames: List<String>): Array<String> = runQueued {
        val texts = paths.map { path -> File(path).run { readText().also { delete() } } }
        SubscriptionRefresh.importDocuments(gid, texts, downloaded = false, fileNames = fileNames)
    }

    /**
     * The desktop's manual group actions that need the core: [ACTION_REMOVE_INVALID] ("Remove Invalid") and
     * [ACTION_RESOLVE_DOMAINS] ("Resolve Domain for group"). Queued like a refresh so they never race one over the
     * group; returns the report text once done.
     */
    fun groupAction(gid: Long, action: String): String {
        if (action != ACTION_REMOVE_INVALID && action != ACTION_RESOLVE_DOMAINS) {
            return app.getString(R.string.subs_unknown_action, action)
        }
        return runQueued {
            if (action == ACTION_REMOVE_INVALID) SubscriptionFilters.removeInvalid(gid)
            else SubscriptionFilters.resolveDomains(gid)
        }
    }

    /** "Resolve Domain" for chosen profiles (on_menu_resolve_selected_triggered), queued like [groupAction]. */
    fun resolveProfiles(ids: List<Long>): String = runQueued { SubscriptionFilters.resolveProfiles(ids) }

    /** Runs [action] in its turn; a failure is thrown as the one kind of exception whose message crosses the binder. */
    private fun <T> runQueued(action: suspend () -> T): T {
        val result = CompletableDeferred<T>()
        synchronized(lock) {
            enqueueLocked(Job(-1L, batch = false, foreground = true) {
                try {
                    result.complete(action())
                } catch (e: Throwable) {
                    Logs.w(e)
                    result.completeExceptionally(IllegalStateException(e.readableMessage))
                }
            })
        }
        return runBlocking { result.await() }
    }

    /** Suspends until no job is queued or running and no URL-test follow-up is pending. */
    suspend fun awaitIdle() {
        outstanding.first { it == 0 }
    }

    /**
     * startUrlTest (GroupUpdater.cpp:1452-1462): the URL test waits for any running test session; the follow-up
     * goes back through the queue, so it never races another job over the group.
     */
    internal fun requestUrlTest(gid: Long, profileIds: List<Long>) {
        outstanding.update { it + 1 }
        scope.launch {
            try {
                val failed = try {
                    TestEngine.queueUrlTests(profileIds)
                } catch (e: Exception) {
                    if (e is CancellationException) ensureActive() else Logs.w(e)
                    null
                }
                synchronized(lock) {
                    enqueueLocked(Job(-1L, batch = false, foreground = false) {
                        SubscriptionRefresh.afterUrlTest(gid, failed)
                    })
                }
            } finally {
                outstanding.update { it - 1 }
            }
        }
    }

    /**
     * The country tester (SetCountryTester, TestRunner::queueIpTests): an IP test of [profileIds] once no session
     * runs; afterCountryTest goes back through the queue.
     */
    internal fun requestCountryTest(gid: Long, profileIds: List<Long>) {
        outstanding.update { it + 1 }
        scope.launch {
            try {
                try {
                    TestEngine.queueIpTests(profileIds)
                } catch (e: Exception) {
                    if (e is CancellationException) ensureActive() else Logs.w(e)
                }
                synchronized(lock) {
                    enqueueLocked(Job(-1L, batch = false, foreground = false) { SubscriptionRefresh.afterCountryTest(gid) })
                }
            } finally {
                outstanding.update { it - 1 }
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ worker

    private fun enqueueLocked(job: Job) {
        queue.addLast(job)
        outstanding.update { it + 1 }
        if (job.foreground) CoreForeground.acquire(FOREGROUND_REASON)
        if (job.gid >= 0) stateLocked(job.gid, STATE_QUEUED)
        if (draining) return
        draining = true
        scope.launch { drain() }
    }

    private suspend fun drain() {
        while (true) {
            val job = synchronized(lock) {
                val next = queue.removeFirstOrNull()
                if (next == null) {
                    draining = false
                } else if (next.gid >= 0) {
                    runningGid = next.gid
                    stateLocked(next.gid, STATE_RUNNING)
                }
                next
            } ?: return
            try {
                job.run()
            } catch (e: Throwable) {
                // Anything thrown here would otherwise take the whole :bg process (and the VPN) down.
                val message = app.getString(R.string.subs_task_failed, e.readableMessage)
                Logs.w(message, e)
                // A group deleted during its update is no error.
                val gone = runCatching { GroupRepo.get(job.gid) == null }.getOrDefault(false)
                if (job.foreground && !gone) error(job.gid, message)
            } finally {
                synchronized(lock) {
                    runningGid = -1L
                    if (job.gid >= 0) {
                        pending.remove(job.gid)
                        stateLocked(job.gid, STATE_IDLE)
                    }
                    if (job.batch) pendingBatch--
                }
                if (job.foreground) CoreForeground.release(FOREGROUND_REASON)
                outstanding.update { it - 1 }
            }
        }
    }

    private fun groupLabel(gid: Long): String = GroupRepo.get(gid)?.name ?: gid.toString()
}
