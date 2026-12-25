package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ICoreService
import io.nekohasekai.sagernet.aidl.ISubscriptionCallback
import io.nekohasekai.sagernet.bg.CoreServiceClient
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.outbound.`import`.ReportAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The main process's entry to the :bg subscription queue (the desktop's GroupUpdater: RefreshGroup, RefreshAll,
 * SubscribeUrl, ImportUrl, ImportFiles) over ICoreService. [states] and the updates' [reports] are fed by one callback
 * registration that lives while [states] is collected or an update runs.
 */
object SubscriptionClient {

    /** For the window: an import or change report, a status line (no [title]) or an error. */
    class Report(
        val gid: Long,
        val title: String,
        val text: String,
        val error: Boolean = false,
        /** The report box's buttons. */
        val actions: List<ReportAction> = emptyList(),
    )

    /** The registration outlives the last collector by this much (configuration changes). */
    private const val STOP_DELAY_MS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val mutableStates = MutableStateFlow<Map<Long, Int>>(emptyMap())

    /** gid → 1 queued / 2 running ([SubscriptionQueue.STATE_QUEUED], [SubscriptionQueue.STATE_RUNNING]); absent = idle. */
    val states: StateFlow<Map<Long, Int>> get() = mutableStates

    private val pendingReports = Channel<Report>(64, BufferOverflow.DROP_OLDEST)

    /** What the requests made here ended with. Each report is delivered once, to the window in front or to the next one. */
    val reports: ReceiveChannel<Report> = pendingReports

    init {
        scope.launch {
            var listener: Job? = null
            mutableStates.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { watched ->
                if (watched) {
                    if (listener == null) listener = scope.launch { listen() }
                } else if (listener != null) {
                    delay(STOP_DELAY_MS)
                    while (mutableStates.value.isNotEmpty()) delay(STOP_DELAY_MS)
                    listener?.cancel()
                    listener = null
                }
            }
        }
    }

    fun post(report: Report) {
        pendingReports.trySend(report)
    }

    /** The text of a [ProfileManager.TargetRefusal] (ImportTargetRefusalText, moveRefusalText). */
    fun refusalText(refusal: ProfileManager.TargetRefusal): String = app.getString(
        when (refusal) {
            ProfileManager.TargetRefusal.NOT_FOUND -> R.string.import_target_gone
            ProfileManager.TargetRefusal.ARCHIVED -> R.string.import_target_archived
            ProfileManager.TargetRefusal.BUSY -> R.string.profiles_move_source_updating
        }
    )

    /** Desktop group actions that need the core: "remove_invalid", "resolve_domains"; returns the report text. */
    suspend fun groupAction(gid: Long, action: String): String = withContext(Dispatchers.IO) {
        try {
            val report = CoreServiceClient.call { it.groupAction(gid, action) }.orEmpty()
            GroupRepo.postReload(gid)
            report
        } catch (e: Exception) {
            Logs.w(e)
            e.readableMessage
        }
    }

    /** Resolve Domain for the profiles [ids] of group [gid]; returns the report text. */
    suspend fun resolveProfiles(gid: Long, ids: List<Long>): String = withContext(Dispatchers.IO) {
        try {
            val report = CoreServiceClient.call { it.resolveProfiles(ids.toLongArray()) }.orEmpty()
            GroupRepo.postReload(gid)
            report
        } catch (e: Exception) {
            Logs.w(e)
            e.readableMessage
        }
    }

    fun refreshGroup(gid: Long, first: Boolean = false) = launchCall(gid) { it.refreshGroup(gid, first) }

    fun refreshAll() = launchCall(-1L) { it.refreshAll() }

    /**
     * SubscribeUrl: a subscription group named [name] (the URL host when blank) whose automatic update follows
     * [autoUpdate], created in :bg with its first refresh queued; returns its id, -1 on failure.
     */
    suspend fun subscribeUrl(url: String, name: String, autoUpdate: Boolean): Long = withContext(Dispatchers.IO) {
        try {
            CoreServiceClient.call { it.subscribeUrl(url, name, autoUpdate) }
        } catch (e: Exception) {
            failed(-1L, e)
            -1L
        }
    }

    /** ImportUrl: one fetch with the global identity into group [gid] (the current group when not positive). */
    fun importUrl(url: String, gid: Long) = runImport(gid) { service, target -> service.importUrl(url, target) }

    /** One document to import: [text], and [name], the base name of the file it came from ("" for other text). */
    class ImportFile(val text: String, val name: String = "")

    /**
     * ImportFiles: the profiles of [files] appended to group [gid] (the current group when not positive) as one import,
     * each document through a file under cacheDir/import (binder transactions are capped). Each name feeds
     * ProfileImport.parse.
     */
    fun importFiles(files: List<ImportFile>, gid: Long) = runImport(gid) { service, target ->
        val dir = File(app.cacheDir, SubscriptionQueue.IMPORT_DIR).apply { mkdirs() }
        val paths = files.map { File(dir, UUID.randomUUID().toString() + ".txt") }
        try {
            for ((i, file) in files.withIndex()) paths[i].writeText(file.text)
            service.importFiles(paths.map { it.absolutePath }.toTypedArray(), target, files.map { it.name }.toTypedArray())
        } finally {
            for (path in paths) path.delete()
        }
    }

    /** Runs [block] with the group the import goes to, unless ImportService::CheckTarget refuses it, and posts its outcome. */
    private fun runImport(gid: Long, block: (ICoreService, Long) -> Array<String>) {
        scope.launch {
            var target = gid
            try {
                if (gid <= 0) target = GroupRepo.currentId()
                ProfileManager.checkTarget(target)?.let { error(refusalText(it)) }
                val (title, text, actions) = CoreServiceClient.call { block(it, target) }
                GroupRepo.postReload(target)
                post(Report(target, title, text, actions = ReportAction.fromJson(actions)))
            } catch (e: Exception) {
                failed(target, e)
            }
        }
    }

    private fun launchCall(gid: Long, block: (ICoreService) -> Unit) {
        scope.launch {
            try {
                CoreServiceClient.call(block)
            } catch (e: Exception) {
                failed(gid, e)
            }
        }
    }

    private fun failed(gid: Long, e: Exception) {
        Logs.w(e)
        post(Report(gid, "", e.readableMessage, error = true))
    }

    // ------------------------------------------------------------------------------------------------ callbacks

    private suspend fun listen() {
        // A registration that lands after the listener stopped unregisters itself and is ignored meanwhile.
        val active = AtomicBoolean(true)
        val callback = object : ISubscriptionCallback.Stub() {
            override fun onState(gid: Long, state: Int) {
                if (!active.get()) return
                mutableStates.update { if (state == SubscriptionQueue.STATE_IDLE) it - gid else it + (gid to state) }
                // In-process listeners (group rows, profile lists) learn about the :bg writes here.
                if (state == SubscriptionQueue.STATE_IDLE) scope.launch {
                    GroupRepo.postUpdate(gid)
                    GroupRepo.postReload(gid)
                }
            }

            override fun onReport(gid: Long, title: String, text: String, actions: String) {
                if (!active.get()) return
                post(Report(gid, title, text, actions = ReportAction.fromJson(actions)))
            }

            override fun onError(gid: Long, message: String?) {
                if (!active.get()) return
                post(Report(gid, "", message.orEmpty(), error = true))
            }

            override fun onReloadNeeded() {
                if (active.get()) needReload()
            }
        }
        val service = AtomicReference<ICoreService?>()
        val unbind = CoreServiceClient.bindPersistent(
            onConnected = { binder ->
                service.set(binder)
                scope.launch {
                    runCatching { binder.registerSubscriptionCallback(callback) }.onFailure { Logs.w(it) }
                    if (!active.get()) runCatching { binder.unregisterSubscriptionCallback(callback) }
                }
            },
            onDisconnected = {
                service.set(null)
                mutableStates.value = emptyMap()
            },
        )
        try {
            awaitCancellation()
        } finally {
            active.set(false)
            service.getAndSet(null)?.let { runCatching { it.unregisterSubscriptionCallback(callback) } }
            unbind()
            mutableStates.value = emptyMap()
        }
    }
}
