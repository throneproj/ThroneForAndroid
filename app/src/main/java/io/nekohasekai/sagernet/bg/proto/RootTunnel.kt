package io.nekohasekai.sagernet.bg.proto

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.bg.ProxyService
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnIoDispatcher
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.nekohasekai.sagernet.outbound.config.Tags
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.throneproj.mobile.PlatformInterface
import io.throneproj.mobile.TunOptions
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Change only the running copy, including when a full custom config already has a tun. */
internal fun rootTunConfig(config: String): String {
    val core = checkNotNull(JsonInput.parseObjectOrNull(config))
    val inbounds = core.array("inbounds")
    val tunnels = inbounds.filterIsInstance<JsonObject>().filter { it.string("type") == "tun" }
    require(tunnels.size <= 1) { "Root mode supports a single TUN inbound" }
    val tun = tunnels.firstOrNull() ?: jsonObjectOf("type" to "tun", "tag" to Tags.TUN_IN).also {
        inbounds.add(it)
    }
    // root_tun.c provides both families and handles routing outside Android's VpnService.
    tun["address"] = JsonArray.of("172.19.0.1/30", "fdfe:dcba:9876::1/126")
    tun["mtu"] = 1500
    tun["auto_route"] = false
    tun["auto_redirect"] = false
    tun.remove("platform")
    tun.remove("stack") // The kernel-based system stack would also need routes for Throne itself.
    core["inbounds"] = inbounds
    return core.toCompact()
}

/** One control socket and one descriptor per main box. Test boxes keep the normal platform. */
internal class RootTunnel(private val service: ProxyService) : PlatformInterface by CoreRuntime.platform, Closeable {
    private var helper: java.lang.Process? = null
    private var control: LocalSocket? = null
    private var tun: ParcelFileDescriptor? = null
    @Volatile private var opened = false
    @Volatile private var closed = false
    private val failure = service.getString(R.string.root_proxy_failed)

    suspend fun prepare() {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { failure }
        val name = "throne-${UUID.randomUUID()}"
        val bin = File(checkNotNull(service.applicationInfo.nativeLibraryDir) { failure }, "libthronetun.so")
        check(bin.canExecute() && '\'' !in bin.path) { failure }
        LocalServerSocket(name).use { server ->
            val process = try {
                ProcessBuilder("su", "-c", "exec '$bin' $name ${Process.myUid()}").redirectErrorStream(true).start()
            } catch (e: java.io.IOException) {
                throw IllegalStateException(failure, e)
            }
            helper = process
            val poll = StructPollfd().apply {
                fd = server.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
            // A root manager may show a prompt. Stop must still cancel the start.
            val deadline = SystemClock.elapsedRealtime() + 60_000
            while (Os.poll(arrayOf(poll), 200) == 0) {
                currentCoroutineContext().ensureActive()
                check(process.isAlive && SystemClock.elapsedRealtime() < deadline) { failure }
            }
            val socket = server.accept()
            control = socket
            check(socket.peerCredentials.uid == 0) { failure }
            socket.soTimeout = 10_000
            check(socket.inputStream.read() == 'T'.code) { failure }
            val descriptor = checkNotNull(socket.ancillaryFileDescriptors?.singleOrNull()) { failure }
            try {
                tun = ParcelFileDescriptor.dup(descriptor)
            } finally {
                Os.close(descriptor)
            }
        }
    }

    override fun openTun(options: TunOptions): Int {
        val fd = checkNotNull(tun).fd
        opened = true
        return fd
    }

    fun activate() {
        check(opened) { failure }
        val socket = checkNotNull(control)
        socket.outputStream.write('A'.code)
        check(socket.inputStream.read() == 'R'.code) { failure }
        socket.soTimeout = 0
        runOnIoDispatcher {
            runCatching { socket.inputStream.read() }
            runOnMainDispatcher {
                if (!closed && service.data.state.canStop) service.failRunner(service.getString(R.string.root_proxy_lost))
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { control?.shutdownOutput() }
        runCatching { control?.close() }.onFailure { Logs.w(it) }
        runCatching { tun?.close() }.onFailure { Logs.w(it) }
        val process = helper ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (control == null || !process.waitFor(3, TimeUnit.SECONDS)) process.destroy()
            else if (process.exitValue() != 0) Logs.w("Root TUN helper exited with ${process.exitValue()}")
        }
    }
}
