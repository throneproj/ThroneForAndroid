package io.nekohasekai.sagernet.bg

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.net.Network
import android.net.NetworkCapabilities
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import io.nekohasekai.sagernet.utils.WifiStateAccess
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import java.util.concurrent.Callable
import android.net.VpnService as BaseVpnService

/**
 * Settings › General › Actions by network: a Wi-Fi network or mobile data pauses the VPN or runs another profile. What
 * the user does by hand holds until the network changes.
 */
object NetworkActions {

    // Network keys. A Wi-Fi network whose name is readable has WIFI, a colon and the name.
    const val WIFI = "wifi"
    const val CELLULAR = "cellular"
    private const val OTHER = "other"
    private const val NAMED = "$WIFI:"

    const val NONE = "none"
    const val PAUSE = "pause"
    const val PROFILE = "profile"

    /** What asks for a start: the user, the phone (boot, update, always-on), a restart in place, another network. */
    enum class Start { HAND, AUTOMATIC, RESTART, NETWORK }

    /** [key] is the network's; [WIFI] stands for every Wi-Fi network without a row of its own. */
    data class Row(val key: String, val action: String, val profile: Long = 0L) {
        val ssid: String get() = if (key.startsWith(NAMED)) key.substring(NAMED.length) else ""
    }

    /**
     * What the service remembers: [own], the user's profile while an action runs another one (0 = none); [seen], the
     * selection as the service last left it; [hold], the network on which the user's own doing wins over its row.
     */
    data class Memory(val own: Long = 0L, val seen: Long = 0L, val hold: String = "")

    /** What a start on [network] with [from] selected does: [pause], or run [selected]. */
    class Decision(val network: String, val from: Long, val selected: Long, val memory: Memory, val pause: Boolean = false)

    fun keyOf(ssid: String): String = ssid.trim().let { if (it.isEmpty()) WIFI else NAMED + it }

    fun parse(text: String): List<Row> {
        val items = JsonInput.parseValue(text) as? JsonArray ?: return emptyList()
        return items.mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val key = when (row.string("network")) {
                WIFI -> keyOf(row.string("ssid"))
                CELLULAR -> CELLULAR
                else -> return@mapNotNull null
            }
            when (row.string("action")) {
                PAUSE -> Row(key, PAUSE)
                PROFILE -> Row(key, PROFILE, row.integer("profile"))
                else -> Row(key, NONE)
            }
        }.distinctBy { it.key }
    }

    fun encode(rows: List<Row>): String {
        if (rows.isEmpty()) return ""
        val items = JsonArray()
        for (row in rows) {
            val item = jsonObjectOf("network" to (if (row.key == CELLULAR) CELLULAR else WIFI), "action" to row.action)
            if (row.ssid.isNotEmpty()) item["ssid"] = row.ssid
            if (row.action == PROFILE) item["profile"] = row.profile
            items.add(item)
        }
        return items.toCompact()
    }

    /** The list [text] with its profiles gone, for when their ids name other profiles now. */
    fun withoutProfiles(text: String): String =
        encode(parse(text).map { if (it.action == PROFILE) it.copy(profile = 0L) else it })

    private fun acts(rows: List<Row>): Boolean = rows.any { it.action != NONE }

    private fun rowFor(rows: List<Row>, network: String): Row? {
        val row = rows.firstOrNull { it.key == network }
        return when {
            // A name that cannot be read may be one of the list's: no pause on a guess.
            network == WIFI && row?.action == PAUSE && rows.any { it.ssid.isNotEmpty() } -> null
            row == null && network.startsWith(NAMED) -> rows.firstOrNull { it.key == WIFI }
            else -> row
        }
    }

    private fun isWifi(network: String): Boolean = network == WIFI || network.startsWith(NAMED)

    /** Whether a [hold] is about [network]; a name that cannot be read may be any. */
    private fun holds(hold: String, network: String): Boolean =
        hold == network || isWifi(hold) && isWifi(network) && (hold == WIFI || network == WIFI)

    fun decide(
        rows: List<Row>,
        memory: Memory,
        selected: Long,
        network: String,
        start: Start,
        canPause: Boolean,
        exists: (Long) -> Boolean,
    ): Decision {
        // 0 is a deleted selection, which nobody picked.
        val picked = memory.seen != 0L && selected != 0L && selected != memory.seen
        val own = if (!picked && exists(memory.own)) memory.own else 0L
        val back = if (own != 0L) own else selected
        if (!acts(rows)) return Decision(network, selected, back, Memory())
        var hold = if (start == Start.AUTOMATIC) "" else memory.hold
        if (network.isEmpty()) {
            val stays = if (selected != 0L) selected else back
            return Decision(network, selected, stays, Memory(if (own == stays) 0L else own, stays, hold))
        }
        if (!holds(hold, network)) hold = ""
        val row = rowFor(rows, network)
        val byHand = when (start) {
            // Also over the pause that a name still unread would bring once it can be read.
            Start.HAND -> picked || canPause &&
                (row?.action == PAUSE || network == WIFI && rows.any { isWifi(it.key) && it.action == PAUSE })
            Start.RESTART -> picked
            else -> false
        }
        if (byHand || hold == WIFI) hold = network
        val action = row?.takeIf { hold.isEmpty() }
        return when {
            action?.action == PAUSE && canPause && exists(back) ->
                Decision(network, selected, back, Memory(seen = back), pause = true)
            action?.action == PROFILE && exists(action.profile) -> Decision(
                network, selected, action.profile,
                Memory(own = if (back == action.profile) 0L else back, seen = action.profile),
            )
            else -> Decision(network, selected, back, Memory(seen = back, hold = hold))
        }
    }

    // ------------------------------------------------------------------------------------------------ the phone's side

    /** The service that a network paused; a start of another service ends its pause. Changed on the main thread. */
    @Volatile
    var holder: BaseService.Interface? = null

    fun rows(): List<Row> = parse(DataStore.networkActions)

    val inUse: Boolean get() = acts(rows())

    /** What [start] of [service] does now; null while the list does nothing and there is nothing to go back to. */
    fun decide(service: BaseService.Interface, start: Start): Decision? {
        val rows = rows()
        val memory = Memory(DataStore.networkActionsOwn, DataStore.networkActionsSeen, DataStore.networkActionsHold)
        if (!acts(rows) && memory == Memory()) return null
        return decide(rows, memory, DataStore.selectedProxy, current(service as Context), start, service.canPause) { id ->
            id > 0L && SagerDatabase.proxyDao.getById(id) != null
        }
    }

    /** Stores [decision]; true when that changes the selection. */
    fun commit(decision: Decision): Boolean = try {
        // At once: a process killed in between would later take its own change for a pick by hand.
        SagerDatabase.instance.runInTransaction(Callable {
            // The user picked another profile meanwhile, which the next decision finds.
            if (DataStore.selectedProxy != decision.from) return@Callable false
            val memory = decision.memory
            if (DataStore.networkActionsOwn != memory.own) DataStore.networkActionsOwn = memory.own
            if (DataStore.networkActionsSeen != memory.seen) DataStore.networkActionsSeen = memory.seen
            if (DataStore.networkActionsHold != memory.hold) DataStore.networkActionsHold = memory.hold
            val changed = decision.selected != decision.from
            if (changed) DataStore.selectedProxy = decision.selected
            changed
        })
    } catch (e: SQLiteException) {
        // The app's other process may write for longer than SQLite waits.
        Logs.w(e)
        false
    }

    /** Selects [id] by hand, also when an action left it selected already, which looks like no pick. */
    fun pick(id: Long) {
        if (inUse) DataStore.networkActionsSeen = -1L
        DataStore.selectedProxy = id
    }

    /** Selects the running [id] again, as the profile picked instead of it is gone, which is no pick by hand. */
    fun goBack(id: Long) {
        if (inUse) DataStore.networkActionsSeen = id
        DataStore.selectedProxy = id
    }

    /** The list as the user left it, which is newer than what they did by hand before. */
    fun save(rows: List<Row>) {
        SagerDatabase.instance.runInTransaction {
            DataStore.networkActions = encode(rows)
            DataStore.networkActionsHold = ""
        }
        SagerNet.networkActionsChanged()
    }

    fun profileIds(): Set<Long> = rows().mapTo(HashSet()) { it.profile }.apply {
        add(DataStore.networkActionsOwn)
        add(DataStore.networkActionsSeen)
        removeAll { it <= 0L }
    }

    /** A subscription refresh replaced profile [old] by [new]. */
    fun replaceProfile(old: Long, new: Long) {
        val rows = rows()
        if (rows.any { it.profile == old }) {
            DataStore.networkActions = encode(rows.map { if (it.profile == old) it.copy(profile = new) else it })
        }
        if (DataStore.networkActionsOwn == old) DataStore.networkActionsOwn = new
        if (DataStore.networkActionsSeen == old) DataStore.networkActionsSeen = new
    }

    /** The key of the network beneath any VPN, "" without a network. */
    private fun current(context: Context): String {
        val network = SagerNet.underlyingNetwork ?: SagerNet.connectivity.activeNetwork ?: return ""
        val capabilities = SagerNet.connectivity.getNetworkCapabilities(network) ?: return ""
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> ""
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> keyOf(WifiStateAccess.read(context).first)
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> CELLULAR
            else -> OTHER
        }
    }

    /** [network] in the title of a pause. */
    fun nameOf(context: Context, network: String): String = when {
        network == CELLULAR -> context.getString(R.string.network_actions_mobile_data)
        network.startsWith(NAMED) -> network.substring(NAMED.length)
        else -> context.getString(R.string.route_rule_network_type_wifi)
    }

    /** The origin of a start by [intent]; the system starts an always-on VPN with the action of its interface. */
    fun originOf(intent: Intent?): Start {
        if (intent == null || intent.action == BaseVpnService.SERVICE_INTERFACE) return Start.AUTOMATIC
        val name = intent.getStringExtra(Action.EXTRA_START) ?: return Start.HAND
        return Start.values().firstOrNull { it.name == name } ?: Start.HAND
    }
}

/** Tells [service] about another network, while it runs and while it is paused. Main thread. */
class NetworkWatch(private val service: BaseService.Interface) {

    private var active = false
    private var network: Network? = null
    private var pending: Job? = null

    fun sync() = if (NetworkActions.inUse) start() else stop()

    private fun start() {
        if (active) return
        active = true
        runOnMainDispatcher {
            try {
                DefaultNetworkListener.start(this@NetworkWatch) { now -> runOnMainDispatcher { changed(now) } }
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
    }

    fun stop() {
        pending?.cancel()
        pending = null
        if (!active) return
        active = false
        network = null
        runOnMainDispatcher { DefaultNetworkListener.stop(this@NetworkWatch) }
    }

    /** The list, the kill switch or the access to Wi-Fi names changed. */
    fun recheck() {
        if (!service.data.paused && !service.data.state.canStop) return
        if (NetworkActions.inUse) start()
        check()
    }

    // The listener reports every change of a network's properties; only another Network object is another network.
    private fun changed(now: Network?) {
        if (!active || now == network) return
        network = now
        check()
    }

    private fun check() {
        if (!active) return
        pending?.cancel()
        pending = runOnMainDispatcher {
            delay(if (service.data.paused) PAUSED_SETTLE_MS else SETTLE_MS)
            service.followNetwork()
        }
    }

    private companion object {
        const val SETTLE_MS = 3000L
        const val PAUSED_SETTLE_MS = 1000L
    }
}
