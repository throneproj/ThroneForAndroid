package io.nekohasekai.sagernet.bg.root

import android.content.Context
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.readableMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * What Root mode (RootTunService) and VPN + root (VpnService) share around a start: the root check before it and the
 * port lock while it runs.
 */
class RootServiceSupport(private val service: BaseService.Interface) {

    @Volatile
    private var portLocked = false

    /** The root helper's probe; without root access the start ends with root_no_access. */
    suspend fun requireRoot(): JSONObject =
        RootClient.probe() ?: abort((service as Context).getString(R.string.root_no_access))

    /** Ends this start with [message] instead of the generic failure text. */
    fun abort(message: String): Nothing {
        service.failRunner(message)
        throw CancellationException(message)
    }

    /**
     * After the start, with DataStore.rootPortLock: the running config's local listeners refuse every app but Throne
     * ([RootTunOptions.portLock] for [lockDns]).
     */
    suspend fun lockPorts(users: List<Int>, lockDns: Boolean = true) {
        if (!DataStore.rootPortLock) return
        val config = service.data.proxy?.takeIf { it.isInitialized() }?.config ?: return
        try {
            val json = RootTunOptions.portLock(config, users, lockDns)
            // Set first: a stop cancelling this start after the call went through must still remove the lock.
            portLocked = true
            withContext(Dispatchers.IO) { RootClient.setPortLock(json) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w("root port lock: ${e.readableMessage}")
        }
    }

    /** At the stop, off the main thread. */
    fun unlockPorts() {
        if (!portLocked) return
        portLocked = false
        try {
            RootClient.setPortLock(EMPTY_PORT_LOCK)
        } catch (e: Exception) {
            Logs.w("root port lock: ${e.readableMessage}")
        }
    }

    private companion object {
        const val EMPTY_PORT_LOCK = """{"tcp_ports":[],"udp_ports":[],"allow_uids":[]}"""
    }
}
