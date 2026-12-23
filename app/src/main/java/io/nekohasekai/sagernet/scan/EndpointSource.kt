package io.nekohasekai.sagernet.scan

import androidx.room.InvalidationTracker
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.IpListSchema
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.OutboundFactory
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
import io.nekohasekai.sagernet.outbound.types.Socks
import io.nekohasekai.sagernet.outbound.types.Sstp
import io.nekohasekai.sagernet.outbound.types.jsonIntOr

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

    /** Protocols::Serverless. */
    private val SERVERLESS_TYPES = setOf("autoselector", "tailscale", "dnstt", "masterdns", "direct", "custom", "extracore", "chain")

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
        if (OutboundFactory.canonicalType(type) in SERVERLESS_TYPES) return Serverless.NoServer
        if (outbound.invalid) return Serverless.Missing
        if (outbound.isExtraCore() || outbound.isXrayFullConfig()) return Serverless.NoServer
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

    private fun deepClone(type: String, base: Outbound): Outbound? {
        val clone = OutboundFactory.newByType(type)
        if (clone.invalid) return null
        if (!clone.parseFromJson(base.exportToJson().copy())) return null
        return clone
    }

    /**
     * CloneProfileWithServer: a deep copy of [base] (stored as [type]) dialing [address], and [port] when > 0, that
     * keeps the original domain as SNI / Host; null when the type has no single dialable server.
     */
    @JvmStatic
    fun cloneWithServer(type: String, base: Outbound, address: String, port: Int): Outbound? {
        if (serverlessReason(type, base) != Serverless.None) return null
        val clone = deepClone(type, base) ?: return null

        var original = base.getAddress().trim()
        if (clone is OpenVpn) {
            // server/server_port and servers are mutually exclusive; the first remote supplies what the scan keeps.
            clone.servers.firstOrNull()?.let { first ->
                if (original.isEmpty()) original = first.server.trim()
                if (first.server_port > 0) clone.serverPort = first.server_port
                if (first.network.isNotEmpty()) clone.network = first.network
            }
            clone.servers.clear()
            clone.remote_random = false
        }
        original = unwrap(original)

        if (original.isNotEmpty() && !Hosts.isIpAddress(original)) {
            if (clone.hasTls()) clone.getTls().let { if (it.server_name.isEmpty()) it.server_name = original }
            if (clone.hasTransport()) {
                val transport = clone.getTransport()
                val tls = if (clone.hasTls()) clone.getTls() else null
                val reality = tls != null && (tls.reality.enabled || tls.reality.public_key.isNotEmpty())
                // Xray's host > SNI > address: Build sends a non-REALITY SNI as the ws Host, and the core's httpupgrade falls back to the SNI.
                val sniHost = tls != null && tls.enabled && tls.server_name.isNotEmpty() &&
                    (transport.type == "httpupgrade" || (transport.type == "ws" && !reality))
                if (transport.host.isEmpty() && !sniHost && (transport.type == "ws" || transport.type == "httpupgrade" || transport.type == "http")) {
                    transport.host = original
                }
            }
            if (clone.hasXrayStream()) {
                val stream = clone.getXrayStream()
                if (stream.security == "tls" && stream.tls.serverName.isEmpty()) stream.tls.serverName = original
                if (stream.security == "reality" && stream.reality.serverName.isEmpty()) stream.reality.serverName = original
                // Xray's Host falls back to the SNI (for XHTTP the REALITY one too), set by now, before the address.
                val xrayTls = stream.security == "tls"
                if (!xrayTls && stream.network == "ws" && stream.ws.host.isEmpty()) stream.ws.host = original
                if (!xrayTls && stream.network == "httpupgrade" && stream.httpupgrade.host.isEmpty()) stream.httpupgrade.host = original
                if (!xrayTls && stream.security != "reality" && stream.network == "xhttp" && stream.xhttp.host.isEmpty()) {
                    stream.xhttp.host = original
                }
            }
            if (clone is OpenConnect && clone.tls.server_name.isEmpty()) clone.tls.server_name = original
            // Without a remote ID the core checks the server certificate against the address it dials; a PSK has no certificate.
            if (clone is Ikev2 && clone.remote_id.isEmpty() && clone.auth != IKEV2_AUTH_PSK) clone.remote_id = original
            val originalPort = base.serverPort
            val authority = if (originalPort > 0 && originalPort != 443) "$original:$originalPort" else original
            // sing-sstp's default Host header is the dialed address, with the port unless it is 443.
            if (clone is Sstp && clone.host.isEmpty()) clone.host = authority
            // The core sends the dialed address as :authority unless a Host header names another.
            if (clone is MasqueClient && clone.headers.filterIndexed { i, _ -> i % 2 == 0 }.none { it.equals("host", ignoreCase = true) }) {
                clone.headers.add("Host")
                clone.headers.add(authority)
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
        return clone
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
        if (serverlessReason(entity.type, entity.outbound) != Serverless.None) return EndpointResolution()
        val source = EndpointSource.fromJsonText(entity.endpointJson)
        if (source.mode != EndpointSource.Mode.IpList) return EndpointResolution()
        val cached = watching
        if (cached) synchronized(displayLock) { displayLists[source.ipListId] }?.let { return it }
        val resolution = resolve(source)
        if (cached) synchronized(displayLock) { displayLists[source.ipListId] = resolution }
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

    /** InvalidateEndpointDisplayCache: [watch] calls it on every change; call it after changes it cannot see. */
    @JvmStatic
    fun invalidateDisplayCache() {
        synchronized(displayLock) { displayLists.clear() }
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
