package io.nekohasekai.sagernet.bg.root

import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.IAutoRedirectHandler
import io.nekohasekai.sagernet.aidl.IAutoRedirectSession
import io.nekohasekai.sagernet.bg.proto.ProxyInstance
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.throneproj.mobile.AutoRedirectHandler
import io.throneproj.mobile.AutoRedirectSession
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * VPN + root in :bg (NativeInterface.createAutoRedirect): the core's handler goes to [RootServer] as a binder and the
 * root session comes back wrapped for the core. The redirect rules stay in the kernel when the root process dies and
 * nothing answers their flows any more, so the service stops then.
 */
object RootAutoRedirect {

    fun start(options: ByteArray, handler: AutoRedirectHandler): AutoRedirectSession {
        val owner = DataStore.baseService?.data?.proxy
        val binder = HandlerBinder(handler)
        val session = try {
            RootClient.startAutoRedirectBlocking(options, binder)
        } catch (e: Exception) {
            binder.close()
            throw if (RootClient.granted) e else IOException(app.getString(R.string.root_no_access), e)
        }
        return try {
            Session(session, binder, owner)
        } catch (e: Exception) {
            binder.close()
            RootClient.autoRedirectClosed(session)
            runCatching { session.close() }
            throw e
        }
    }

    private class HandlerBinder(handler: AutoRedirectHandler) : IAutoRedirectHandler.Stub() {
        @Volatile
        private var handler: AutoRedirectHandler? = handler

        /** Calls that still come from root find no handler: the core's went with its tun. */
        fun close() {
            handler = null
        }

        override fun writeLog(level: Int, message: String?) {
            val target = handler ?: return
            try {
                target.writeLog(level, message.orEmpty())
            } catch (_: Throwable) {
            }
        }

        override fun getJudgeFlow(): ParcelFileDescriptor = adopt { it.judgeFlowFileDescriptor() }

        override fun getRedirectListener(): ParcelFileDescriptor = adopt { it.redirectListenerFileDescriptor() }

        override fun getRouteAddressSet(): ParcelFileDescriptor = adopt { it.routeAddressSetFileDescriptor() }

        // A new descriptor from the core, closed once the reply carries it. Binder marshals only a few exception
        // types: a Go error crosses as IllegalStateException with its message.
        private inline fun adopt(descriptor: (AutoRedirectHandler) -> Int): ParcelFileDescriptor {
            val target = handler ?: throw IllegalStateException("auto-redirect handler closed")
            try {
                return ParcelFileDescriptor.adoptFd(descriptor(target))
            } catch (e: Exception) {
                throw IllegalStateException(e.message ?: e.toString())
            }
        }
    }

    private class Session(
        private val session: IAutoRedirectSession,
        private val handler: HandlerBinder,
        private val owner: ProxyInstance?,
    ) : AutoRedirectSession, IBinder.DeathRecipient {
        private val closed = AtomicBoolean()

        init {
            session.asBinder().linkToDeath(this, 0)
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { session.asBinder().unlinkToDeath(this, 0) }
            try {
                session.close()
            } catch (_: DeadObjectException) {
            } finally {
                handler.close()
                RootClient.autoRedirectClosed(session)
            }
        }

        override fun updateRouteAddressSet() {
            session.updateRouteAddressSet()
        }

        override fun binderDied() {
            if (!closed.compareAndSet(false, true)) return
            handler.close()
            RootClient.autoRedirectClosed(session)
            Logs.w("root: auto-redirect session died")
            runOnMainDispatcher {
                val service = DataStore.baseService ?: return@runOnMainDispatcher
                if (!service.data.state.canStop || (owner != null && service.data.proxy !== owner)) return@runOnMainDispatcher
                service.failRunner(app.getString(R.string.root_service_died))
            }
        }
    }
}
