package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.Tls
import io.nekohasekai.sagernet.outbound.json.JsonObject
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
import io.nekohasekai.sagernet.validation.readChecked
import io.nekohasekai.sagernet.validation.vtr

/** The Checks of anyTLS.h. */
object AnyTlsChecks {
    /** AnyTlsClientMetadata: the client sends its settings as key=value lines. */
    @JvmStatic
    fun anyTlsClientMetadata(text: String): String {
        if (!text.contains('\n') && !text.contains('\r')) return ""
        return vtr(R.string.validation_wg_signature_line_break)
    }
}

/** anyTLS (include/configs/outbounds/anyTLS.h, src/configs/outbounds/anyTLS.cpp). */
class AnyTls : Outbound("anytls") {
    @JvmField var password: String = ""
    @JvmField var idle_session_check_interval: String = DEFAULT_DURATION
    @JvmField var idle_session_timeout: String = DEFAULT_DURATION
    @JvmField var min_idle_session: Int = 5
    @JvmField var client_metadata: String = ""
    @JvmField var tls: Tls = Tls()

    override fun hasTls(): Boolean = true
    override fun mustTls(): Boolean = true
    override fun getTls(): Tls = tls

    /** anyTLS::ParseFromLink: malformed durations, counts and metadata are dropped. */
    override fun parseFromLink(link: String): Boolean {
        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        val q = url.query
        super.parseFromLink(url)
        dropFastOpen()
        password = url.userName
        if (serverPort == 0) serverPort = 443
        fun linkDuration(key: String, current: String): String {
            var value = queryValue(q, key)?.let { QtStrings.trimmed(it) } ?: return current
            // Sub-Store copies Clash's whole seconds without a unit.
            if ((Validation.toInt(value) ?: -1L) >= 0L) value += "s"
            return if (acceptOptional(key, Validation.duration(value), value)) value.ifEmpty { DEFAULT_DURATION } else current
        }
        idle_session_check_interval = linkDuration("idle_session_check_interval", idle_session_check_interval)
        idle_session_timeout = linkDuration("idle_session_timeout", idle_session_timeout)
        queryValue(q, "min_idle_session")?.let { raw ->
            val value = QtStrings.trimmed(raw)
            if (acceptOptional("min_idle_session", Validation.int(value, 0, Int.MAX_VALUE.toLong()), value)) {
                min_idle_session = QtStrings.toInt(value)
            }
        }
        queryValue(q, "client_metadata")?.let { client_metadata = importMetadata("client_metadata", it, client_metadata) }
        tls.parseFromLink(url)
        tls.enabled = true
        return true
    }

    /** anyTLS::ParseFromClash: the Clash intervals are seconds; mihomo can wrap the TLS layer, and such a server takes nothing else. */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "anytls") return false
        val wrapper = listOf("shadow-tls-opts", "restls-opts", "jls-opts").firstOrNull { proxy.tlsWrapper(it) }
        if (wrapper != null) {
            ParseDiag.error(wrapper, vtr(R.string.validation_anytls_tls_wrapper))
            return false
        }
        baseParseFromClash(proxy)
        password = proxy.string("password")
        val checkInterval = proxy.int("idle-session-check-interval")
        if (checkInterval > 0) idle_session_check_interval = "${checkInterval}s"
        val timeout = proxy.int("idle-session-timeout")
        if (timeout > 0) idle_session_timeout = "${timeout}s"
        val minIdle = proxy.int("min-idle-session")
        if (minIdle > 0) min_idle_session = minIdle
        client_metadata = importMetadata("client-metadata", proxy.string("client-metadata"), client_metadata)
        tls.parseFromClash(proxy)
        tls.enabled = true
        return true
    }

    /** anyTLS::ParseFromJson: stored values load as they are; only an import drops a malformed duration or tcp_fast_open. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "anytls") return false
        super.parseFromJson(obj)
        if (obj.contains("password")) password = obj.string("password")
        fun duration(key: String, current: String) = readChecked(obj, key, current) { Validation.duration(it) }.ifEmpty { DEFAULT_DURATION }
        idle_session_check_interval = duration("idle_session_check_interval", idle_session_check_interval)
        idle_session_timeout = duration("idle_session_timeout", idle_session_timeout)
        if (obj.contains("min_idle_session")) min_idle_session = maxOf(0, obj.int("min_idle_session"))
        client_metadata = readChecked(obj, "client_metadata", client_metadata, rule = AnyTlsChecks::anyTlsClientMetadata)
        if (obj.contains("tls")) tls.parseFromJson(obj.obj("tls"))
        if (ParseDiag.active()) dropFastOpen()
        return true
    }

    /** anyTlsDropFastOpen. */
    private fun dropFastOpen() {
        dial.tcp_fast_open = false
    }

    /** anyTLS.cpp:56-75. */
    override fun exportToLink(): String {
        val url = LinkBuilder("anytls")
        // a password missing from the link or JSON is a null QString on the desktop, which adds no user-info
        if (password.isNotEmpty()) url.setUserName(password)
        url.host = server
        url.port = serverPort
        if (name.isNotEmpty()) url.fragment = name
        if (idle_session_check_interval.isNotEmpty()) url.addQueryItem("idle_session_check_interval", idle_session_check_interval)
        if (idle_session_timeout.isNotEmpty()) url.addQueryItem("idle_session_timeout", idle_session_timeout)
        // 0 is written too: a missing key reads back as the app default of 5, not the core's 0.
        if (min_idle_session >= 0) url.addQueryItem("min_idle_session", min_idle_session.toString())
        if (client_metadata.isNotEmpty()) url.addQueryItem("client_metadata", client_metadata)
        url.addQueryItems(tls.exportToLink())
        url.addQueryItems(baseLinkQuery())
        return url.build()
    }

    /** anyTLS.cpp:77-88: `tls` is always written. */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "anytls"
        obj.merge(baseExportToJson())
        if (password.isNotEmpty()) obj["password"] = password
        // Unset ones are written as the core takes them; a missing key loads as the app's own default.
        obj["idle_session_check_interval"] = idle_session_check_interval.ifEmpty { DEFAULT_DURATION }
        obj["idle_session_timeout"] = idle_session_timeout.ifEmpty { DEFAULT_DURATION }
        obj["min_idle_session"] = maxOf(0, min_idle_session)
        if (client_metadata.isNotEmpty()) obj["client_metadata"] = client_metadata
        obj["tls"] = tls.exportToJson()
        return obj
    }

    /** anyTLS::Build. */
    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "anytls"
        obj.merge(baseBuild(ctx))
        // The core refuses to start an AnyTLS outbound with tcp_fast_open.
        obj.remove("tcp_fast_open")
        if (password.isNotEmpty()) obj["password"] = password
        if (idle_session_check_interval.isNotEmpty()) obj["idle_session_check_interval"] = idle_session_check_interval
        if (idle_session_timeout.isNotEmpty()) obj["idle_session_timeout"] = idle_session_timeout
        if (min_idle_session > 0) obj["min_idle_session"] = min_idle_session
        if (client_metadata.isNotEmpty()) obj["client_metadata"] = client_metadata
        obj["tls"] = tls.build(ctx)
        return BuildResult(obj)
    }

    /** anyTLS.cpp:103-106. */
    override fun displayType(): String = "AnyTLS"

    /** anyTLS::Validate. */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Error, "password", Validation.required(password))
        issues.addIssue(Severity.Error, "idle_session_check_interval", Validation.duration(idle_session_check_interval), idle_session_check_interval)
        issues.addIssue(Severity.Error, "idle_session_timeout", Validation.duration(idle_session_timeout), idle_session_timeout)
        issues.addIssue(Severity.Error, "client_metadata", AnyTlsChecks.anyTlsClientMetadata(client_metadata))
    }

    private companion object {
        /** What the core also takes for a duration that is left out. */
        const val DEFAULT_DURATION = "30s"

        /** anyTlsImportMetadata: the trimmed value unless it holds a line break, else [current] (reported). */
        fun importMetadata(key: String, raw: String, current: String): String {
            val value = QtStrings.trimmed(raw)
            return if (acceptOptional(key, AnyTlsChecks.anyTlsClientMetadata(value), value)) value else current
        }

        /** anyTlsQueryValue: Sub-Store writes Clash keys with some or all of their '-' turned into '_'. */
        fun queryValue(query: LinkQuery, key: String): String? {
            for ((name, value) in query.items) {
                if (LinkCodec.decodeComponent(name).replace('-', '_') == key) return LinkCodec.decodeComponent(value)
            }
            return null
        }
    }
}
