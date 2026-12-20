package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.Tls
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.outbound.link.LinkBuilder
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.acceptOptional
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.vtr

/** The Checks of http.h. */
object HttpChecks {
    @JvmField
    val VERSIONS: List<String> = listOf("0", "1", "2", "3")

    /** The core sends Proxy-Authorization only when a user name is set. */
    @JvmStatic
    fun httpAuth(username: String, password: String): String {
        if (password.isEmpty() || username.isNotEmpty()) return ""
        return vtr(R.string.validation_socks_username_missing)
    }

    /** HTTP/3 and HTTP/2 without fallback need TLS, and only HTTP/1.1 sends a path or a Host header. */
    @JvmStatic
    fun httpVersion(version: Int, fallback: Boolean, tls: Boolean, path: String, headers: List<String>): String {
        if (version == 3 && !tls) return vtr(R.string.validation_http_version_tls)
        if (version == 2 && !fallback && !tls) return vtr(R.string.validation_http2_version_tls)
        val host = headers.filterIndexed { i, _ -> i % 2 == 0 }.any { it.equals("host", ignoreCase = true) }
        if ((version == 2 || version == 3) && (path.isNotEmpty() || host)) return vtr(R.string.validation_http_version_path)
        return ""
    }

    /** A duration the core refuses, when not zero, for HTTP/1.1 (option/http.go unmarshalVersionOptions); MASQUE IP shares it. */
    @JvmStatic
    fun connectionRotationInterval(text: String, version: Int): String {
        val message = Validation.duration(text)
        if (message.isNotEmpty() || version != 1 || (Validation.parseDurationNs(text) ?: 0L) == 0L) return message
        return vtr(R.string.validation_http_rotation_version)
    }
}

/** http (include/configs/outbounds/http.h, src/configs/outbounds/http.cpp). */
class Http : Outbound("http") {
    @JvmField var username: String = ""
    @JvmField var password: String = ""
    @JvmField var path: String = ""
    @JvmField var headers: MutableList<String> = ArrayList()
    /** 0 = HTTP/2 over TLS falling back to HTTP/1.1 (HTTP/1.1 with a path or Host header), 1, 2 or 3. */
    @JvmField var version: Int = 0
    @JvmField var disable_version_fallback: Boolean = false
    @JvmField var connection_rotation_interval: String = ""
    @JvmField var tls: Tls = Tls()

    override fun hasTls(): Boolean = true
    override fun getTls(): Tls = tls

    /** http::ParseFromLink (http.cpp). */
    override fun parseFromLink(link: String): Boolean {
        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        val q = url.query
        super.parseFromLink(url)
        username = url.userName
        password = url.password
        // v2rayN base64s "user:pass" into the username; a plain name like "user" is valid base64 too
        if (password.isEmpty() && username.isNotEmpty()) {
            val decoded = Base64Strict.decodeToString(username)
            if (decoded.contains(':')) {
                username = QtStrings.substrBefore(decoded, ":")
                password = QtStrings.substrAfter(decoded, ":")
            }
        }
        // some providers set only the password (http://:token@host); the username must equal it
        if (username.isEmpty() && password.isNotEmpty()) username = password
        if (q.has("path")) path = q.valueFully("path")
        val rawHeaders = q.value("headers")
        if (rawHeaders.isNotEmpty()) {
            // A comma inside a name or value stays escaped in the PrettyDecoded value, so items decode after the split.
            headers = QtStrings.split(rawHeaders, ",").mapTo(ArrayList()) { LinkCodec.decodeFully(it) }
            if (headers.size % 2 != 0) {
                ParseDiag.warn("headers", vtr(R.string.validation_http_headers_unpaired))
                headers = ArrayList()
            }
        }
        if (url.scheme == "https" || q.valueFully("security") == "tls") {
            tls.parseFromLink(url)
            tls.enabled = true
        }
        if (serverPort == 0) serverPort = if (tls.enabled) 443 else 80
        return true
    }

    /** http::ParseFromClash (http.cpp). */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "http") return false
        baseParseFromClash(proxy)
        username = proxy.string("username")
        password = proxy.string("password")
        for ((key, value) in proxy.stringMap("headers")) headers.addAll(listOf(key, value))
        tls.parseFromClash(node, clashTlsOn(proxy))
        return true
    }

    /** http::ParseFromJson (http.cpp). */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "http") return false
        super.parseFromJson(obj)
        if (obj.contains("username")) username = obj.string("username")
        if (obj.contains("password")) password = obj.string("password")
        if (obj.contains("path")) path = obj.string("path")
        if (obj.contains("headers") && obj.isObject("headers")) headers = JsonValues.objectToPairList(obj.obj("headers"))
        if (obj.contains("version")) {
            val value = obj.int("version")
            val text = value.toString()
            if (!ParseDiag.active() || acceptOptional("version", Validation.oneOf(text, HttpChecks.VERSIONS), text)) version = value
        }
        if (obj.contains("disable_version_fallback")) disable_version_fallback = obj.bool("disable_version_fallback")
        if (obj.contains("connection_rotation_interval")) {
            val value = obj.string("connection_rotation_interval").trim()
            val problem = HttpChecks.connectionRotationInterval(value, version)
            if (!ParseDiag.active() || acceptOptional("connection_rotation_interval", problem, value)) connection_rotation_interval = value
        }
        if (obj.contains("tls")) tls.parseFromJson(obj.obj("tls"))
        return true
    }

    /** http::ExportToLink (http.cpp). */
    override fun exportToLink(): String {
        val url = LinkBuilder(if (tls.enabled) "https" else "http")
        url.host = server
        url.port = serverPort
        if (name.isNotEmpty()) url.fragment = name
        if (username.isNotEmpty()) url.setUserName(username)
        if (password.isNotEmpty()) url.setPassword(password)
        if (path.isNotEmpty()) url.addQueryItem("path", path)
        // Bare commas separate the items, so a comma inside one goes out as %2C.
        if (headers.isNotEmpty()) {
            url.addQueryItemPercentEncoded("headers", headers.joinToString(",") { LinkCodec.encodeQueryPart(it).replace(",", "%2C") })
        }
        url.addQueryItems(tls.exportToLink())
        url.addQueryItems(baseLinkQuery())
        return url.build()
    }

    /** http::ExportToJson (http.cpp). */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "http"
        obj.merge(baseExportToJson())
        if (username.isNotEmpty()) obj["username"] = username
        if (password.isNotEmpty()) obj["password"] = password
        if (path.isNotEmpty()) obj["path"] = path
        val headerObj = JsonValues.pairListToObject(headers)
        if (headerObj.isNotEmpty()) obj["headers"] = headerObj
        if (version != 0) obj["version"] = version
        if (disable_version_fallback) obj["disable_version_fallback"] = true
        if (connection_rotation_interval.isNotEmpty()) obj["connection_rotation_interval"] = connection_rotation_interval
        val tlsObj = tls.exportToJson()
        if (tlsObj.isNotEmpty()) obj["tls"] = tlsObj
        return obj
    }

    /** http::Build (http.cpp). */
    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "http"
        obj.merge(baseBuild(ctx))
        if (username.isNotEmpty()) obj["username"] = username
        if (password.isNotEmpty()) obj["password"] = password
        if (path.isNotEmpty()) obj["path"] = path
        val headerObj = JsonValues.pairListToObject(headers)
        if (headerObj.isNotEmpty()) obj["headers"] = headerObj
        if (version != 0) obj["version"] = version
        if (disable_version_fallback) obj["disable_version_fallback"] = true
        // An imported HTTP/1.1 profile may still carry one, which the core would refuse.
        if (version != 1 && connection_rotation_interval.isNotBlank()) obj["connection_rotation_interval"] = connection_rotation_interval.trim()
        val tlsObj = tls.build(ctx)
        // HTTP/3 dials through qtls, which takes neither uTLS nor REALITY.
        if (version == 3) {
            tlsObj.remove("utls")
            tlsObj.remove("reality")
        }
        if (tlsObj.isNotEmpty()) obj["tls"] = tlsObj
        return BuildResult(obj)
    }

    /** http::DisplayType (http.cpp). */
    override fun displayType(): String = "HTTP"

    /** http::Validate (http.cpp). */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Warning, "password", HttpChecks.httpAuth(username, password))
        val versionText = version.toString()
        issues.addIssue(Severity.Error, "version", Validation.oneOf(versionText, HttpChecks.VERSIONS), versionText)
        issues.addIssue(Severity.Error, "version", HttpChecks.httpVersion(version, !disable_version_fallback, tls.enabled, path, headers))
        issues.addIssue(
            Severity.Error, "connection_rotation_interval",
            HttpChecks.connectionRotationInterval(connection_rotation_interval, version), connection_rotation_interval,
        )
    }
}
