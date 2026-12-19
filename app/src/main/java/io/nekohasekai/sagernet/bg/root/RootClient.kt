package io.nekohasekai.sagernet.bg.root

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.core.content.ContextCompat
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import io.nekohasekai.sagernet.aidl.IAutoRedirectHandler
import io.nekohasekai.sagernet.aidl.IAutoRedirectSession
import io.nekohasekai.sagernet.aidl.IRootService
import io.nekohasekai.sagernet.bg.RootTunService
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.readableMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The app side of [RootServer]. Only :bg binds the libsu service: its root process keeps one client per uid and exits
 * when that client unbinds or dies, so a binding from the UI process could take the running tun down with it. The
 * other processes go through [RootBridgeService] in :bg, which serves everything but the sessions.
 */
object RootClient {

    private const val BIND_TIMEOUT_MS = 30_000L
    private const val IDLE_UNBIND_MS = 10_000L

    init {
        try {
            Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER).setTimeout(10))
        } catch (e: IllegalStateException) {
            Logs.w(e)
        }
    }

    /** A root shell of this process got root; false while none was asked for yet. */
    val granted: Boolean get() = Shell.isAppGrantedRoot() == true

    /** Root is not known to be refused: a grant the root manager remembers gives :bg a shell without a prompt. */
    val notDenied: Boolean get() = Shell.isAppGrantedRoot() != false

    /**
     * Root this app could get, checked without asking the root manager: a grant already held, or a su it may run on
     * PATH, where libsu runs it from. KernelSU shows its su only to apps allowed in its manager. Unlike
     * Shell.isAppGrantedRoot, this is not cached, so allowing the app there shows root at the next check.
     */
    val available: Boolean
        get() = granted || System.getenv("PATH").orEmpty().split(':').any {
            it.isNotEmpty() && File(it, "su").canExecute()
        }

    /** The root service died while a tun was open; main thread. */
    @Volatile
    var onServiceDied: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bindLock = Mutex()
    private val stateLock = Any()
    private var service: IRootService? = null
    private var connection: ServiceConnection? = null
    private var inFlight = 0
    private var tunOpen = false

    /** The open auto-redirect sessions of this binding (VPN + root). */
    private val redirectSessions = HashSet<IBinder>()

    // The root process lives as long as the binding: kept while a session is open, let go once calls stop coming.
    private val idleUnbind = Runnable {
        val idle = synchronized(stateLock) {
            if (tunOpen || redirectSessions.isNotEmpty() || inFlight > 0) null else connection.also {
                connection = null
                service = null
            }
        }
        if (idle != null) RootService.unbind(idle)
    }

    suspend fun requestRoot(): Boolean = withContext(Dispatchers.IO) { rootShell() }

    suspend fun probe(): JSONObject? = try {
        JSONObject(call { it.probe() })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logs.w("root probe: ${e.readableMessage}")
        null
    }

    /** Removes the rules a kill switch stop kept; refused while a tun is open. */
    suspend fun cleanup() {
        call { it.cleanup() }
        if (app.isBgProcess) onMainDispatcher { RootTunService.rulesCleared() }
    }

    suspend fun isTetherOffloadDisabled(): Boolean? = try {
        call { it.isTetherOffloadDisabled() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logs.w("root tether offload: ${e.readableMessage}")
        null
    }

    suspend fun setTetherOffloadDisabled(disabled: Boolean) = call { it.setTetherOffloadDisabled(disabled) }

    suspend fun listUsers(): List<Int> {
        val users = JSONArray(call { it.listUsers() })
        return List(users.length()) { users.getInt(it) }
    }

    suspend fun dumpState(): String? = try {
        call { it.dumpState() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logs.w("root state: ${e.readableMessage}")
        null
    }

    /** :bg, off the main thread: opens the root session; its tun's descriptor detached for the caller, -1 in TPROXY mode. */
    fun openTunBlocking(optionsJson: String): Int = blocking { root ->
        val descriptor = root.openTun(optionsJson, Binder())
        synchronized(stateLock) { tunOpen = true }
        descriptor?.detachFd() ?: -1
    }

    /** :bg, off the main thread: sing-tun's auto-redirect as root; the binding stays until [autoRedirectClosed]. */
    fun startAutoRedirectBlocking(options: ByteArray, handler: IAutoRedirectHandler): IAutoRedirectSession =
        blocking { root ->
            val session = root.startAutoRedirect(options, handler) ?: throw IOException("root: no auto-redirect session")
            synchronized(stateLock) { redirectSessions.add(session.asBinder()) }
            session
        }

    /** A session of [startAutoRedirectBlocking] was closed or died. */
    fun autoRedirectClosed(session: IAutoRedirectSession) {
        val idle = synchronized(stateLock) {
            redirectSessions.remove(session.asBinder()) && redirectSessions.isEmpty() && !tunOpen && inFlight == 0
        }
        if (idle) scheduleIdleUnbind()
    }

    /** :bg, off the main thread: root makes [fd]'s socket transparent (TPROXY); the caller keeps and closes [fd]. */
    fun controlTransparentSocket(fd: ParcelFileDescriptor, bindAddress: String, bindPort: Int) =
        blocking { it.controlTransparentSocket(fd, bindAddress, bindPort) }

    fun updateTun(optionsJson: String) = blocking { it.updateTun(optionsJson) }

    fun stopTun(keepBlock: Boolean) {
        val bound = synchronized(stateLock) {
            tunOpen = false
            service != null
        }
        // The rules of a root process that is gone stay without it.
        if (!bound && keepBlock) return
        blocking { it.stopTun(keepBlock) }
    }

    fun setPortLock(optionsJson: String) = blocking { it.setPortLock(optionsJson) }

    fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): Int = blocking {
        it.findConnectionOwner(ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort)
    }

    private suspend fun <T> call(block: (IRootService) -> T): T =
        if (app.isBgProcess) callRoot(block) else withContext(Dispatchers.IO) { bridged(block) }

    /** :bg: [block] on the libsu service, bound for it if needed. */
    internal suspend fun <T> callRoot(block: (IRootService) -> T): T = withContext(Dispatchers.IO) {
        val root = acquire()
        try {
            block(root)
        } finally {
            release()
        }
    }

    private fun <T> blocking(block: (IRootService) -> T): T {
        check(app.isBgProcess) { "root session calls belong to :bg" }
        check(Looper.myLooper() != Looper.getMainLooper()) { "root call on the main thread" }
        val root = runBlocking { acquire() }
        try {
            return block(root)
        } finally {
            release()
        }
    }

    private suspend fun acquire(): IRootService {
        synchronized(stateLock) {
            inFlight++
            service?.let { return it }
        }
        try {
            return bindLock.withLock { synchronized(stateLock) { service } ?: bind() }
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    private fun release() {
        val idle = synchronized(stateLock) { --inFlight == 0 && !tunOpen && redirectSessions.isEmpty() }
        if (idle) scheduleIdleUnbind()
    }

    private fun scheduleIdleUnbind() {
        mainHandler.removeCallbacks(idleUnbind)
        mainHandler.postDelayed(idleUnbind, IDLE_UNBIND_MS)
    }

    private suspend fun bind(): IRootService {
        if (!withContext(Dispatchers.IO) { rootShell() }) throw IOException("permission denied")
        return withTimeoutOrNull(BIND_TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { continuation ->
                    val settled = AtomicBoolean()
                    val conn = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                            if (binder == null || !settled.compareAndSet(false, true)) {
                                RootService.unbind(this)
                                return
                            }
                            val root = IRootService.Stub.asInterface(binder)
                            synchronized(stateLock) {
                                service = root
                                connection = this
                            }
                            continuation.resume(root)
                        }

                        override fun onServiceDisconnected(name: ComponentName?) = disconnected(this)
                    }
                    val task = RootService.bindOrTask(
                        Intent(app, RootServer::class.java), ContextCompat.getMainExecutor(app), conn,
                    )
                    if (task != null) Shell.EXECUTOR.execute {
                        try {
                            val shell = Shell.getShell()
                            if (!shell.isRoot) throw IOException("permission denied")
                            shell.execTask(task)
                        } catch (e: Exception) {
                            if (settled.compareAndSet(false, true)) {
                                mainHandler.post { RootService.unbind(conn) }
                                continuation.resumeWithException(e)
                            }
                        }
                    }
                    continuation.invokeOnCancellation {
                        if (settled.compareAndSet(false, true)) mainHandler.post { RootService.unbind(conn) }
                    }
                }
            }
        } ?: throw IOException("root service did not start")
    }

    private fun disconnected(conn: ServiceConnection) {
        val died = synchronized(stateLock) {
            if (connection !== conn) return
            connection = null
            service = null
            redirectSessions.clear()
            tunOpen.also { tunOpen = false }
        }
        if (died) onServiceDied?.invoke()
    }

    private fun rootShell(): Boolean {
        Shell.getCachedShell()?.let { cached ->
            if (cached.isRoot && cached.isAlive) return true
            // A shell left from a denial: ask again.
            runCatching { cached.close() }
        }
        return try {
            Shell.getShell().isRoot
        } catch (e: Exception) {
            Logs.w("root shell: ${e.readableMessage}")
            false
        }
    }

    private suspend fun <T> bridged(block: (IRootService) -> T): T {
        val bound = CompletableDeferred<IRootService>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder != null) bound.complete(IRootService.Stub.asInterface(binder))
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                bound.completeExceptionally(IOException("root bridge disconnected"))
            }

            override fun onNullBinding(name: ComponentName?) {
                bound.completeExceptionally(IOException("root bridge refused"))
            }
        }
        if (!app.bindService(Intent(app, RootBridgeService::class.java), conn, Context.BIND_AUTO_CREATE)) {
            runCatching { app.unbindService(conn) }
            throw IOException("root bridge unavailable")
        }
        try {
            val bridge = withTimeoutOrNull(BIND_TIMEOUT_MS) { bound.await() }
                ?: throw IOException("root bridge timeout")
            return block(bridge)
        } finally {
            runCatching { app.unbindService(conn) }
        }
    }
}

/** [RootClient]'s way to the root service from the other processes; the session calls stay in :bg. */
class RootBridgeService : Service() {

    private val binder = object : IRootService.Stub() {
        override fun destroy() {
            refuse()
        }

        override fun probe(): String = forward { it.probe() }

        override fun openTun(optionsJson: String, clientToken: IBinder): ParcelFileDescriptor = refuse()

        override fun updateTun(optionsJson: String) {
            refuse()
        }

        override fun stopTun(keepBlock: Boolean) {
            refuse()
        }

        override fun cleanup() = serve { RootClient.cleanup() }

        override fun setPortLock(optionsJson: String) {
            refuse()
        }

        override fun findConnectionOwner(
            ipProtocol: Int,
            sourceAddress: String,
            sourcePort: Int,
            destinationAddress: String,
            destinationPort: Int,
        ): Int = forward {
            it.findConnectionOwner(ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort)
        }

        override fun listUsers(): String = forward { it.listUsers() }

        override fun tetherInterfaces(): String = forward { it.tetherInterfaces() }

        override fun isTetherOffloadDisabled(): Boolean = forward { it.isTetherOffloadDisabled() }

        override fun setTetherOffloadDisabled(disabled: Boolean) = forward { it.setTetherOffloadDisabled(disabled) }

        override fun dumpState(): String = forward { it.dumpState() }

        override fun startAutoRedirect(options: ByteArray, handler: IAutoRedirectHandler): IAutoRedirectSession =
            refuse()

        override fun controlTransparentSocket(fd: ParcelFileDescriptor, bindAddress: String, bindPort: Int) {
            runCatching { fd.close() }
            refuse()
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    private fun <T> forward(block: (IRootService) -> T): T = serve { RootClient.callRoot(block) }

    private fun <T> serve(block: suspend () -> T): T {
        val uid = Binder.getCallingUid()
        if (uid != Process.myUid()) throw SecurityException("uid $uid")
        try {
            return runBlocking { block() }
        } catch (e: Exception) {
            throw IllegalStateException(e.readableMessage)
        }
    }

    private fun refuse(): Nothing = throw UnsupportedOperationException("root session calls belong to :bg")
}
