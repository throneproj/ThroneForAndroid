package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.common.QuicFields
import io.nekohasekai.sagernet.outbound.common.Tls
import io.nekohasekai.sagernet.outbound.common.importTlsFingerprint
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.JsonWriter
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.outbound.link.LinkBuilder
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.link.LinkQuery
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.acceptOptional
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.jsonStringList
import io.nekohasekai.sagernet.validation.vtr

/** sing-box masque.DefaultPath. */
const val MASQUE_CLIENT_DEFAULT_PATH = "/.well-known/masque/ip/{target}/{ipproto}/"
const val MASQUE_CLIENT_DEFAULT_PROTOCOL = "connect-ip"
const val MASQUE_CLIENT_DEFAULT_MTU = 1280

/** Endpoint keys of a plain sing-box masque-client that Throne decides itself. */
private val MASQUE_CLIENT_DROPPED_KEYS = listOf("system", "name", "advertise_routes", "on_demand")
private val MASQUE_CLIENT_TLS_PATH_KEYS = listOf("certificate_path", "client_certificate_path", "client_key_path")

/** HTTP2Options, the only version fields the core takes for HTTP/2. */
private val MASQUE_CLIENT_HTTP2_KEYS = setOf(
    "idle_timeout", "keep_alive_period", "stream_receive_window", "connection_receive_window", "max_concurrent_streams",
)

private fun isAuthorization(name: String) = name.equals("authorization", ignoreCase = true)

/** The "Basic " credentials of an Authorization value, null for another scheme. */
private fun basicCredentials(value: String): String? {
    val text = QtStrings.trimmed(value)
    val space = text.indexOf(' ')
    if (space <= 0 || !text.substring(0, space).equals("basic", ignoreCase = true)) return null
    return QtStrings.trimmed(text.substring(space + 1))
}

/** The headers object of a masque:// link that signs in with Basic, else null. */
private fun basicSignInHeaders(query: LinkQuery): JsonObject? {
    for (text in query.valueDecodings("headers", true)) {
        val headers = JsonInput.parseObject(text)
        if (headers.keys().any { isAuthorization(it) && basicCredentials(headers.string(it)) != null }) return headers
    }
    return null
}

/** badoption.HTTPHeader: a value is a string or a list of strings. */
private fun headerPairs(obj: JsonObject): MutableList<String> {
    val pairs = ArrayList<String>()
    for (key in obj.sortedKeys()) {
        val value = obj[key]
        pairs.add(key)
        pairs.add(if (value is JsonArray) value.filterIsInstance<String>().joinToString(", ") else obj.string(key))
    }
    return pairs
}

private fun headerNames(headers: List<String>): List<String> = headers.filterIndexed { i, _ -> i % 2 == 0 }

/** The Checks of masqueClient.h, shared by the editor and [MasqueClient.validate]. */
object MasqueClientChecks {
    @JvmField
    val VERSIONS: List<String> = listOf("0", "1", "2", "3")

    @JvmField
    val CONNECT_MODES: List<String> = listOf("extended", "plain")

    /** MasqueClientPath: sing-box masque.ParseTemplate. */
    @JvmStatic
    fun path(text: String): String {
        if (text.isEmpty()) return ""
        if (!text.startsWith('/')) return vtr(R.string.validation_masque_client_path_slash)
        if (text.any { it.code !in 0x21..0x7e }) return vtr(R.string.validation_masque_client_path_chars)
        var rest = text
        while (true) {
            val open = rest.indexOf('{')
            if (open < 0) break
            val close = rest.indexOf('}', open)
            if (close < 0) return vtr(R.string.validation_masque_client_path_expression)
            val body = rest.substring(open + 1, close)
            if (body.isEmpty() || body[0] in "+#./;") return vtr(R.string.validation_masque_client_path_expression)
            rest = rest.substring(close + 1)
        }
        return ""
    }

    /** MasqueClientMtu: empty or 0 is the core's 1280; the tunnel carries IPv6, which needs at least 1280. */
    @JvmStatic
    fun mtu(text: String): String {
        if (text.isBlank() || Validation.toInt(text) == 0L) return ""
        return Validation.int(text, MASQUE_CLIENT_DEFAULT_MTU.toLong(), 65535)
    }

    /** MasqueClientCredentials: with a user name the core replaces the Authorization header (a warning). */
    @JvmStatic
    fun credentials(username: Boolean, headers: List<String>): String {
        if (!username || headerNames(headers).none(::isAuthorization)) return ""
        return vtr(R.string.validation_masque_client_auth_header)
    }

    /** Name and value pairs with HTTP token names. */
    @JvmStatic
    fun headers(headers: List<String>): String {
        if (headers.size % 2 != 0) return vtr(R.string.validation_header_lines)
        for (name in headerNames(headers)) {
            val message = Validation.httpToken(name)
            if (message.isNotEmpty()) return vtr(R.string.validation_naive_header_name, name, message)
        }
        return ""
    }
}

/**
 * masqueClient (include/configs/outbounds/masqueClient.h): the sing-box `masque-client` endpoint, RFC 9484 CONNECT-IP
 * with HTTP Basic sign-in as 3x-ui panels serve it. [headers] holds name/value pairs; credentials stay in
 * [username] and [password].
 */
class MasqueClient : Outbound("masque-client") {
    @JvmField var username: String = ""
    @JvmField var password: String = ""
    /** Empty is connect-ip. */
    @JvmField var protocol: String = ""
    /** Empty is [MASQUE_CLIENT_DEFAULT_PATH]. */
    @JvmField var path: String = ""
    @JvmField var headers: MutableList<String> = ArrayList()
    /** 0 = HTTP/3 falling back to HTTP/2, 1 = HTTP/1.1, 2 = HTTP/2, 3 = HTTP/3. */
    @JvmField var version: Int = 0
    @JvmField var disable_version_fallback: Boolean = false
    @JvmField var connection_rotation_interval: String = ""
    /** Empty is extended. */
    @JvmField var http2_connect_mode: String = ""
    @JvmField var capsule_include_context_id: Boolean = true
    /** Empty: the server assigns them. */
    @JvmField var address: MutableList<String> = ArrayList()
    /** 0 is the core's 1280. */
    @JvmField var mtu: Int = 0
    @JvmField var tls: Tls = Tls()
    @JvmField var quic: QuicFields = QuicFields()

    init {
        serverPort = 443
        tls.enabled = true
    }

    override fun hasTls(): Boolean = true
    override fun mustTls(): Boolean = true
    override fun hasQuic(): Boolean = true
    override fun getTls(): Tls = tls
    override fun getQuic(): QuicFields = quic

    /** HTTP/3 dials through qtls, which takes neither uTLS nor REALITY. */
    fun usesQuic(): Boolean = version == 0 || version == 3

    fun dialsTcp(): Boolean = version == 1 || version == 2 || !disable_version_fallback

    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Error, "path", MasqueClientChecks.path(path), path)
        val versionText = version.toString()
        issues.addIssue(Severity.Error, "version", Validation.oneOf(versionText, MasqueClientChecks.VERSIONS), versionText)
        issues.addIssue(
            Severity.Error, "connection_rotation_interval",
            HttpChecks.connectionRotationInterval(connection_rotation_interval, version), connection_rotation_interval,
        )
        issues.addIssue(
            Severity.Error, "http2_connect_mode",
            Validation.oneOf(http2_connect_mode, MasqueClientChecks.CONNECT_MODES), http2_connect_mode,
        )
        issues.addIssue(
            Severity.Error, "address",
            Validation.eachItem(address.joinToString(","), Validation.Split.Comma, Validation.Rules.cidr()),
        )
        val mtuText = mtu.toString()
        issues.addIssue(Severity.Error, "mtu", MasqueClientChecks.mtu(mtuText), mtuText)
        issues.addIssue(Severity.Error, "headers", MasqueClientChecks.headers(headers))
        issues.addIssue(Severity.Warning, "headers", MasqueClientChecks.credentials(username.isNotEmpty(), headers))
        issues.addIssue(Severity.Warning, "password", HttpChecks.httpAuth(username, password))
        if (usesQuic() && tls.utls.enabled && tls.utls.fingerPrint.isNotEmpty()) {
            issues.addIssue(Severity.Warning, "tls.utls.fingerprint", vtr(R.string.validation_masque_client_utls_quic))
        }
    }

    /** A 3x-ui link: the Basic credentials of its headers become [username] and [password]. */
    override fun parseFromLink(link: String): Boolean {
        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        val q = url.query
        val signIn = basicSignInHeaders(q) ?: return false
        super.parseFromLink(url)
        if (serverPort == 0) serverPort = 443

        headers = ArrayList()
        var signedIn = false
        for (name in signIn.keys()) {
            val value = signIn.string(name)
            if (!signedIn && isAuthorization(name)) {
                val decoded = basicCredentials(value)?.let { Base64Strict.decodeToString(it) }.orEmpty()
                val colon = decoded.indexOf(':')
                if (colon >= 0) {
                    username = decoded.substring(0, colon)
                    password = decoded.substring(colon + 1)
                    signedIn = true
                    continue
                }
            }
            headers.add(name)
            headers.add(value)
        }

        val carriers = QtStrings.trimmed(q.valueFully("alpn")).lowercase().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        version = when (carriers) {
            listOf("h2") -> 2
            listOf("http/1.1") -> 1
            else -> 0
        }
        disable_version_fallback = version != 0
        if (q.has("path")) path = q.valueFully("path")

        tls.enabled = true
        if (q.has("sni")) tls.server_name = QtStrings.trimmed(q.valueFully("sni"))
        for (key in listOf("allowInsecure", "insecure")) {
            if (q.has(key)) {
                val flag = QtStrings.trimmed(q.valueFully(key)).lowercase()
                tls.insecure = flag == "1" || flag == "true"
            }
        }
        if (q.has("fp")) {
            tls.utls.fingerPrint = importTlsFingerprint(q.valueFully("fp"), "fp")
            tls.utls.enabled = tls.utls.fingerPrint.isNotEmpty()
        }
        return server.isNotEmpty()
    }

    /** Throne's stored form and plain sing-box masque-client endpoints; the keys Throne decides itself are dropped. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "masque-client") return false
        super.parseFromJson(obj)
        if (obj.contains("username")) username = obj.string("username")
        if (obj.contains("password")) password = obj.string("password")
        if (obj.contains("protocol")) protocol = QtStrings.trimmed(obj.string("protocol"))
        if (obj.contains("path")) path = obj.string("path")
        if (obj.isObject("headers")) headers = headerPairs(obj.obj("headers"))
        if (obj.contains("version")) {
            val value = obj.int("version")
            val text = value.toString()
            if (!ParseDiag.active() || acceptOptional("version", Validation.oneOf(text, MasqueClientChecks.VERSIONS), text)) version = value
        }
        if (obj.contains("disable_version_fallback")) disable_version_fallback = obj.bool("disable_version_fallback")
        if (obj.contains("connection_rotation_interval")) {
            val value = obj.string("connection_rotation_interval").trim()
            val problem = HttpChecks.connectionRotationInterval(value, version)
            if (!ParseDiag.active() || acceptOptional("connection_rotation_interval", problem, value)) connection_rotation_interval = value
        }
        if (obj.contains("http2_connect_mode")) {
            val mode = QtStrings.trimmed(obj.string("http2_connect_mode"))
            if (!ParseDiag.active() || acceptOptional("http2_connect_mode", Validation.oneOf(mode, MasqueClientChecks.CONNECT_MODES), mode)) {
                http2_connect_mode = mode
            }
        }
        // The key sing-box replaced in 1.15.0-beta.5; saved profiles may still carry it.
        if (obj.contains("capsule_include_context_id")) capsule_include_context_id = obj.bool("capsule_include_context_id")
        if (obj.contains("disable_capsule_context_id")) capsule_include_context_id = !obj.bool("disable_capsule_context_id")
        // Listable: the core accepts a bare string as well as an array.
        if (obj.contains("address")) address = Masque.hostPrefixed(jsonStringList(obj["address"], "address"))
        if (ParseDiag.active()) address = address.filterTo(ArrayList()) { acceptOptional("address", Validation.cidr(it), it) }
        if (obj.contains("mtu")) mtu = obj.int("mtu")
        if (obj.contains("tls")) tls.parseFromJson(obj.obj("tls"))
        tls.enabled = true
        quic.parseFromJson(obj)

        val dropped = MASQUE_CLIENT_DROPPED_KEYS.filter { key ->
            when (val value = obj[key]) {
                null -> false
                is Boolean -> value
                is String -> value.isNotBlank()
                is JsonArray -> value.isNotEmpty()
                else -> true
            }
        }
        if (dropped.isNotEmpty()) ParseDiag.warn(dropped.joinToString(", "), vtr(R.string.validation_masque_client_dropped))
        // The core would read any file it is pointed at, so only inline material is taken.
        val paths = ArrayList<String>()
        for (key in MASQUE_CLIENT_TLS_PATH_KEYS) {
            if (obj.obj("tls").string(key).isNotBlank()) paths.add("tls.$key")
        }
        if (tls.ech.config_path.isNotBlank()) paths.add("tls.ech.config_path")
        tls.certificate_path = ""
        tls.client_certificate_path = ""
        tls.client_key_path = ""
        tls.ech.config_path = ""
        if (paths.isNotEmpty()) ParseDiag.warn(paths.joinToString(", "), vtr(R.string.validation_ikev2_file_paths))
        return true
    }

    /** The 3x-ui form: the credentials go back into a Basic Authorization header, ahead of the extra headers. */
    override fun exportToLink(): String {
        val url = LinkBuilder("masque")
        url.host = server
        url.port = serverPort
        url.addQueryItem("type", "masque")
        url.addQueryItem("security", "tls")
        url.addQueryItem("alpn", when (version) {
            2 -> "h2"
            1 -> "http/1.1"
            else -> "h3"
        })
        if (tls.server_name.isNotEmpty()) url.addQueryItem("sni", tls.server_name)
        if (tls.utls.enabled && tls.utls.fingerPrint.isNotEmpty()) url.addQueryItem("fp", tls.utls.fingerPrint)
        if (tls.insecure) url.addQueryItem("allowInsecure", "1")
        if (path.isNotEmpty()) url.addQueryItemPercentEncoded("path", LinkCodec.percentEncodeAll(path))
        // JsonWriter sorts keys, and Authorization must come first.
        val members = ArrayList<String>()
        if (username.isNotEmpty()) {
            members.add(JsonWriter.write("Authorization") + ":" + JsonWriter.write("Basic " + Base64Strict.encode("$username:$password")))
        }
        for (i in 0 until headers.size - 1 step 2) {
            members.add(JsonWriter.write(headers[i]) + ":" + JsonWriter.write(headers[i + 1]))
        }
        if (members.isNotEmpty()) {
            url.addQueryItemPercentEncoded("headers", LinkCodec.percentEncodeAll(members.joinToString(",", "{", "}")))
        }
        url.addQueryItems(baseLinkQuery())
        if (name.isNotEmpty()) url.fragment = name
        return url.build()
    }

    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "masque-client"
        obj.merge(baseExportToJson())
        writeFields(obj)
        if (connection_rotation_interval.isNotEmpty()) obj["connection_rotation_interval"] = connection_rotation_interval
        obj["tls"] = tls.exportToJson()
        obj.merge(quic.exportToJson())
        return obj
    }

    /** One server serves many accounts; the user name tells them apart. */
    override fun exportIdentity(): JsonObject {
        val obj = super.exportIdentity()
        if (username.isNotEmpty()) obj["username"] = username
        return obj
    }

    override fun build(ctx: BuildContext): BuildResult {
        tls.enabled = true
        val obj = JsonObject()
        obj["type"] = "masque-client"
        if (name.isNotEmpty()) obj["tag"] = name
        obj.merge(baseBuild(ctx))
        writeFields(obj)
        // An imported HTTP/1.1 profile may still carry one, which the core would refuse.
        if (version != 1 && connection_rotation_interval.isNotBlank()) obj["connection_rotation_interval"] = connection_rotation_interval.trim()
        // REALITY, the only TLS build error, is dropped here.
        val tlsObject = tls.build(ctx)
        tlsObject.remove("reality")
        if (usesQuic()) tlsObject.remove("utls")
        obj["tls"] = tlsObject
        // The core reads QUIC fields for HTTP/3, only the HTTP/2 ones for HTTP/2 and none for HTTP/1.1.
        val quicObject = quic.build(ctx)
        when (version) {
            1 -> {}
            2 -> {
                for ((key, value) in quicObject) if (key in MASQUE_CLIENT_HTTP2_KEYS) obj[key] = value
            }
            else -> obj.merge(quicObject)
        }
        return BuildResult(obj)
    }

    private fun writeFields(obj: JsonObject) {
        if (username.isNotEmpty()) obj["username"] = username
        if (password.isNotEmpty()) obj["password"] = password
        if (protocol.isNotEmpty()) obj["protocol"] = protocol
        if (path.isNotEmpty()) obj["path"] = path
        val headerObject = JsonValues.pairListToObject(headers)
        if (headerObject.isNotEmpty()) obj["headers"] = headerObject
        if (version != 0) obj["version"] = version
        if (disable_version_fallback) obj["disable_version_fallback"] = true
        if (http2_connect_mode.isNotEmpty()) obj["http2_connect_mode"] = http2_connect_mode
        if (!capsule_include_context_id) obj["disable_capsule_context_id"] = true
        if (address.isNotEmpty()) obj["address"] = JsonValues.stringArray(address)
        if (mtu > 0) obj["mtu"] = mtu
    }

    override fun displayType(): String = "MASQUE IP"

    override fun security(): SecurityInfo = securityFromTls("")

    override fun isEndpoint(): Boolean = true

    override fun supportsCredentialStrip(): Boolean = true

    override fun stripCredentials() {
        username = ""
        password = ""
        val kept = ArrayList<String>()
        for (i in 0 until headers.size - 1 step 2) {
            if (isAuthorization(headers[i])) continue
            kept.add(headers[i])
            kept.add(headers[i + 1])
        }
        headers = kept
    }

    companion object {
        /** A masque:// link is the generic client's when its headers carry Basic sign-in; every other one is WARP's. */
        @JvmStatic
        fun isGenericLink(link: String): Boolean = basicSignInHeaders(LinkParser.parse(link).query) != null
    }
}
