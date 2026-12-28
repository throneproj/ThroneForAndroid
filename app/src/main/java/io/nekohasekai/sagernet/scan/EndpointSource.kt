package io.nekohasekai.sagernet.scan

import androidx.room.InvalidationTracker
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.GroupSort
import io.nekohasekai.sagernet.database.GroupSortMethod
import io.nekohasekai.sagernet.database.IpListSchema
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SortInput
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.OutboundFactory
import io.nekohasekai.sagernet.outbound.Protocols
import io.nekohasekai.sagernet.outbound.common.ResolverSources
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.types.Hysteria
import io.nekohasekai.sagernet.outbound.types.IKEV2_AUTH_PSK
import io.nekohasekai.sagernet.outbound.types.Ikev2
import io.nekohasekai.sagernet.outbound.types.MasqueClient
import io.nekohasekai.sagernet.outbound.types.Mieru
import io.nekohasekai.sagernet.outbound.types.OpenConnect
import io.nekohasekai.sagernet.outbound.types.OpenVpn
import io.nekohasekai.sagernet.outbound.types.Shadowsocks
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.outbound.types.Sstp
import io.nekohasekai.sagernet.outbound.types.Sudoku
import io.nekohasekai.sagernet.outbound.types.jsonIntOr
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Configs::EndpointSource (EndpointSource.h/.cpp): where a profile's server address comes from when its config is
 * built. Stored as the profiles' `endpoint_json`; `{}` is [Mode.Inherit]. Groups have none (their column stays `{}`).
 */
data class EndpointSource(
    @JvmField val mode: Mode = Mode.Inherit,
    /** [Mode.IpList] only. */
    @JvmField val ipListId: Long = -1L,
) {
    /** Inherit and Own both dial the profile's own address; Own is what escapes an IP list. */
    enum class Mode { Inherit, Own, IpList }

    fun toJson(): JsonObject = when (mode) {
        Mode.Inherit -> JsonObject()
        Mode.Own -> jsonObjectOf("mode" to "own")
        Mode.IpList -> jsonObjectOf("mode" to "list", "list" to ipListId)
    }

    /** The `endpoint_json` text. */
    fun toJsonText(): String = toJson().toCompact()

    companion object {
        @JvmStatic
        fun fromJson(obj: JsonObject): EndpointSource {
            when (obj.string("mode")) {
                "own" -> return EndpointSource(Mode.Own)
                "list" -> {
                    val id = jsonIntOr(obj, "list", -1)
                    if (id >= 0) return EndpointSource(Mode.IpList, ipListId = id.toLong())
                }
            }
            return EndpointSource()
        }

        /** An `endpoint_json` value; anything unreadable inherits. */
        @JvmStatic
        fun fromJsonText(text: String): EndpointSource {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || trimmed == "{}") return EndpointSource()
            return JsonInput.parseObjectOrNull(trimmed)?.let { fromJson(it) } ?: EndpointSource()
        }
    }
}

/** Configs::EndpointResolution: what an endpoint source makes a profile dial. */
class EndpointResolution(
    /** Empty: the profile dials its own address. */
    @JvmField val address: String = "",
    /** 0: the profile keeps its own port. */
    @JvmField val port: Int = 0,
    /** Where the address comes from, for hints and logs, e.g. IP list "Scan CF Result". */
    @JvmField val origin: String = "",
    /** Why a configured source supplied no address: a missing or empty IP list. */
    @JvmField val problem: String = "",
) {
    fun displayTarget(): String = if (port > 0) Hosts.displayAddress(address, port) else address
}

/**
 * The endpoint-source half of generate_profiles.cpp: resolving a source, CloneProfileWithServer, the build-time
 * application with its per-build cache, and the display helpers with theirs. Everything that reads an IP list blocks.
 */
object EndpointSources {

    enum class Serverless { None, Missing, NoServer, Realm, Gateway }

    private class BuildCache {
        @JvmField val lists = HashMap<Long, EndpointResolution>()
        @JvmField val loggedLists = HashSet<Long>()
    }

    private val current = ThreadLocal<BuildCache?>()

    private val displayLock = Any()
    private val displayLists = HashMap<Long, EndpointResolution>()

    // The display cache is only trusted while an observer clears it on every change.
    @Volatile
    private var watching = false

    /** Rises with every [invalidateDisplayCache]: what shows or matches these addresses reads them again. */
    val displayVersion = MutableStateFlow(0)

    /**
     * GenerateEndpointScope: builds [block] runs on this thread resolve each IP list once and log its problem once;
     * it is a [ResolverSources.scope] too. Nested scopes share the outermost; without one every lookup reads afresh
     * and logs nothing.
     */
    @JvmStatic
    fun <T> scope(block: () -> T): T {
        if (current.get() != null) return ResolverSources.scope(block)
        current.set(BuildCache())
        try {
            return ResolverSources.scope(block)
        } finally {
            current.remove()
        }
    }

    /** generateServerlessReason; [type] is the profile's stored type. */
    @JvmStatic
    fun serverlessReason(type: String, outbound: Outbound?): Serverless {
        if (outbound == null) return Serverless.Missing
        // Before the invalid check: tailscale and extracore load as invalid here yet are serverless on the desktop.
        if (Protocols.find(type)?.serverless == true) return Serverless.NoServer
        if (outbound.invalid) return Serverless.Missing
        if (outbound.isXrayFullConfig()) return Serverless.NoServer
        if (outbound is Hysteria && outbound.realmActive()) return Serverless.Realm
        if (outbound is Socks && outbound.useGateway) return Serverless.Gateway
        return Serverless.None
    }

    @JvmStatic
    fun serverlessReason(entity: ProxyEntity?): Serverless =
        if (entity == null) Serverless.Missing else serverlessReason(entity.type, entity.outbound)

    /** EndpointOverrideBlocker: why the profile has no single server address a source could replace; "" when it has one. */
    @JvmStatic
    fun overrideBlocker(entity: ProxyEntity?): String = when (serverlessReason(entity)) {
        Serverless.Missing -> app.getString(R.string.endpoint_blocker_missing)
        Serverless.NoServer -> app.getString(R.string.endpoint_blocker_no_server, entity?.type.orEmpty())
        Serverless.Realm -> app.getString(R.string.endpoint_blocker_realm)
        Serverless.Gateway -> app.getString(R.string.endpoint_blocker_gateway)
        Serverless.None -> ""
    }

    /** ResolveEndpointSource: what [source] makes a profile dial; only an IP list supplies an address. */
    @JvmStatic
    fun resolve(source: EndpointSource): EndpointResolution {
        if (source.mode != EndpointSource.Mode.IpList) return EndpointResolution()
        val cache = current.get()
        cache?.lists?.get(source.ipListId)?.let { return it }
        val header = IpListsRepo.getIpListHeader(source.ipListId)
        val resolution = if (header == null || header.isHidden) {
            EndpointResolution(problem = app.getString(R.string.iplist_error_gone))
        } else {
            val origin = app.getString(R.string.endpoint_origin_list, header.name)
            val best = IpListsRepo.getBestEntry(source.ipListId)
            if (best != null) {
                EndpointResolution(best.cidr.substringBefore('/'), best.port, origin)
            } else {
                EndpointResolution(origin = origin, problem = app.getString(R.string.endpoint_problem_list_empty, header.name))
            }
        }
        cache?.lists?.put(source.ipListId, resolution)
        return resolution
    }

    private fun unwrap(host: String): String = host.replace("[", "").replace("]", "")

    private val HOST_TRANSPORTS = listOf("ws", "httpupgrade", "http")

    /** A deep copy of [base], stored as [type]; null when it cannot be made. */
    fun deepClone(type: String, base: Outbound): Outbound? {
        val clone = OutboundFactory.newByType(type)
        if (clone.invalid) return null
        if (!clone.parseFromJson(base.exportToJson().copy())) return null
        return clone
    }

    /**
     * CloneProfileWithServer: a deep copy of [base] (stored as [type]) after [replaceServer]; null when the type has no
     * single dialable server.
     */
    @JvmStatic
    fun cloneWithServer(type: String, base: Outbound, address: String, port: Int): Outbound? {
        if (serverlessReason(type, base) != Serverless.None) return null
        val clone = deepClone(type, base) ?: return null
        if (clone is OpenVpn) {
            // server/server_port and servers are mutually exclusive; the first remote supplies what the scan keeps.
            clone.servers.firstOrNull()?.let { first ->
                if (first.server_port > 0) clone.serverPort = first.server_port
                if (first.network.isNotEmpty()) clone.network = first.network
            }
            clone.servers.clear()
            clone.remote_random = false
        }
        replaceServer(clone, address, port)
        return clone
    }

    /**
     * ReplaceServer: [clone] dials [address], and [port] when > 0. What defaulted to its old domain (SNI, Host header,
     * remote ID) keeps it.
     */
    @JvmStatic
    fun replaceServer(clone: Outbound, address: String, port: Int) {
        val originalPort = clone.serverPort
        val original = unwrap(clone.getAddress().trim())
        if (original.isNotEmpty() && !Hosts.isIpAddress(original)) {
            // What the cores send as the Host or authority when nothing names one.
            val dialed = if (originalPort > 0) Hosts.displayAddress(original, originalPort) else original
            val tls = if (clone.hasTls()) clone.getTls() else null
            if (tls != null && tls.server_name.isEmpty()) tls.server_name = original
            // Over TLS the Host defaults to the TLS name, and for http to a fixed one.
            if (clone.hasTransport() && tls?.enabled != true) {
                val transport = clone.getTransport()
                if (transport.host.isEmpty() && transport.type in HOST_TRANSPORTS) {
                    transport.host = if (transport.type == "http") original else dialed
                }
            }
            if (clone.hasXrayStream()) {
                val stream = clone.getXrayStream()
                val name = when {
                    // Dials its storage, which its TLS name defaults to.
                    stream.network == "xdrive" -> null
                    // With TLS or REALITY the Host defaults to their server name.
                    stream.security == "tls" -> stream.tls::serverName
                    stream.security == "reality" -> stream.reality::serverName
                    stream.network == "ws" -> stream.ws::host
                    stream.network == "httpupgrade" -> stream.httpupgrade::host
                    stream.network == "xhttp" -> stream.xhttp::host
                    stream.network == "grpc" -> stream.grpc::authority
                    else -> null
                }
                if (name != null && name.get().isEmpty()) name.set(original)
                // gRPC takes no name from REALITY, but the address it dials.
                if (stream.network == "grpc" && stream.security == "reality" && stream.grpc.authority.isEmpty()) {
                    stream.grpc.authority = dialed
                }
            }
            if (clone is OpenConnect && clone.tls.server_name.isEmpty()) clone.tls.server_name = original
            // Without a remote ID the core checks the server certificate against the address it dials; a PSK has no certificate.
            if (clone is Ikev2 && clone.remote_id.isEmpty() && clone.auth != IKEV2_AUTH_PSK) clone.remote_id = original
            if (clone is Shadowsocks) clone.namePluginHost(original, dialed)
            if (clone is Sudoku && clone.http_mask && clone.http_mask_host.isEmpty()) clone.http_mask_host = clone.defaultHttpMaskHost()
            // sing-sstp and the MASQUE client default the Host to the TLS name, with the dialed port unless that is 443.
            if (port > 0 && port != originalPort && tls != null) {
                val host = if (originalPort > 0 && originalPort != 443) Hosts.displayAddress(tls.server_name, originalPort) else Hosts.formatForUrl(tls.server_name)
                if (clone is Sstp && clone.host.isEmpty()) clone.host = host
                if (clone is MasqueClient && clone.headers.filterIndexed { i, _ -> i % 2 == 0 }.none { it.equals("host", ignoreCase = true) }) {
                    clone.headers.add("Host")
                    clone.headers.add(host)
                }
            }
        }

        if (port > 0) {
            if (clone is Hysteria) {
                clone.server_ports.clear()
                clone.hop_interval = ""
                clone.hop_interval_max = ""
            }
            if (clone is Mieru) {
                clone.server_ports = ""
                clone.port_bindings = ""
            }
        }

        clone.setAddress(unwrap(address.trim()))
        if (port > 0) clone.setPort(port)
    }

    @JvmStatic
    fun cloneWithServer(entity: ProxyEntity, address: String, port: Int): Outbound? =
        cloneWithServer(entity.type, entity.outbound, address, port)

    /**
     * generateEndpointApply: the outbound a config build uses for [entity], a clone dialing its IP list's best
     * address, else its own. Inside a [scope] a list that supplies nothing is logged once.
     */
    @JvmStatic
    fun apply(entity: ProxyEntity): Outbound {
        val outbound = entity.outbound
        if (serverlessReason(entity.type, outbound) != Serverless.None) return outbound
        val source = EndpointSource.fromJsonText(entity.endpointJson)
        if (source.mode != EndpointSource.Mode.IpList) return outbound
        val resolution = resolve(source)
        if (resolution.address.isNotEmpty()) return cloneWithServer(entity.type, outbound, resolution.address, resolution.port) ?: outbound
        val cache = current.get()
        if (resolution.problem.isNotEmpty() && cache != null && cache.loggedLists.add(source.ipListId)) {
            Logs.w(app.getString(R.string.endpoint_log_own_address, outbound.displayTypeAndName(), resolution.problem))
        }
        return outbound
    }

    // generateDisplayEndpoint
    private fun displayEndpoint(entity: ProxyEntity): EndpointResolution {
        val source = EndpointSource.fromJsonText(entity.endpointJson)
        if (source.mode != EndpointSource.Mode.IpList) return EndpointResolution()
        if (serverlessReason(entity.type, entity.outbound) != Serverless.None) return EndpointResolution()
        if (!watching) return resolve(source)
        val version = displayVersion.value
        synchronized(displayLock) { displayLists[source.ipListId] }?.let { return it }
        val resolution = resolve(source)
        // Read while the lists changed, it may be the address from before.
        synchronized(displayLock) { if (displayVersion.value == version) displayLists[source.ipListId] = resolution }
        return resolution
    }

    /** EffectiveEndpointHost: for display, the host [entity] (a full row) dials instead of its own, or "". */
    @JvmStatic
    fun effectiveHost(entity: ProxyEntity): String = try {
        displayEndpoint(entity).address
    } catch (e: Exception) {
        Logs.w(e)
        ""
    }

    /** DisplayEffectiveAddress: the profile's address as its type shows it, with the effective host in place of its own. */
    @JvmStatic
    fun displayEffectiveAddress(entity: ProxyEntity): String {
        val endpoint = try {
            displayEndpoint(entity)
        } catch (e: Exception) {
            Logs.w(e)
            EndpointResolution()
        }
        if (endpoint.address.isNotEmpty()) {
            cloneWithServer(entity.type, entity.outbound, endpoint.address, endpoint.port)?.let { return it.displayAddress() }
        }
        return entity.outbound.displayAddress()
    }

    /**
     * InvalidateEndpointDisplayCache: [watch] calls it on every change; call it after changes it cannot see. A group
     * kept sorted by address moves the profiles that use a list.
     */
    @JvmStatic
    fun invalidateDisplayCache() {
        synchronized(displayLock) {
            displayLists.clear()
            displayVersion.value++
        }
        val users = SagerDatabase.proxyDao.idsWithEndpointSource(GroupSortMethod.BY_ADDRESS.ordinal)
        GroupSort.repositionLater(users, SortInput.CONFIG)
    }

    /**
     * Turns the display cache on in this process, cleared whenever the IP lists change in either process.
     * Blocking: call it off the main thread.
     */
    @JvmStatic
    fun watch() {
        synchronized(this) {
            if (watching) return
            SagerDatabase.instance.invalidationTracker.addObserver(
                object : InvalidationTracker.Observer(arrayOf(IpListSchema.LISTS, IpListSchema.ENTRIES)) {
                    override fun onInvalidated(tables: Set<String>) = invalidateDisplayCache()
                }
            )
            invalidateDisplayCache()
            watching = true
        }
    }
}
