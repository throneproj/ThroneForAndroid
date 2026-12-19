package io.nekohasekai.sagernet.bg.root

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.UserManager
import android.util.Log
import com.topjohnwu.superuser.ipc.RootService
import io.nekohasekai.sagernet.aidl.IAutoRedirectHandler
import io.nekohasekai.sagernet.aidl.IAutoRedirectSession
import io.nekohasekai.sagernet.aidl.IRootService
import io.throneproj.mobile.AutoRedirectHandler
import io.throneproj.mobile.AutoRedirectSession
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.RootTun
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * The root helper: a libsu root service (uid 0, started through app_process) that loads the core library for its
 * root functions only. No Application runs here, so nothing of the app's (DataStore, logs, core setup) is touched.
 * Root mode has one session at a time (a tun, or TPROXY without a device); it stops with the kill switch flag it last
 * got when the client dies or libsu ends the process. VPN + root runs sing-tun's auto-redirect here, one session per
 * :bg handler, closed with it.
 */
class RootServer : RootService() {

    private inner class Session(
        val tun: RootTun,
        val token: IBinder,
        var options: JSONObject,
    ) : IBinder.DeathRecipient {
        var applied = ""

        override fun binderDied() {
            synchronized(lock) {
                if (session !== this) return
                session = null
                stopTetherMonitor()
                stopQuietly(this, options.optBoolean(KEY_KILL_SWITCH))
            }
        }
    }

    /** sing-tun's auto-redirect for one :bg handler; the handler's death closes it. */
    private inner class RedirectSession(
        private val redirect: AutoRedirectSession,
        private val handler: IBinder,
    ) : IAutoRedirectSession.Stub(), IBinder.DeathRecipient {
        private var closed = false

        override fun close() = call {
            runCatching { handler.unlinkToDeath(this, 0) }
            closeRedirect()
        }

        override fun updateRouteAddressSet() = call { redirect.updateRouteAddressSet() }

        override fun binderDied() {
            Log.w(TAG, "auto-redirect handler died")
            closeQuietly()
            unlockIdlePorts()
        }

        // The monitor is held through the Go teardown: onDestroy must not return before it ends, libsu exits right after.
        fun closeRedirect() {
            synchronized(this) {
                if (closed) return
                closed = true
                try {
                    redirect.close()
                } finally {
                    synchronized(redirectLock) { redirects.remove(this) }
                }
            }
        }

        fun closeQuietly() {
            try {
                closeRedirect()
            } catch (e: Exception) {
                Log.w(TAG, "close auto-redirect", e)
            }
        }
    }

    /** The :bg handler as the Go side sees it: every descriptor it hands out is the caller's to close. */
    private class RedirectHandler(private val handler: IAutoRedirectHandler) : AutoRedirectHandler {
        override fun judgeFlowFileDescriptor(): Int = detach(handler.judgeFlow, "judge flow socket")

        override fun redirectListenerFileDescriptor(): Int = detach(handler.redirectListener, "redirect listener")

        override fun routeAddressSetFileDescriptor(): Int = detach(handler.routeAddressSet, "route address set")

        override fun writeLog(level: Int, message: String) {
            try {
                handler.writeLog(level, message)
            } catch (_: Exception) {
            }
        }

        private fun detach(descriptor: ParcelFileDescriptor?, name: String): Int =
            descriptor?.detachFd() ?: throw IOException("no $name")
    }

    private val lock = Any()
    private var session: Session? = null
    private val appId by lazy { applicationInfo.uid % PER_USER_RANGE }

    // Its own lock, held through a start: a session whose start is still running when the client dies must be in
    // the set before onDestroy sweeps it.
    private val redirectLock = Any()
    private val redirects = HashSet<RedirectSession>()
    private var destroyed = false

    private var tetheringManager: Any? = null
    private var tetherCallback: Any? = null
    private val tetherExecutor: Executor by lazy {
        Executors.newSingleThreadExecutor { Thread(it, "tethering").apply { isDaemon = true } }
    }

    /** What TetheringManager last reported while watched; null when there is no report. */
    @Volatile
    private var tetheredInterfaces: List<String>? = null

    private val binder = object : IRootService.Stub() {
        override fun destroy() = call { stopSelf() }

        override fun probe(): String = call { Mobile.rootProbe() }

        override fun openTun(optionsJson: String, clientToken: IBinder): ParcelFileDescriptor? =
            call { open(optionsJson, clientToken) }

        override fun updateTun(optionsJson: String) = call { update(optionsJson) }

        override fun stopTun(keepBlock: Boolean) = call { stop(keepBlock) }

        // The port lock is swept too, which VPN + root keeps while its auto-redirect runs.
        override fun cleanup() = call {
            synchronized(lock) {
                check(session == null) { "root tun active" }
                check(synchronized(redirectLock) { redirects.isEmpty() }) { "auto-redirect active" }
                Mobile.rootCleanup()
            }
        }

        override fun setPortLock(optionsJson: String) = call { Mobile.rootSetPortLock(optionsJson) }

        override fun findConnectionOwner(
            ipProtocol: Int,
            sourceAddress: String,
            sourcePort: Int,
            destinationAddress: String,
            destinationPort: Int,
        ): Int = call {
            Mobile.rootFindConnectionOwner(ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort)
        }

        override fun listUsers(): String = call { JSONArray(users()).toString() }

        override fun tetherInterfaces(): String = call { JSONArray(tetheredInterfaces.orEmpty()).toString() }

        override fun isTetherOffloadDisabled(): Boolean =
            call { exec(SETTINGS, "get", "global", TETHER_OFFLOAD_DISABLED).trim() == "1" }

        override fun setTetherOffloadDisabled(disabled: Boolean) = call {
            exec(SETTINGS, "put", "global", TETHER_OFFLOAD_DISABLED, if (disabled) "1" else "0")
            Unit
        }

        override fun dumpState(): String = call { Mobile.rootDumpState() }

        override fun startAutoRedirect(options: ByteArray, handler: IAutoRedirectHandler): IAutoRedirectSession = call {
            synchronized(redirectLock) {
                check(!destroyed) { "root service destroyed" }
                val redirect = RedirectSession(
                    Mobile.newAutoRedirectService(options, RedirectHandler(handler)), handler.asBinder(),
                )
                redirects.add(redirect)
                try {
                    handler.asBinder().linkToDeath(redirect, 0)
                } catch (e: Exception) {
                    redirect.closeQuietly()
                    throw e
                }
                redirect
            }
        }

        // A transparent socket may take any source address: only while a root session is open.
        override fun controlTransparentSocket(fd: ParcelFileDescriptor, bindAddress: String, bindPort: Int) = fd.use {
            call {
                synchronized(lock) { check(session != null) { "no root session" } }
                Mobile.rootControlTransparentSocket(it.fd, bindAddress, bindPort)
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        val open = synchronized(redirectLock) {
            destroyed = true
            redirects.toList()
        }
        for (redirect in open) redirect.closeQuietly()
        synchronized(lock) {
            stopTetherMonitor()
            session?.let { current ->
                session = null
                runCatching { current.token.unlinkToDeath(current, 0) }
                stopQuietly(current, current.options.optBoolean(KEY_KILL_SWITCH))
            }
        }
        if (open.isNotEmpty()) unlockIdlePorts()
        super.onDestroy()
    }

    // VPN + root's port lock has no session to go with: a client that died with its auto-redirect open leaves it.
    private fun unlockIdlePorts() {
        synchronized(lock) {
            if (session != null || synchronized(redirectLock) { redirects.isNotEmpty() }) return
            try {
                Mobile.rootSetPortLock(EMPTY_PORT_LOCK)
            } catch (e: Exception) {
                Log.w(TAG, "remove port lock", e)
            }
        }
    }

    // Binder marshals only a few exception types, and a Go error is none of them: everything leaves as
    // IllegalStateException with its message.
    private inline fun <T> call(block: () -> T): T {
        val uid = Binder.getCallingUid()
        if (uid % PER_USER_RANGE != appId) throw SecurityException("uid $uid")
        try {
            return block()
        } catch (e: Throwable) {
            throw IllegalStateException(e.message ?: e.toString())
        }
    }

    /** The tun's descriptor; null in TPROXY mode, which has no device. */
    private fun open(optionsJson: String, token: IBinder): ParcelFileDescriptor? = synchronized(lock) {
        session?.let { old ->
            session = null
            runCatching { old.token.unlinkToDeath(old, 0) }
            // NewRootTun sweeps the kept rules first.
            stopQuietly(old, true)
        }
        val options = JSONObject(optionsJson)
        val applied = patched(options)
        val tun = Mobile.newRootTun(applied)
        val opened = Session(tun, token, options).also { it.applied = applied }
        try {
            val fd = tun.fd()
            val descriptor = if (fd >= 0) ParcelFileDescriptor.fromFd(fd) else null
            try {
                if (descriptor != null) tun.releaseFd()
                token.linkToDeath(opened, 0)
            } catch (e: Throwable) {
                descriptor?.close()
                throw e
            }
            session = opened
            if (options.optBoolean(KEY_TETHER)) startTetherMonitor() else stopTetherMonitor()
            descriptor
        } catch (e: Throwable) {
            stopQuietly(opened, false)
            throw e
        }
    }

    private fun update(optionsJson: String) = synchronized(lock) {
        val current = session ?: throw IllegalStateException("no root tun")
        val options = JSONObject(optionsJson)
        if (options.optBoolean(KEY_TETHER)) startTetherMonitor() else stopTetherMonitor()
        applyOptions(current, options)
    }

    private fun stop(keepBlock: Boolean) = synchronized(lock) {
        val current = session
        if (current == null) {
            // The rules of a helper that died with its tun are still there.
            if (!keepBlock) Mobile.rootCleanup()
            return@synchronized
        }
        session = null
        stopTetherMonitor()
        runCatching { current.token.unlinkToDeath(current, 0) }
        current.tun.stop(keepBlock)
    }

    /** Under [lock]. */
    private fun applyOptions(current: Session, options: JSONObject) {
        current.options = options
        val applied = patched(options)
        if (applied == current.applied) return
        current.tun.update(applied)
        current.applied = applied
    }

    private fun stopQuietly(target: Session, keepBlock: Boolean) {
        try {
            target.tun.stop(keepBlock)
        } catch (e: Exception) {
            Log.w(TAG, "stop root tun", e)
        }
    }

    /** The tethered interfaces the app sent, plus the ones TetheringManager reports. */
    private fun patched(options: JSONObject): String {
        val discovered = tetheredInterfaces
        if (!options.optBoolean(KEY_TETHER) || discovered == null) return options.toString()
        val names = sortedSetOf<String>()
        options.optJSONArray(KEY_TETHER_INTERFACES)?.let { sent ->
            for (i in 0 until sent.length()) sent.optString(i).takeIf { it.isNotEmpty() }?.let(names::add)
        }
        names.addAll(discovered)
        return JSONObject(options.toString()).put(KEY_TETHER_INTERFACES, JSONArray(names)).toString()
    }

    /** Under [lock]; API 30+, where TetheringManager exists. */
    private fun startTetherMonitor() {
        if (tetherCallback != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val manager = getSystemService("tethering") ?: return
            val callbackClass = Class.forName(TETHERING_CALLBACK)
            // Newer releases call the Set<TetheringInterface> variant: a proxy gets it, not its default forwarding.
            val handler = InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    "toString" -> "RootServer.TetheringEventCallback"
                    "onTetheredInterfacesChanged" -> {
                        (args?.getOrNull(0) as? Collection<*>)?.let { onTethered(interfaceNames(it)) }
                        null
                    }

                    else -> null
                }
            }
            val callback = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass), handler)
            manager.javaClass.getMethod("registerTetheringEventCallback", Executor::class.java, callbackClass)
                .invoke(manager, tetherExecutor, callback)
            tetheringManager = manager
            tetherCallback = callback
        } catch (e: Exception) {
            Log.w(TAG, "tethering monitor", e)
        }
    }

    /** Under [lock]. */
    private fun stopTetherMonitor() {
        val manager = tetheringManager ?: return
        val callback = tetherCallback
        tetheringManager = null
        tetherCallback = null
        tetheredInterfaces = null
        try {
            manager.javaClass.getMethod("unregisterTetheringEventCallback", Class.forName(TETHERING_CALLBACK))
                .invoke(manager, callback)
        } catch (e: Exception) {
            Log.w(TAG, "tethering monitor", e)
        }
    }

    private fun onTethered(names: List<String>) = synchronized(lock) {
        if (tetherCallback == null || tetheredInterfaces == names) return@synchronized
        tetheredInterfaces = names
        val current = session ?: return@synchronized
        if (!current.options.optBoolean(KEY_TETHER)) return@synchronized
        try {
            applyOptions(current, current.options)
        } catch (e: Exception) {
            Log.w(TAG, "tether update", e)
        }
    }

    private fun interfaceNames(items: Collection<*>): List<String> = items.mapNotNull { item ->
        when (item) {
            null -> null
            is String -> item
            else -> runCatching { item.javaClass.getMethod("getInterface").invoke(item) as? String }.getOrNull()
        }
    }.filter { it.isNotEmpty() }.distinct().sorted()

    private fun users(): List<Int> {
        val users = try {
            val manager = getSystemService(Context.USER_SERVICE) as UserManager
            (manager.javaClass.getMethod("getUsers").invoke(manager) as List<*>).mapNotNull { info ->
                info?.javaClass?.getField("id")?.getInt(info)
            }
        } catch (e: Exception) {
            Log.w(TAG, "UserManager.getUsers", e)
            USER_LINE.findAll(exec(PM, "list", "users")).map { it.groupValues[1].toInt() }.toList()
        }
        return users.distinct().sorted()
    }

    private fun exec(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val code = process.waitFor()
        if (code != 0) throw IOException("${command.joinToString(" ")}: exit $code ${output.trim()}")
        return output
    }

    private companion object {
        const val TAG = "ThroneRoot"
        const val PER_USER_RANGE = 100000
        const val KEY_TETHER = "tether"
        const val KEY_TETHER_INTERFACES = "tether_interfaces"
        const val KEY_KILL_SWITCH = "kill_switch"
        const val EMPTY_PORT_LOCK = """{"tcp_ports":[],"udp_ports":[],"allow_uids":[]}"""
        const val TETHERING_CALLBACK = "android.net.TetheringManager\$TetheringEventCallback"
        const val TETHER_OFFLOAD_DISABLED = "tether_offload_disabled"
        const val SETTINGS = "/system/bin/settings"
        const val PM = "/system/bin/pm"
        val USER_LINE = Regex("""UserInfo\{(\d+):""")
    }
}
