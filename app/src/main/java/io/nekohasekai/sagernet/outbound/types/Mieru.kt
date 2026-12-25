package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.SecurityLevel
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.link.LinkBuilder
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.acceptOptional
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.vplural
import io.nekohasekai.sagernet.validation.vtr

/** mieru.h mieruTransports. */
val mieruTransports = listOf("TCP", "UDP")

/** mieru.h mieruMultiplexing. */
val mieruMultiplexing = listOf("", "MULTIPLEXING_OFF", "MULTIPLEXING_LOW", "MULTIPLEXING_MIDDLE", "MULTIPLEXING_HIGH")

/** mieruMultiplexingLevels: the core also accepts the protobuf's MULTIPLEXING_DEFAULT. */
private val mieruMultiplexingLevels = mieruMultiplexing + "MULTIPLEXING_DEFAULT"

/** mieru.h mieruHandshakeModes. */
val mieruHandshakeModes = listOf("", "HANDSHAKE_STANDARD", "HANDSHAKE_NO_WAIT")

private val mieruHandshakeLevels = mieruHandshakeModes + "HANDSHAKE_DEFAULT"

/** mieru.h mieruHttpNoncePattern: mieru #336, a fixed nonce that opens like an HTTP request line ("GET / HTTP/1", "POST / HTTP/", "HEAD / HTTP/"). */
const val MIERU_HTTP_NONCE_PATTERN =
    "IlAIAyoYNDc0NTU0MjAyZjIwNDg1NDU0NTAyZjMxKhg1MDRmNTM1NDIwMmYyMDQ4NTQ1NDUwMmYqGDQ4NDU0MTQ0MjAyZjIwNDg1NDU0NTAyZg=="

/** mieru.h mieruFirstPacketFragmentPattern: mieru #337 (3.41) splits only each connection's first write, into an 8-16 byte fragment and the rest, 1-10 ms apart. */
const val MIERU_FIRST_PACKET_FRAGMENT_PATTERN = "GgwIARAKGAEgCCgQMAI="

/** MieruMergeTrafficPattern: the preset's top-level fields replace the pattern's; an empty or unreadable pattern becomes the preset. */
fun mieruMergeTrafficPattern(pattern: String, preset: String): String {
    val add = Base64Strict.decode(preset) ?: return pattern
    val replaced = HashSet<Long>()
    MieruProto.fields(add) { replaced.add(it.number); true }
    // Copying the kept fields' encoded spans yields a valid message, and appending the preset sets its fields.
    val merged = java.io.ByteArrayOutputStream()
    Base64Strict.decode(QtStrings.trimmed(pattern))?.let { current ->
        val ok = MieruProto.fields(current) { f ->
            if (f.number !in replaced) merged.write(current, f.begin, f.end - f.begin)
            true
        }
        if (!ok) merged.reset()
    }
    merged.write(add)
    return Base64Strict.encode(merged.toByteArray())
}

/** MieruSplitBinding (mieru.cpp): "8964/udp" as its port part and upper-cased protocol; the protocol is empty without a slash. */
fun mieruSplitBinding(item: String): Pair<String, String> {
    val slash = item.indexOf('/')
    if (slash < 0) return QtStrings.trimmed(item) to ""
    return QtStrings.trimmed(item.substring(0, slash)) to QtStrings.trimmed(item.substring(slash + 1)).uppercase()
}

/** The Checks of mieru.h. */
object MieruChecks {
    private val RANGE_STYLE = Validation.PortRangeStyle(sep = Validation.RangeSep.Dash, checkOrder = false)

    /** mieruPortRange: validateMieruOptions wants both ends within 1-65535 and begin <= end. */
    internal fun mieruPortRange(item: String): String {
        Validation.portRange(item, RANGE_STYLE).let { if (it.isNotEmpty()) return it }
        val sides = item.trim().split('-')
        val begin = sides[0].toIntOrNull() ?: 0
        val end = sides[1].toIntOrNull() ?: 0
        if (begin == 0 || end == 0) return vtr(R.string.validation_mieru_port_range_bounds)
        if (begin > end) return vtr(R.string.validation_mieru_port_range_order, end.toString(), begin.toString())
        return ""
    }

    internal fun mieruPortOrRange(port: String): String = if (port.contains('-')) mieruPortRange(port) else Validation.port(port)

    internal fun mieruBindingItem(item: String): String {
        val (port, protocol) = mieruSplitBinding(item)
        if (protocol.isNotEmpty() && protocol !in mieruTransports) return vtr(R.string.validation_mieru_binding_protocol)
        return mieruPortOrRange(port)
    }

    /** MieruServerPorts: the core reads each range with Sscanf("%d-%d"), so a single port must be written n-n. */
    @JvmStatic
    fun mieruServerPorts(ports: String): String = Validation.eachItem(ports, Validation.Split.Comma, { mieruPortRange(it) })

    /** MieruPortBindings: ports or begin-end ranges, each optionally followed by /TCP or /UDP. */
    @JvmStatic
    fun mieruPortBindings(bindings: String): String = Validation.eachItem(bindings, Validation.Split.Comma, { mieruBindingItem(it) })

    /** MieruMtu: UDP only; 0 keeps mieru's default. */
    @JvmStatic
    fun mieruMtu(mtu: String): String {
        if (QtStrings.trimmed(mtu) == "0") return ""
        return Validation.int(mtu, 1280, 1500)
    }

    /** MieruTrafficPattern: the core decodes it as padded standard base64. */
    @JvmStatic
    fun mieruTrafficPattern(pattern: String): String {
        Validation.base64(pattern).let { if (it.isNotEmpty()) return it }
        if (pattern.trim().length % 4 == 0) return ""
        return vtr(R.string.validation_mieru_traffic_pattern_padding)
    }
}

/** mieru (include/configs/outbounds/mieru.h, src/configs/outbounds/mieru.cpp). */
class Mieru : Outbound("mieru") {
    @JvmField var transport: String = "TCP"
    @JvmField var username: String = ""
    @JvmField var password: String = ""
    @JvmField var multiplexing: String = ""
    @JvmField var handshake_mode: String = ""

    /** UDP only; 0 keeps mieru's default. */
    @JvmField var mtu: Int = 0
    @JvmField var traffic_pattern: String = ""

    /** Comma-separated port ranges ("9000-9010,9020-9030") on [transport]; exported as sing-box's server_ports array. */
    @JvmField var server_ports: String = ""

    /** Comma-separated ports or ranges with their own protocol ("8964/UDP,9000-9010/TCP"); without one they use [transport]. */
    @JvmField var port_bindings: String = ""

    private class MieruPort(val port: String, val protocol: String)

    /**
     * mieru::ParseFromLink: the "simple" mierus:// link, or the base64 ClientConfig of "mieru export config", which
     * has no '@' where the simple form always carries a user.
     */
    override fun parseFromLink(link: String): Boolean {
        if (link.startsWith("mieru://", ignoreCase = true) && !QtStrings.substrBefore(link, "#").contains('@')) return parseConfigLink(link)
        val url = LinkParser.parse(link)
        if (!url.isValid || url.host.isEmpty()) return false
        val q = url.query
        super.parseFromLink(url)
        username = url.userName
        password = url.password

        // mieru form-encodes its query, so a space in the profile name arrives as '+'.
        profileName(LinkCodec.decodeFully(LinkCodec.recodeQueryFullyEncoded(q.value("profile")).replace('+', ' ')))
        // The n-th port pairs with the n-th protocol.
        val protocols = q.items.filter { it.first == "protocol" }.map { LinkCodec.decodeComponent(it.second) }
        val ports = ArrayList<MieruPort>()
        for ((i, item) in q.items.filter { it.first == "port" }.withIndex()) {
            val port = QtStrings.trimmed(LinkCodec.decodeComponent(item.second))
            if (port.isNotEmpty()) ports.add(MieruPort(port, QtStrings.trimmed(protocols.getOrElse(i) { "" }).uppercase()))
        }
        // Husi writes its one port in the authority and no port items.
        if (ports.isEmpty() && serverPort > 0) ports.add(MieruPort(serverPort.toString(), QtStrings.trimmed(protocols.getOrElse(0) { "" }).uppercase()))
        assignPorts(ports)

        if (q.has("multiplexing")) multiplexing = q.valueFully("multiplexing")
        if (q.has("handshake-mode")) handshake_mode = q.valueFully("handshake-mode")
        if (q.has("mtu")) importMtu(q.valueFully("mtu"))
        // mieru percent-encodes the base64 '+' and '/', which only the fully decoded form turns back
        if (q.has("traffic-pattern")) traffic_pattern = q.valueFully("traffic-pattern")
        importTuning()
        return true
    }

    /** mieruProfileName: a link without a #name takes mieru's profile name, unless it is the stock "default". */
    private fun profileName(profile: String) {
        val trimmed = QtStrings.trimmed(profile)
        if (name.isEmpty() && trimmed != "default") name = trimmed
    }

    /**
     * mieruAssignPorts: the first port's protocol becomes [transport]. As in the editor, plain ranges go to
     * [server_ports] and any other extra port to [port_bindings].
     */
    private fun assignPorts(ports: List<MieruPort>) {
        if (ports.isNotEmpty() && ports[0].protocol.isNotEmpty()) transport = ports[0].protocol
        val ranges = ArrayList<String>()
        val bindings = ArrayList<String>()
        serverPort = 0
        for (item in ports) {
            val port = item.port
            val protocol = item.protocol.ifEmpty { transport }
            if (!acceptOptional("port", MieruChecks.mieruPortOrRange(port), port)) continue
            if (protocol != transport) {
                if (acceptOptional("protocol", Validation.oneOf(protocol, mieruTransports), protocol)) bindings.add("$port/$protocol")
            } else if (port.contains('-')) {
                ranges.add(port)
            } else if (serverPort == 0) {
                serverPort = QtStrings.toInt(port)
            } else {
                bindings.add(port)
            }
        }
        server_ports = ranges.joinToString(",")
        port_bindings = bindings.joinToString(",")
    }

    /** parseMieruConfigLink: mieru://<base64 ClientConfig>, appctl/proto/clientcfg.proto and base.proto. */
    private fun parseConfigLink(link: String): Boolean {
        val hash = link.indexOf('#')
        if (hash >= 0) name = QtStrings.trimmed(LinkCodec.decodeFully(link.substring(hash + 1)))
        var encoded = QtStrings.trimmed(LinkCodec.decodeFully(if (hash < 0) link.substring(8) else link.substring(8, hash)))
        while (encoded.length % 4 != 0) encoded += "="
        val decoded = Base64Strict.decode(encoded, urlSafe = encoded.contains('-') || encoded.contains('_')) ?: return false

        val profiles = ArrayList<ByteArray>()
        var active = ""
        val config = MieruProto.fields(decoded) { f ->
            if (f.number == 1L && f.wire == 2) profiles.add(f.bytes)
            else if (f.number == 2L && f.wire == 2) active = f.text()
            true
        }
        if (!config || profiles.isEmpty()) return false

        fun nameOf(profile: ByteArray): String {
            var profileName = ""
            MieruProto.fields(profile) { f ->
                if (f.number == 1L && f.wire == 2) profileName = f.text()
                true
            }
            return profileName
        }
        var chosen = profiles[0]
        for (profile in profiles) {
            if (active.isNotEmpty() && nameOf(profile) == active) chosen = profile
        }
        if (profiles.size > 1) ParseDiag.warn("profiles", vplural(R.plurals.validation_mieru_more_profiles, profiles.size - 1))

        val servers = ArrayList<ByteArray>()
        var dialer = false
        var hashed = false
        val profileOk = MieruProto.fields(chosen) { f ->
            when (f.number) {
                1L -> profileName(f.text())
                2L -> return@fields MieruProto.fields(f.bytes) { user ->
                    if (user.number == 1L && user.wire == 2) username = user.text()
                    else if (user.number == 2L && user.wire == 2) password = user.text()
                    else if (user.number == 3L && user.wire == 2) hashed = user.bytes.isNotEmpty()
                    true
                }
                3L -> servers.add(f.bytes)
                4L -> importMtu(f.varint.toInt().toString())
                5L -> return@fields MieruProto.fields(f.bytes) { level ->
                    if (level.number == 1L && level.wire == 0) multiplexing = MieruProto.enumName(level.varint, mieruMultiplexing)
                    true
                }
                6L -> handshake_mode = MieruProto.enumName(f.varint, mieruHandshakeModes)
                // Kept as the same protobuf bytes, which is what the outbound's traffic_pattern holds.
                7L -> traffic_pattern = Base64Strict.encode(f.bytes)
                8L -> dialer = true
            }
            true
        }
        if (!profileOk || servers.isEmpty()) return false
        if (password.isEmpty() && hashed) {
            ParseDiag.error("password", vtr(R.string.validation_mieru_hashed_password))
            return false
        }
        if (servers.size > 1) ParseDiag.warn("servers", vplural(R.plurals.validation_mieru_more_servers, servers.size - 1))
        if (dialer) ParseDiag.warn("dialer", vtr(R.string.validation_mieru_dialer))

        var ip = ""
        var domain = ""
        val ports = ArrayList<MieruPort>()
        val serverOk = MieruProto.fields(servers[0]) server@{ f ->
            if (f.number == 1L && f.wire == 2) {
                ip = f.text()
            } else if (f.number == 2L && f.wire == 2) {
                domain = f.text()
            } else if (f.number == 3L && f.wire == 2) {
                var port = ""
                var protocol = ""
                val bindingOk = MieruProto.fields(f.bytes) { b ->
                    if (b.number == 1L && b.wire == 0) port = b.varint.toInt().toString()
                    else if (b.number == 2L && b.wire == 0) protocol = MieruProto.enumName(b.varint, MIERU_PROTO_TRANSPORTS)
                    else if (b.number == 3L && b.wire == 2) port = QtStrings.trimmed(b.text())
                    true
                }
                if (!bindingOk) return@server false
                ports.add(MieruPort(port, protocol))
            }
            true
        }
        if (!serverOk) return false
        // mieru ignores ipAddress when domainName is set.
        server = if (domain.isEmpty()) QtStrings.trimmed(ip) else Hosts.toAceHost(QtStrings.trimmed(domain))
        assignPorts(ports)
        importTuning()
        return true
    }

    /** mieru::ParseFromClash: mihomo takes a port or a port-range; the core takes both. */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "mieru") return false
        baseParseFromClash(proxy)
        username = proxy.string("username")
        password = proxy.string("password")
        val range = QtStrings.trimmed(proxy.string("port-range"))
        if (range.isNotEmpty() && acceptOptional("port-range", MieruChecks.mieruPortRange(range), range)) server_ports = range
        val clashTransport = proxy.string("transport")
        if (clashTransport.isNotEmpty()) transport = QtStrings.trimmed(clashTransport).uppercase()
        multiplexing = proxy.string("multiplexing")
        handshake_mode = proxy.string("handshake-mode")
        traffic_pattern = proxy.string("traffic-pattern")
        importTuning()
        return true
    }

    /** mieru::ParseFromJson. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "mieru") return false
        super.parseFromJson(obj)
        if (obj.contains("transport")) transport = obj.string("transport")
        if (obj.contains("username")) username = obj.string("username")
        if (obj.contains("password")) password = obj.string("password")
        if (obj.contains("multiplexing")) multiplexing = obj.string("multiplexing")
        if (obj.contains("handshake_mode")) handshake_mode = obj.string("handshake_mode")
        if (obj.contains("mtu")) mtu = obj.int("mtu")
        if (obj.contains("traffic_pattern")) traffic_pattern = obj.string("traffic_pattern")
        if (obj.contains("server_ports")) {
            // sing-box also takes a single range as a plain string
            server_ports = if (obj.isString("server_ports")) {
                obj.string("server_ports").trim()
            } else {
                obj.array("server_ports").strings().joinToString(",") { it.trim() }
            }
        }
        if (obj.contains("port_bindings")) port_bindings = bindingsFromJson(obj.array("port_bindings")).joinToString(",")
        if (ParseDiag.active()) {
            transport = transport.trim().uppercase()
            importTuning()
            if (!acceptOptional("mtu", MieruChecks.mieruMtu(mtu.toString()), mtu.toString())) mtu = 0
            port_bindings = Validation.items(port_bindings, Validation.Split.Comma)
                .filter { acceptOptional("port_bindings", MieruChecks.mieruBindingItem(it), it) }
                .joinToString(",")
        }
        return true
    }

    /** mieruImportMtu. */
    private fun importMtu(raw: String) {
        val text = QtStrings.trimmed(raw)
        if (acceptOptional("mtu", MieruChecks.mieruMtu(text), text)) mtu = QtStrings.toInt(text)
    }

    /**
     * mieruImportTuning: an unknown multiplexing level, handshake mode or a malformed traffic pattern is dropped; a
     * missing = padding is restored. Husi writes MEDIUM for mieru's MIDDLE.
     */
    private fun importTuning() {
        multiplexing = QtStrings.trimmed(multiplexing).uppercase()
        if (multiplexing == "MULTIPLEXING_MEDIUM") multiplexing = "MULTIPLEXING_MIDDLE"
        handshake_mode = QtStrings.trimmed(handshake_mode).uppercase()
        var pattern = QtStrings.trimmed(traffic_pattern)
        if (!acceptOptional("multiplexing", Validation.oneOf(multiplexing, mieruMultiplexingLevels), multiplexing)) multiplexing = ""
        if (!acceptOptional("handshake_mode", Validation.oneOf(handshake_mode, mieruHandshakeLevels), handshake_mode)) handshake_mode = ""
        if (Validation.base64(pattern).isEmpty()) {
            while (pattern.length % 4 != 0) pattern += "="
        }
        if (!acceptOptional("traffic_pattern", MieruChecks.mieruTrafficPattern(pattern))) pattern = ""
        traffic_pattern = pattern
    }

    /**
     * mieru::ExportToLink: no authority port; every port is a repeated "port" item paired with a "protocol" item.
     * The desktop calls setUserName/setPassword unconditionally, which for the null QString of an unset member
     * clears the section; only non-empty values are written here (a stored profile never carries empty ones).
     */
    override fun exportToLink(): String {
        val url = LinkBuilder("mierus")
        if (username.isNotEmpty()) url.setUserName(username)
        if (password.isNotEmpty()) url.setPassword(password)
        url.host = server
        if (name.isNotEmpty()) url.fragment = name

        // mieru requires a profile name, which is not modelled
        url.addQueryItem("profile", "default")

        val protocol = if (transport.isEmpty()) "TCP" else transport.uppercase()
        fun addPort(port: String, own: String = "") {
            url.addQueryItem("port", port)
            url.addQueryItem("protocol", own.ifEmpty { protocol })
        }
        if (serverPort > 0) addPort(serverPort.toString())
        for (range in Validation.items(server_ports, Validation.Split.Comma)) addPort(range)
        for (binding in Validation.items(port_bindings, Validation.Split.Comma)) {
            val (port, own) = mieruSplitBinding(binding)
            addPort(port, own)
        }

        if (mtu > 0) url.addQueryItem("mtu", mtu.toString())
        if (multiplexing.isNotEmpty()) url.addQueryItem("multiplexing", multiplexing)
        if (handshake_mode.isNotEmpty()) url.addQueryItem("handshake-mode", handshake_mode)
        if (traffic_pattern.isNotEmpty()) url.addQueryItem("traffic-pattern", traffic_pattern)
        url.addQueryItems(baseLinkQuery())
        return url.build()
    }

    /** mieru.cpp:117-130. */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "mieru"
        obj.merge(baseExportToJson())
        writeFields(obj, mtu != 0)
        return obj
    }

    /** mieru.cpp:132-145. */
    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "mieru"
        obj.merge(baseBuild(ctx))
        writeFields(obj, mtu > 0)
        return BuildResult(obj)
    }

    private fun writeFields(obj: JsonObject, writeMtu: Boolean) {
        obj["transport"] = if (transport.isEmpty()) "TCP" else transport
        if (username.isNotEmpty()) obj["username"] = username
        if (password.isNotEmpty()) obj["password"] = password
        if (multiplexing.isNotEmpty()) obj["multiplexing"] = multiplexing
        if (handshake_mode.isNotEmpty()) obj["handshake_mode"] = handshake_mode
        if (writeMtu) obj["mtu"] = mtu
        if (traffic_pattern.isNotEmpty()) obj["traffic_pattern"] = traffic_pattern
        val ports = serverPortsArray()
        if (ports.isNotEmpty()) obj["server_ports"] = ports
        val bindings = bindingsJson()
        if (bindings.isNotEmpty()) obj["port_bindings"] = bindings
    }

    /** mieruBindingsJson: sing-box's port_bindings objects, a port or a port_range with an optional transport. */
    private fun bindingsJson(): JsonArray {
        val array = JsonArray()
        for (item in Validation.items(port_bindings, Validation.Split.Comma)) {
            val (port, protocol) = mieruSplitBinding(item)
            val binding = JsonObject()
            if (port.contains('-')) binding["port_range"] = port else binding["port"] = QtStrings.toInt(port)
            if (protocol.isNotEmpty()) binding["transport"] = protocol
            array.add(binding)
        }
        return array
    }

    /** mieru.cpp:11-18 splitServerPorts. */
    private fun serverPortsArray(): JsonArray {
        val arr = JsonArray()
        for (part in QtStrings.splitSkipEmpty(server_ports, ",")) {
            val range = part.trim()
            if (range.isNotEmpty()) arr.add(range)
        }
        return arr
    }

    /** mieru.cpp:147-150. */
    override fun displayType(): String = "Mieru"

    /** mieru::ServerPortOptional: server_ports or port_bindings supply the ports. */
    override fun serverPortOptional(): Boolean =
        serverPortsArray().isNotEmpty() || Validation.items(port_bindings, Validation.Split.Comma).isNotEmpty()

    /** mieru::Validate. */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Error, "username", Validation.required(username))
        issues.addIssue(Severity.Error, "password", Validation.required(password))
        issues.addIssue(Severity.Error, "transport", Validation.oneOf(transport, mieruTransports), transport)
        issues.addIssue(Severity.Error, "multiplexing", Validation.oneOf(multiplexing, mieruMultiplexingLevels), multiplexing)
        issues.addIssue(Severity.Error, "handshake_mode", Validation.oneOf(handshake_mode, mieruHandshakeLevels), handshake_mode)
        issues.addIssue(Severity.Error, "mtu", MieruChecks.mieruMtu(mtu.toString()), mtu.toString())
        issues.addIssue(Severity.Error, "server_ports", MieruChecks.mieruServerPorts(server_ports), server_ports)
        issues.addIssue(Severity.Error, "port_bindings", MieruChecks.mieruPortBindings(port_bindings), port_bindings)
        issues.addIssue(Severity.Error, "traffic_pattern", MieruChecks.mieruTrafficPattern(traffic_pattern))
    }

    /** mieru.cpp:152-155. */
    override fun security(): SecurityInfo = SecurityInfo("Encrypted", "", SecurityLevel.Secure)

    private companion object {
        /** base.proto TransportProtocol. */
        val MIERU_PROTO_TRANSPORTS = listOf("UNKNOWN_TRANSPORT_PROTOCOL", "UDP", "TCP")

        /** mieruBindingsFromJson. */
        fun bindingsFromJson(array: JsonArray): List<String> = array.map { value ->
            val binding = value as? JsonObject ?: JsonObject()
            val range = QtStrings.trimmed(binding.string("port_range"))
            val item = if (range.isEmpty()) binding.int("port").toString() else range
            val protocol = QtStrings.trimmed(binding.string("transport"))
            if (protocol.isEmpty()) item else "$item/$protocol"
        }
    }
}

/** The protobuf wire format, enough to read mieru's exported ClientConfig. */
private object MieruProto {
    /** [begin] until [end] is the field's encoded span, key included, within the message. */
    class Field(val number: Long, val wire: Int, val varint: Long, val bytes: ByteArray, val begin: Int, val end: Int) {
        fun text(): String = String(bytes, Charsets.UTF_8)
    }

    private fun readVarint(data: ByteArray, at: IntArray): Long? {
        var value = 0L
        var shift = 0
        while (shift < 64) {
            if (at[0] >= data.size) return null
            val byte = data[at[0]++].toInt() and 0xFF
            value = value or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return value
            shift += 7
        }
        return null
    }

    /** forEachProtoField: [visit] for each field of a message; false when the message is malformed or [visit] refuses a field. */
    fun fields(data: ByteArray, visit: (Field) -> Boolean): Boolean {
        val at = intArrayOf(0)
        while (at[0] < data.size) {
            val begin = at[0]
            val key = readVarint(data, at) ?: return false
            val wire = (key and 7L).toInt()
            var varint = 0L
            var bytes = ByteArray(0)
            when (wire) {
                0 -> varint = readVarint(data, at) ?: return false
                1, 5 -> {
                    val size = if (wire == 1) 8 else 4
                    if (data.size - at[0] < size) return false
                    at[0] += size
                }
                2 -> {
                    val length = readVarint(data, at) ?: return false
                    if (length < 0 || length > data.size - at[0]) return false
                    bytes = data.copyOfRange(at[0], at[0] + length.toInt())
                    at[0] += length.toInt()
                }
                else -> return false
            }
            if (!visit(Field(key ushr 3, wire, varint, bytes, begin, at[0]))) return false
        }
        return true
    }

    /** protoEnumName. */
    fun enumName(value: Long, names: List<String>): String =
        if (value >= 0 && value < names.size) names[value.toInt()] else java.lang.Long.toUnsignedString(value)
}
