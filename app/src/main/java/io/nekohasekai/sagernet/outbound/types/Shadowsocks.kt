package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.SecurityLevel
import io.nekohasekai.sagernet.outbound.common.Multiplex
import io.nekohasekai.sagernet.outbound.common.OUTBOUND_NETWORKS
import io.nekohasekai.sagernet.outbound.common.importOutboundNetwork
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.outbound.link.LinkBuilder
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.link.LinkQuery
import io.nekohasekai.sagernet.outbound.link.ParsedLink
import io.nekohasekai.sagernet.outbound.link.XrayOnlyLinkLayer
import io.nekohasekai.sagernet.outbound.link.readLinkUdpOverTcp
import io.nekohasekai.sagernet.outbound.link.reportXrayOnlyLinkKeys
import io.nekohasekai.sagernet.validation.Empty
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.vtr

/** shadowsocksMethods (shadowsocks.h). */
val shadowsocksMethods = listOf(
    "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305", "none", "aes-128-gcm",
    "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305", "aes-128-ctr", "aes-192-ctr",
    "aes-256-ctr", "aes-128-cfb", "aes-192-cfb", "aes-256-cfb", "rc4-md5", "chacha20-ietf", "xchacha20",
)

/** shadowsocksPlugins (shadowsocks.h): the SIP003 plugins the core registers. */
val shadowsocksPlugins = listOf("", "obfs-local", "v2ray-plugin")

/** Share links use either base64 alphabet. */
private fun shadowsocksDecodeBase64(text: String): String =
    Base64Strict.decodeToString(text, urlSafe = true).ifEmpty { Base64Strict.decodeToString(text) }

/** The core matches method names exactly; links and subscriptions often upper-case them, and mihomo drops "-ietf". */
private fun shadowsocksMethodName(method: String): String = when (val name = QtStrings.trimmed(method).lowercase()) {
    "chacha20-poly1305" -> "chacha20-ietf-poly1305"
    "xchacha20-poly1305" -> "xchacha20-ietf-poly1305"
    else -> name
}

/** ShadowsocksPluginName: the plugin's name as the core registers it; simple-obfs and Clash's obfs are obfs-local, xray-plugin is v2ray-plugin. */
private fun shadowsocksPluginName(plugin: String): String = when (val name = QtStrings.trimmed(plugin)) {
    "simple-obfs", "obfs" -> "obfs-local"
    "xray-plugin" -> "v2ray-plugin"
    else -> name
}

private fun shadowsocksShadowTlsSteps(): String = vtr(R.string.validation_ss_shadow_tls_steps)

/** 3x-ui writes Xray's stream settings into ss:// links; the core's Shadowsocks has only SIP003 plugins. */
private fun shadowsocksPlainStream(query: LinkQuery): Boolean {
    fun value(key: String) = QtStrings.trimmed(query.valueFully(key)).lowercase()
    fun refuse(field: String, text: String): Boolean {
        ParseDiag.error(field, vtr(R.string.validation_ss_xray_stream), text)
        return false
    }
    value("type").let { if (it.isNotEmpty() && it != "tcp" && it != "raw") return refuse("type", it) }
    value("headerType").let { if (it == "http") return refuse("headerType", it) }
    value("security").let { if (it.isNotEmpty() && it != "none") return refuse("security", it) }
    return true
}

/** udp_over_tcp (sing-box's SOCKS and Shadowsocks) as a bool or {enabled, version}: the enabled flag and 1 or 2, 0 for the core's default. */
internal fun importUdpOverTcp(value: Any?, enabled: Boolean, version: Int): Pair<Boolean, Int> {
    if (value is Boolean) return value to version
    if (value !is JsonObject) return enabled to version
    var parsed = value.int("version")
    if (parsed < 0 || parsed > 2) {
        ParseDiag.warn("udp_over_tcp.version", vtr(R.string.validation_uot_version_reset), parsed.toString())
        parsed = 0
    }
    return value.bool("enabled") to parsed
}

/** The udp_over_tcp value both exportToJson's: the object only when a version is set. */
internal fun exportUdpOverTcp(enabled: Boolean, version: Int): Any? = when {
    version != 0 -> JsonObject().also {
        it["enabled"] = enabled
        it["version"] = version
    }
    enabled -> true
    else -> null
}

/** The udp_over_tcp value both builds write. */
internal fun buildUdpOverTcp(version: Int): Any = if (version != 0) {
    JsonObject().also {
        it["enabled"] = true
        it["version"] = version
    }
} else {
    true
}

/** shadowsocks-android's legacy pattern: the method ends at the first ':' and the password at the last '@', unescaped. */
private val LEGACY_PATTERN = Regex("(.+?):(.*)@(.+?):(\\d+)", RegexOption.DOT_MATCHES_ALL)

/** A value for the plugin argument parser: its separators and the backslash itself are escaped. */
private fun shadowsocksPluginValue(value: String): String {
    val out = StringBuilder()
    for (c in value) {
        if (c == '\\' || c == ';' || c == '=') out.append('\\')
        out.append(c)
    }
    return out.toString()
}

/** mihomo's Host for both Clash plugins when the entry sets none; the core would send cloudfront.com or none. */
private fun clashPluginHost(host: String): String = host.ifEmpty { "bing.com" }

/** The Checks of shadowsocks.h. */
object ShadowsocksChecks {

    /** sing-box transport/sip003/args.go ParsePluginOptions: ';'-separated key[=value], backslash escapes, first value wins. */
    internal fun pluginArgs(opts: String, args: MutableMap<String, String>): String {
        val n = opts.length
        var i = 0
        fun read(terms: String, out: StringBuilder): Boolean {
            while (i < n && opts[i] !in terms) {
                if (opts[i] == '\\' && ++i == n) return false
                out.append(opts[i])
                i++
            }
            return true
        }

        fun dangling() = vtr(R.string.validation_ss_plugin_opts_dangling)
        while (i < n) {
            val key = StringBuilder()
            var value = "1"
            if (!read("=;", key)) return dangling()
            if (key.isEmpty()) return vtr(R.string.validation_ss_plugin_opts_name)
            if (i < n && opts[i] == '=') {
                i++
                val out = StringBuilder()
                if (!read(";", out)) return dangling()
                value = out.toString()
            }
            i++
            if (!args.containsKey(key.toString())) args[key.toString()] = value
        }
        return ""
    }

    /** strconv.Atoi: one optional + or - sign, then decimal digits, no spaces. */
    private fun atoi(text: String): Boolean {
        val plus = text.startsWith('+')
        val rest = if (plus) text.substring(1) else text
        return rest == QtStrings.trimmed(rest) && !(plus && rest.startsWith('-')) && Validation.toInt(rest) != null
    }

    private fun keyMessage(key: String, bytes: Int): String {
        // The core decodes the key as written, so a space anywhere breaks it.
        if (key.any { QtStrings.isSpace(it) }) return vtr(R.string.validation_no_spaces)
        return Validation.base64Key(key, bytes)
    }

    /** 2022 methods take ':'-separated base64 keys of the cipher's size; every other method but none needs a password. */
    @JvmStatic
    fun shadowsocksPassword(method: String, password: String): String {
        if (method == "none") return ""
        val aes128 = method == "2022-blake3-aes-128-gcm"
        val chacha = method == "2022-blake3-chacha20-poly1305"
        if (!aes128 && !chacha && method != "2022-blake3-aes-256-gcm") return if (password.isEmpty()) Validation.required(password) else ""
        val keys = password.split(':')
        if (chacha && keys.size > 1) return vtr(R.string.validation_ss_chacha_single_key)
        for ((i, key) in keys.withIndex()) {
            val message = keyMessage(key, if (aes128) 16 else 32)
            if (message.isEmpty()) continue
            if (keys.size == 1) return message
            return vtr(R.string.validation_item, (i + 1).toString(), message)
        }
        return ""
    }

    /** plugin_opts as the core's SIP003 parser reads them, plus the modes obfs-local and v2ray-plugin accept. */
    @JvmStatic
    fun shadowsocksPluginOpts(plugin: String, opts: String): String {
        if (plugin.isEmpty()) return ""
        val args = HashMap<String, String>()
        pluginArgs(opts, args).let { if (it.isNotEmpty()) return it }
        if (plugin == "obfs-local") {
            val mode = args["obfs"] ?: "http"
            if (mode != "http" && mode != "tls") return vtr(R.string.validation_ss_obfs_mode, mode)
        } else if (plugin == "v2ray-plugin") {
            val mode = args["mode"] ?: "websocket"
            if (mode != "websocket" && mode != "quic") return vtr(R.string.validation_ss_v2ray_mode, mode)
            val mux = args["mux"]
            if (mode == "websocket" && mux != null && !atoi(mux)) return vtr(R.string.validation_ss_v2ray_mux)
        }
        return ""
    }
}

/** shadowsocks (include/configs/outbounds/shadowsocks.h, src/configs/outbounds/shadowsocks.cpp). */
class Shadowsocks : Outbound("shadowsocks") {
    @JvmField var method: String = ""
    @JvmField var password: String = ""
    @JvmField var plugin: String = ""
    @JvmField var plugin_opts: String = ""
    @JvmField var uot: Boolean = false

    /** 1 or 2; 0 is the core's default, 2. */
    @JvmField var uot_version: Int = 0

    /** tcp or udp restricts the outbound to that network; empty carries both. */
    @JvmField var network: String = ""
    @JvmField var multiplex: Multiplex = Multiplex()

    override fun hasMux(): Boolean = true
    override fun getMux(): Multiplex = multiplex

    // Validate warns instead: as the last hop behind ShadowTLS, the core never dials this address.
    override fun serverAddressOptional(): Boolean = true
    override fun serverPortOptional(): Boolean = true

    /** shadowsocks::ParseFromLink (shadowsocks.cpp): method and password are left to [validate]. */
    override fun parseFromLink(link: String): Boolean {
        val url: ParsedLink
        var legacyUserInfo: Pair<String, String>? = null
        val withoutFragment = QtStrings.substrBefore(link, "#")
        if (QtStrings.substrBefore(withoutFragment, "?").contains("@")) {
            url = LinkParser.parse(link)
        } else {
            // v2rayN format: the whole URL after the scheme is base64; Shadowrocket appends ?query to it, others /?query.
            var body = QtStrings.substrAfter(withoutFragment, "://")
            var linkQuery = ""
            val mark = body.indexOf('?')
            if (mark >= 0) {
                linkQuery = body.substring(mark + 1)
                body = body.substring(0, mark).removeSuffix("/")
            }
            var linkN = shadowsocksDecodeBase64(body)
            if (linkN.isEmpty()) {
                ParseDiag.error("userinfo", vtr(R.string.validation_ss_link_format))
                return false
            }
            LEGACY_PATTERN.matchEntire(linkN)?.let { match ->
                legacyUserInfo = match.groupValues[1] to match.groupValues[2]
                var host = match.groupValues[3]
                if (host.contains(':') && !host.startsWith('[')) host = "[$host]"
                linkN = host + ":" + match.groupValues[4]
            }
            if (linkQuery.isNotEmpty()) linkN += (if (linkN.contains('?')) "&" else "?") + linkQuery
            if (link.contains("#")) linkN += "#" + QtStrings.substrAfter(link, "#")
            url = LinkParser.parse("https://$linkN")
        }
        if (!url.isValid) return false
        val q = url.query
        // Shadowrocket's ShadowTLS parameters for this server.
        if (q.has("shadow-tls")) {
            ParseDiag.error("shadow-tls", shadowsocksShadowTlsSteps())
            return false
        }
        // the desktop re-parses url.toString(), which round-trips to the same components
        super.parseFromLink(url)

        // a percent-encoded "method%3Apassword" (SIP002 plain form) is split after decoding; base64 never holds a ':'
        val (linkMethod, linkPassword) = legacyUserInfo ?: url.userInfoPair()
        if (legacyUserInfo == null && linkPassword.isEmpty()) {
            // traditional format: "method:password" base64 in the username
            val methodPassword = shadowsocksDecodeBase64(url.userName)
            if (methodPassword.isEmpty()) {
                ParseDiag.error("userinfo", vtr(R.string.validation_ss_userinfo_base64))
                return false
            }
            // without the colon the decoded text may be the bare password, which validate would echo as the method
            if (!methodPassword.contains(':')) {
                ParseDiag.error("userinfo", vtr(R.string.validation_ss_userinfo_format))
                return false
            }
            method = QtStrings.substrBefore(methodPassword, ":")
            password = QtStrings.substrAfter(methodPassword, ":")
        } else {
            method = linkMethod
            password = linkPassword
        }
        method = shadowsocksMethodName(method)

        readPlugin(q.valueFully("plugin"))
        if (q.has("plugin-opts")) plugin_opts = QtStrings.trimmed(q.valueFully("plugin-opts"))
        if (plugin.isEmpty() && !shadowsocksPlainStream(q)) return false
        val tcpKeys = reportXrayOnlyLinkKeys(q, XrayOnlyLinkLayer.Tcp)
        var usable = tcpKeys.usable
        // Xray masks the UDP relay's packets as well.
        if (tcpKeys.finalmask.contains("udp")) usable = reportXrayOnlyLinkKeys(q, XrayOnlyLinkLayer.Udp, listOf("vcn")).usable && usable
        if (!usable) return false
        uot = readLinkUdpOverTcp(q, uot)
        // the desktop hands the original text to the multiplex parser (not a valid URL in the v2rayN form)
        multiplex.parseFromLink(LinkParser.parse(link))

        return server.isNotEmpty()
    }

    /** shadowsocksReadPlugin (shadowsocks.cpp): SIP003 clients also write "name;options" in place of the two values. */
    fun readPlugin(text: String) {
        plugin = shadowsocksPluginName(QtStrings.substrBefore(text, ";"))
        if (text.contains(';')) plugin_opts = QtStrings.trimmed(QtStrings.substrAfter(text, ";"))
    }

    /** Without a host v2ray-plugin checks the certificate against the address it dials; this names [host], or without TLS [dialed] with the port. */
    fun namePluginHost(host: String, dialed: String) {
        val args = HashMap<String, String>()
        if (plugin != "v2ray-plugin" || ShadowsocksChecks.pluginArgs(plugin_opts, args).isNotEmpty()) return
        val tls = "tls" in args
        // Without TLS a missing option stands for cloudfront.com, an empty one for the address.
        if (args["host"]?.isEmpty() ?: tls) plugin_opts = "host=${shadowsocksPluginValue(if (tls) host else dialed)};$plugin_opts"
    }

    /** shadowsocks::ParseFromClash (shadowsocks.cpp): the v2ray-plugin and obfs option blocks become SIP003 option strings. */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "ss") return false
        baseParseFromClash(proxy)
        method = shadowsocksMethodName(proxy.string("cipher"))
        password = proxy.string("password")
        if (proxy.tcpOnly) network = "tcp"
        var usable = true
        fun refuse(field: String, message: String, value: String = "") {
            ParseDiag.error(field, message, value)
            usable = false
        }
        uot = proxy.bool("udp-over-tcp")
        if (uot) {
            // mihomo reads 0 as the legacy version 1; the core's default is 2.
            val version = proxy.int("udp-over-tcp-version")
            if (version in 0..2) uot_version = if (version == 2) 2 else 1
            else refuse("udp-over-tcp-version", vtr(R.string.validation_ss_clash_uot_version), version.toString())
        }
        val clashPlugin = proxy.string("plugin")
        if (clashPlugin == "shadow-tls") {
            refuse("plugin", shadowsocksShadowTlsSteps(), clashPlugin)
        } else if (clashPlugin.isNotEmpty()) {
            val opts = proxy.obj("plugin-opts")
            if (clashPlugin != "v2ray-plugin" && clashPlugin != "obfs") {
                refuse("plugin", vtr(R.string.validation_ss_clash_plugin), clashPlugin)
            } else if (clashPlugin == "v2ray-plugin") {
                plugin = "v2ray-plugin"
                // mihomo's HTTP upgrade has no WebSocket framing; the core's plugin speaks only WebSocket and QUIC.
                if (opts.bool("v2ray-http-upgrade")) {
                    refuse("plugin-opts.v2ray-http-upgrade", vtr(R.string.validation_ss_v2ray_http_upgrade))
                }
                // mihomo sends a Host header in place of host, and uses it as the TLS server name too.
                var host = clashPluginHost(opts.string("host"))
                val droppedHeaders = ArrayList<String>()
                for ((key, value) in opts.stringMap("headers")) {
                    if (!key.equals("Host", ignoreCase = true)) droppedHeaders.add(key)
                    else if (value.isNotEmpty()) host = value
                }
                if (droppedHeaders.isNotEmpty()) {
                    ParseDiag.warn("plugin-opts.headers", vtr(R.string.validation_ss_v2ray_headers), droppedHeaders.joinToString(", "))
                }
                // mihomo reads these only with tls.
                if (opts.bool("tls")) {
                    if (opts.string("certificate").isNotEmpty() || opts.string("private-key").isNotEmpty()) {
                        refuse("plugin-opts.certificate", vtr(R.string.validation_ss_v2ray_client_cert))
                    }
                    if (opts.present("ech-opts") && opts.obj("ech-opts").bool("enable")) {
                        refuse("plugin-opts.ech-opts", vtr(R.string.validation_ss_v2ray_ech))
                    }
                    if (opts.string("fingerprint").isNotEmpty()) {
                        ParseDiag.warn("plugin-opts.fingerprint", vtr(R.string.validation_ss_v2ray_fingerprint))
                    } else if (opts.bool("skip-cert-verify")) {
                        ParseDiag.warn("plugin-opts.skip-cert-verify", vtr(R.string.validation_ss_v2ray_insecure))
                    }
                    val nameCertVerify = opts.string("name-cert-verify")
                    if (nameCertVerify.isNotEmpty()) {
                        ParseDiag.warn("plugin-opts.name-cert-verify", vtr(R.string.validation_ss_v2ray_name_cert_verify), nameCertVerify)
                    }
                }
                val items = ArrayList<String>()
                if (opts.bool("tls")) items.add("tls")
                items.add("host=" + shadowsocksPluginValue(host))
                opts.string("path").takeIf { it.isNotEmpty() }?.let { items.add("path=" + shadowsocksPluginValue(it)) }
                opts.string("mode").takeIf { it.isNotEmpty() }?.let { items.add("mode=" + shadowsocksPluginValue(it)) }
                // mihomo's mux defaults to on, as the core's does
                if (opts.present("mux")) items.add(if (opts.bool("mux")) "mux" else "mux=0")
                plugin_opts = QtStrings.trimmed(items.joinToString(";"))
            } else {
                plugin = "obfs-local"
                val items = ArrayList<String>()
                opts.string("mode").takeIf { it.isNotEmpty() }?.let { items.add("obfs=" + shadowsocksPluginValue(it)) }
                items.add("obfs-host=" + shadowsocksPluginValue(clashPluginHost(opts.string("host"))))
                plugin_opts = QtStrings.trimmed(items.joinToString(";"))
            }
        }
        multiplex.parseFromClash(proxy)
        // mihomo carries UDP inside the mux unless only-tcp is set, while the core would drop the mux for UDP over TCP.
        val smux = proxy.obj("smux")
        if (uot && smux.bool("enabled") && !smux.bool("only-tcp")) {
            uot = false
            uot_version = 0
        }
        return usable
    }

    /** shadowsocks::ParseFromJson (shadowsocks.cpp). */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "shadowsocks") return false
        super.parseFromJson(obj)
        if (obj.contains("method")) method = shadowsocksMethodName(obj.string("method"))
        if (obj.contains("password")) password = obj.string("password")
        if (obj.contains("plugin_opts")) plugin_opts = QtStrings.trimmed(obj.string("plugin_opts"))
        if (obj.contains("plugin")) readPlugin(obj.string("plugin"))
        if (obj.contains("udp_over_tcp")) {
            val (enabled, uotVersion) = importUdpOverTcp(obj["udp_over_tcp"], uot, uot_version)
            uot = enabled
            uot_version = uotVersion
        }
        if (obj.contains("network")) network = importOutboundNetwork(obj["network"])
        if (obj.contains("multiplex")) multiplex.parseFromJson(obj.obj("multiplex"))
        return true
    }

    /** shadowsocks::ParseFromSIP008 (shadowsocks.cpp): one entry of a SIP008 subscription document. */
    fun parseFromSip008(obj: JsonObject): Boolean {
        if (obj.isEmpty()) return false
        super.parseFromJson(obj)
        if (obj.contains("remarks")) name = obj.string("remarks")
        if (obj.contains("method")) method = shadowsocksMethodName(obj.string("method"))
        if (obj.contains("password")) password = obj.string("password")
        if (obj.contains("plugin_opts")) plugin_opts = QtStrings.trimmed(obj.string("plugin_opts"))
        if (obj.contains("plugin")) readPlugin(obj.string("plugin"))
        if (obj.contains("uot")) {
            val (enabled, uotVersion) = importUdpOverTcp(obj["uot"], uot, uot_version)
            uot = enabled
            uot_version = uotVersion
        }
        if (obj.contains("multiplex")) multiplex.parseFromJson(obj.obj("multiplex"))
        return server.isNotEmpty()
    }

    /** shadowsocks::ExportToLink (shadowsocks.cpp). */
    override fun exportToLink(): String {
        val url = LinkBuilder("ss")
        if (method.startsWith("2022-")) {
            url.setUserName(method)
            if (password.isNotEmpty()) url.setPassword(password)
        } else {
            // legacy SIP002 user-info: base64url WITH padding
            url.setUserName(Base64Strict.encode("$method:$password", urlSafe = true, padding = true))
        }
        url.host = server
        url.port = serverPort
        if (name.isNotEmpty()) url.fragment = name
        if (plugin.isNotEmpty()) {
            var pluginString = plugin
            if (plugin_opts.isNotEmpty()) pluginString += ";$plugin_opts"
            url.addQueryItemPercentEncoded("plugin", LinkCodec.percentEncodeAll(pluginString))
        }
        if (uot) url.addQueryItem("uot", "1")
        url.addQueryItems(multiplex.exportToLink())
        url.addQueryItems(baseLinkQuery())
        return url.build()
    }

    /** shadowsocks::ExportToJson (shadowsocks.cpp). */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "shadowsocks"
        obj.merge(baseExportToJson())
        if (method.isNotEmpty()) obj["method"] = method
        if (password.isNotEmpty()) obj["password"] = password
        if (plugin.isNotEmpty()) obj["plugin"] = plugin
        if (plugin_opts.isNotEmpty()) obj["plugin_opts"] = plugin_opts
        exportUdpOverTcp(uot, uot_version)?.let { obj["udp_over_tcp"] = it }
        if (network.isNotEmpty()) obj["network"] = network
        val muxObj = multiplex.exportToJson()
        if (muxObj.isNotEmpty()) obj["multiplex"] = muxObj
        return obj
    }

    /** shadowsocks::Build (shadowsocks.cpp). */
    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "shadowsocks"
        obj.merge(baseBuild(ctx))
        if (method.isNotEmpty()) obj["method"] = method
        if (password.isNotEmpty()) obj["password"] = password
        if (plugin.isNotEmpty()) obj["plugin"] = plugin
        if (plugin_opts.isNotEmpty()) obj["plugin_opts"] = plugin_opts
        if (uot) obj["udp_over_tcp"] = buildUdpOverTcp(uot_version)
        if (network.isNotEmpty()) obj["network"] = network
        val muxObj = multiplex.build(ctx)
        if (muxObj.isNotEmpty()) obj["multiplex"] = muxObj
        return BuildResult(obj)
    }

    /** shadowsocks::DisplayType (shadowsocks.cpp). */
    override fun displayType(): String = "Shadowsocks"

    /** shadowsocks::Validate (shadowsocks.cpp). */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        val noServer = QtStrings.trimmed(server).isEmpty()
        if (noServer || serverPort == 0) {
            issues.addIssue(Severity.Warning, if (noServer) "server" else "server_port", vtr(R.string.validation_ss_last_hop))
        }
        val methodMessage = Validation.oneOf(method, shadowsocksMethods, Empty.Required)
        if (methodMessage.isNotEmpty()) {
            issues.addIssue(Severity.Error, "method", methodMessage, method)
        } else {
            issues.addIssue(Severity.Error, "password", ShadowsocksChecks.shadowsocksPassword(method, password))
        }
        val pluginMessage = Validation.oneOf(plugin, shadowsocksPlugins)
        if (plugin == "shadow-tls") {
            issues.addIssue(Severity.Error, "plugin", shadowsocksShadowTlsSteps(), plugin)
        } else if (pluginMessage.isNotEmpty()) {
            issues.addIssue(Severity.Error, "plugin", pluginMessage, plugin)
        } else {
            issues.addIssue(Severity.Error, "plugin_opts", ShadowsocksChecks.shadowsocksPluginOpts(plugin, plugin_opts), plugin_opts)
        }
        issues.addIssue(Severity.Error, "network", Validation.oneOf(network, OUTBOUND_NETWORKS), network)
        if (uot && !multiplex.unspecified && multiplex.enabled) {
            issues.addIssue(Severity.Warning, "multiplex", vtr(R.string.validation_uot_multiplex))
        }
    }

    /** shadowsocks::GetSecurity (shadowsocks.cpp). */
    override fun security(): SecurityInfo {
        if (method.isEmpty() || method == "none") return SecurityInfo("Raw", "", SecurityLevel.None)
        if (method in STREAM_CIPHERS) return SecurityInfo("Weak Cipher", "", SecurityLevel.Weak)
        return SecurityInfo("Encrypted", "", SecurityLevel.Secure)
    }

    companion object {
        // pre-AEAD stream ciphers: no integrity, trivially detectable
        private val STREAM_CIPHERS = setOf(
            "aes-128-ctr", "aes-192-ctr", "aes-256-ctr", "aes-128-cfb", "aes-192-cfb", "aes-256-cfb",
            "rc4-md5", "chacha20-ietf", "xchacha20",
        )
    }
}
