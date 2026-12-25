package io.nekohasekai.sagernet.outbound.import

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.OutboundFactory
import io.nekohasekai.sagernet.outbound.Protocols
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.DnsTunnels
import io.nekohasekai.sagernet.outbound.common.TLS_FRAGMENT_SEGMENT
import io.nekohasekai.sagernet.outbound.common.TLS_UNSAFE_FINGERPRINT
import io.nekohasekai.sagernet.outbound.common.setXrayDialerProxy
import io.nekohasekai.sagernet.outbound.common.stripXrayDialerState
import io.nekohasekai.sagernet.outbound.common.xrayDialerProxyTags
import io.nekohasekai.sagernet.outbound.common.xrayDownloadLeg
import io.nekohasekai.sagernet.outbound.common.xrayNetworks
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.JsonWriter
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.types.Custom
import io.nekohasekai.sagernet.outbound.types.MasqueClient
import io.nekohasekai.sagernet.outbound.types.OpenConnect
import io.nekohasekai.sagernet.outbound.types.OpenVpn
import io.nekohasekai.sagernet.outbound.types.Shadowsocks
import io.nekohasekai.sagernet.outbound.types.TrustTunnel
import io.nekohasekai.sagernet.outbound.types.WireGuard
import io.nekohasekai.sagernet.outbound.types.XrayVless
import io.nekohasekai.sagernet.outbound.types.isXrayInfraProtocol
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.vplural
import io.nekohasekai.sagernet.validation.vtr
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * The desktop's subscription / clipboard / file parser (src/configs/sub/SubscriptionParser.cpp with the scanning
 * helpers of include/configs/sub/SubscriptionScan.hpp). [parse] is ParseText: the whole body is base64-decoded
 * when it looks like one blob (standard, then a wrapped standard blob, then the url-safe alphabet), then the
 * document is classified in the desktop's order: JSON (Xray outbounds / configs, sing-box outbounds / endpoints,
 * SIP008), Clash YAML, a WireGuard INI file, an OpenVPN profile, an OpenConnect profile, and finally one item per
 * line (a line opening a bracket yields its balanced JSON block), each of which may itself be base64 or a share
 * link. Every parsed profile goes through stripForeignState and validate: an Error issue refuses it, and every item
 * that was refused or carries issues leaves a [ParseReport].
 */
object ProfileImport {

    /** The profiles produced and one [ParseReport] per item that was refused or carries issues. */
    class Result(@JvmField val outbounds: List<Outbound>, @JvmField val reports: List<ParseReport>) {
        /** The reports as log lines, "source: [error] field: message". */
        val messages: List<String>
            get() = reports.flatMap { report ->
                report.issues.map { issue ->
                    val tag = if (issue.severity == Severity.Error) "[error]" else "[warning]"
                    val text = if (issue.field.isEmpty()) issue.message else issue.field + ": " + issue.message
                    if (report.source.isEmpty()) "$tag $text" else "${report.source}: $tag $text"
                }
            }

        /** The aggregate for the import box; the caller sets the stored count with [ImportReport.setImported]. */
        fun report(): ImportReport = ImportReport().also { it.addAll(reports) }
    }

    private const val MAX_DEPTH = 16

    /** The size cap of a compressed vpn:// payload (SubscriptionParser.cpp). */
    private const val MAX_VPN_PAYLOAD = 16L * 1024 * 1024

    /**
     * [ctx] carries the global settings validate reads (SettingsMapper.buildContext()). [fileName] is the base name of
     * the file [text] came from, "" for other text: it names the profile of a file that holds just one and gives it no
     * name of its own. With [offerAddresses], for text the user pasted or opened, a web address among its lines is
     * reported as a subscription instead of read as an HTTP proxy.
     */
    @JvmStatic
    @JvmOverloads
    fun parse(
        text: String,
        preference: OutboundFactory.XrayVlessPreference = OutboundFactory.DEFAULT_XRAY_VLESS_PREFERENCE,
        ctx: BuildContext = BuildContext.DEFAULT,
        fileName: String = "",
        offerAddresses: Boolean = false,
    ): Result {
        val body = Scan.plainBody(text)
        val parser = Parser(preference, ctx, fileName.trim(), offerAddresses)
        parser.document(body, allowBase64 = false, needParse = true, depth = 0)
        parser.finish()
        return Result(parser.produced, parser.reports)
    }

    /** ShippedRoutingLink (SubscriptionParser.cpp): the first `<scheme>://routing/...` line of a body, plain or base64; "" when none. */
    fun shippedRoutingLink(text: String): String {
        var found = ""
        val search = { raw: String ->
            val line = Scan.trim(raw)
            if (isRoutingLink(line)) found = line
            found.isEmpty()
        }
        Scan.forEachLine(Scan.plainBody(text)) { line ->
            // One of several base64 blobs.
            Scan.decodeBase64(Scan.trim(line))?.let { Scan.forEachLine(it, search) }
            search(line)
        }
        return found
    }

    /** "happ://routing/onadd/...": a routing profile for the group, read by [shippedRoutingLink], not a proxy. */
    fun isRoutingLink(line: String): Boolean {
        val scheme = linkScheme(line)
        return scheme.isNotEmpty() && line.regionMatches(scheme.length, "://routing/", 0, 11, ignoreCase = true)
    }

    /**
     * WrappedSubscription (SubscriptionParser.hpp): what another app's import link (happ://add/..., *://install-config?url=...,
     * sing-box://import-remote-profile?url=...) or throne://addsub carries. [url] is the http(s) subscription URL, empty
     * when there is none; [refusal] says why the link cannot be added.
     */
    class WrappedSubscription(@JvmField val url: String = "", @JvmField val name: String = "", @JvmField val refusal: String = "") {
        val none: Boolean get() = url.isEmpty() && refusal.isEmpty()
    }

    private val CRYPT_COMMAND = Regex("crypt[0-9]*")

    /** UnwrapSubscriptionLink (SubscriptionParser.cpp). */
    @JvmStatic
    fun unwrapSubscriptionLink(link: String): WrappedSubscription {
        val none = WrappedSubscription()
        val text = QtStrings.trimmed(link)
        val sep = text.indexOf("://")
        if (sep <= 0 || text.contains('\n')) return none
        val scheme = text.substring(0, sep).lowercase()
        // A share link of a protocol Throne imports is never a wrapper, whatever its host is called.
        if (Protocols.forLink(text) != null) return none
        var rest = text.substring(sep + 3)
        // The fragment names the subscription (hiddify, sing-box); it is never sent to the server.
        var fragment = ""
        val hash = rest.indexOf('#')
        if (hash >= 0) {
            fragment = QtStrings.trimmed(LinkCodec.decodeFully(rest.substring(hash + 1)))
            rest = rest.substring(0, hash)
        }
        var end = 0
        while (end < rest.length && rest[end] != '/' && rest[end] != '?') end++
        val command = rest.substring(0, end).lowercase()
        val tail = rest.substring(end)

        val name = StringBuilder()
        var candidate = ""
        val queryForm = tail.startsWith('?') || tail.startsWith("/?")
        when {
            scheme == "throne" -> {
                if (command != "addsub") return none
                val payload = if (tail.startsWith('/')) tail.substring(1) else ""
                // A plain URL, else base64 (which never starts with "http") of the URL with its name as the fragment.
                if (payload.startsWith("http", ignoreCase = true)) {
                    candidate = payload
                } else {
                    val query = payload.indexOf('?')
                    val encoded = LinkCodec.decodeFully(if (query < 0) payload else payload.substring(0, query))
                    val inner = QtStrings.trimmed(Base64Strict.decodeAny(encoded)?.toString(Charsets.UTF_8).orEmpty())
                    val innerHash = inner.indexOf('#')
                    if (innerHash >= 0) {
                        name.append(LinkCodec.decodeFully(inner.substring(innerHash + 1)))
                        candidate = inner.substring(0, innerHash)
                    } else {
                        candidate = inner
                    }
                }
            }

            scheme == "http" || scheme == "https" -> return none
            // happ://crypt/ to crypt5/, v2raytun://crypt/: encrypted with the app's own key.
            CRYPT_COMMAND.matches(command) -> return WrappedSubscription(refusal = vtr(R.string.validation_import_wrapped_encrypted, scheme))
            command == "add" || command == "import" -> {
                // happ://add/<url>, streisand://import/<url>, hiddify://import/<url>#name
                if (queryForm) candidate = wrappedQueryUrl(tail.substring(tail.indexOf('?') + 1), name)
                else if (tail.startsWith('/')) candidate = tail.substring(1)
            }

            command == "install-config" || command == "import-remote-profile" || command == "subscription" -> {
                if (queryForm) candidate = wrappedQueryUrl(tail.substring(tail.indexOf('?') + 1), name)
            }

            else -> return none
        }

        if (candidate.startsWith("http%3a", ignoreCase = true) || candidate.startsWith("https%3a", ignoreCase = true)) {
            candidate = LinkCodec.decodeFully(candidate)
        }
        val url = wrappedHttpUrl(candidate)
        if (url.isEmpty()) return WrappedSubscription(refusal = vtr(R.string.validation_import_wrapped_no_url, scheme))
        return WrappedSubscription(url, name.toString().ifEmpty { fragment })
    }

    private fun wrappedHttpUrl(candidate: String): String {
        val text = QtStrings.trimmed(candidate)
        val url = LinkParser.parse(text)
        if (!url.isValid || url.host.isEmpty() || (url.scheme != "http" && url.scheme != "https")) return ""
        return text
    }

    /**
     * The url parameter: percent-encoded up to the next '&', or raw to the end of the query (Remnawave appends it last)
     * unless an '&' comes before the raw URL's own '?' (Marzban pages append &name= after it). A name= parameter fills
     * [name] while it is empty.
     */
    private fun wrappedQueryUrl(query: String, name: StringBuilder): String {
        var start = if (query.startsWith("url=", ignoreCase = true)) 0 else -1
        if (start < 0) {
            val found = query.indexOf("&url=", ignoreCase = true)
            if (found >= 0) start = found + 1
        }
        if (start < 0) return ""
        fun readName(params: String) {
            for (param in params.split('&')) {
                if (name.isEmpty() && param.startsWith("name=", ignoreCase = true)) {
                    name.append(QtStrings.trimmed(LinkCodec.decodeFully(param.substring(5))))
                }
            }
        }
        readName(query.substring(0, start))
        val value = query.substring(start + 4)
        if (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)) {
            val cut = value.indexOf('&')
            val ownQuery = value.indexOf('?')
            if (cut < 0 || (ownQuery in 0 until cut)) return value
            readName(value.substring(cut + 1))
            return value.substring(0, cut)
        }
        val amp = value.indexOf('&')
        if (amp >= 0) readName(value.substring(amp + 1))
        return LinkCodec.decodeFully(if (amp < 0) value else value.substring(0, amp))
    }

    /** looksLikeSip008Array (SubscriptionParser.cpp). */
    private fun looksLikeSip008Array(doc: Any): Boolean {
        if (doc !is JsonArray || doc.isEmpty()) return false
        val first = doc[0] as? JsonObject ?: return false
        return first.contains("server") && first.contains("server_port") && first.contains("method")
    }

    /** The JSON a TrustTunnel endpoint serves at its subscription path (lib/src/subscription.rs). */
    private fun looksLikeTrustTunnelSubscription(doc: Any): Boolean =
        doc is JsonObject && doc.contains("upstream_protocol") && doc.contains("hostname") && doc.contains("address") && doc.contains("username")

    /** trustTunnelSubscriptionOutbound: the deep link's fields in the sing-box shape TrustTunnel.parseFromJson reads. */
    private fun trustTunnelSubscriptionOutbound(sub: JsonObject): JsonObject {
        val out = JsonObject()
        out["type"] = "trusttunnel"
        val address = LinkParser.parse("tt://" + QtStrings.trimmed(sub.string("address")))
        out["server"] = address.host
        out["server_port"] = address.port(443)
        out["username"] = sub.string("username")
        out["password"] = sub.string("password")
        if (sub.string("upstream_protocol") == "http3") out["quic"] = true
        for ((from, to) in listOf("custom_sni" to "custom_sni", "client_random_prefix" to "client_random", "client_random_auth_key" to "client_random_auth_key")) {
            val value = QtStrings.trimmed(sub.string(from))
            if (value.isNotEmpty()) out[to] = value
        }
        // The auth key takes priority over client_random_prefix, as in the official client.
        if (out.contains("client_random_auth_key")) out.remove("client_random")
        val tls = JsonObject()
        tls["enabled"] = true
        tls["server_name"] = QtStrings.trimmed(sub.string("hostname"))
        if (sub.bool("skip_verification")) tls["insecure"] = true
        val pem = QtStrings.trimmed(sub.string("certificate").replace("\r", ""))
        if (pem.isNotEmpty()) tls["certificate"] = pem
        // anti_dpi splits the ClientHello across segments, as the deep link's tag 0x0A does.
        if (sub.bool("anti_dpi")) tls["fragment"] = TLS_FRAGMENT_SEGMENT
        val profile = QtStrings.trimmed(sub.string("tls_profile"))
        if (profile.isNotEmpty() && profile.lowercase() !in TrustTunnel.TLS_PROFILES) {
            ParseDiag.warn("tls_profile", vtr(R.string.validation_import_tt_tls_profile), profile)
        }
        out["tls"] = tls
        val name = QtStrings.trimmed(sub.string("name"))
        if (name.isNotEmpty()) out["tag"] = name
        return out
    }

    /** singBoxReportUnmodelled: set sing-box keys no profile stores; local knobs such as kernel TLS go silently. */
    private fun singBoxReportUnmodelled(out: JsonObject, issues: MutableList<Issue>) {
        val dropped = ArrayList<String>()
        val tls = out.obj("tls")
        val engine = QtStrings.trimmed(tls.string("engine"))
        if (engine.isNotEmpty() && engine != "go") dropped.add("tls.engine")
        val tricks = tls.obj("tls_tricks")
        for (key in listOf("padding_mode", "padding_size", "padding_sni")) {
            if (QtStrings.trimmed(tricks.string(key)).isNotEmpty()) dropped.add("tls.tls_tricks.$key")
        }
        if (dropped.isEmpty()) return
        issues.add(parserWarning(vtr(R.string.validation_import_singbox_unstorable, dropped.joinToString(", "))))
    }

    private enum class SingBoxSubType { OutboundInJson, OutboundJsonArray, OutboundObject, Invalid }
    private enum class XraySubType { OutboundInJson, OutboundJsonArray, OutboundObject, ConfigJsonArray, Invalid }

    private enum class XrayValue { Flag, Text, TextOrList, Object, Certificates }

    /** XrayKey: [modelled] the VLESS model reads this exact spelling; [protects] losing the value weakens the connection. */
    private class XrayKey(val name: String, val value: XrayValue, val modelled: Boolean, val protects: Boolean)

    /** XrayUnmodelledKey: [spelling] is the one the VLESS model reads, empty when it cannot store the key at all. */
    private class XrayUnmodelledKey(val path: String, val spelling: String, val protects: Boolean)

    private fun parserError(message: String, field: String = "") = Issue(Severity.Error, field, message)

    private fun parserWarning(message: String, field: String = "") = Issue(Severity.Warning, field, message)

    private fun elide(text: String): String {
        val trimmed = text.trim()
        return if (trimmed.length > 64) trimmed.take(64) + "…" else trimmed
    }

    /** Non-proxy entries every full config carries; skipping them is not worth a report. */
    private fun isSingBoxInfraType(type: String) =
        type == "direct" || type == "block" || type == "dns" || type == "selector" || type == "urltest"

    private val CLASH_INFRA_TYPES = setOf(
        "direct", "reject", "reject-drop", "dns", "pass", "compatible", "relay", "select", "url-test", "fallback", "load-balance",
    )

    /** INI sections ("[Interface]", "[General]") also open with '['; JSON arrays hold values, not bare words. */
    private fun looksLikeJson(text: String): Boolean {
        if (text[0] == '{') return true
        val rest = Scan.trim(text.substring(1))
        if (rest.isEmpty()) return false
        val c = rest[0]
        return c == '{' || c == '[' || c == '"' || c == ']' || c == '-' || c in '0'..'9'
    }

    /** "ssr" for "ssr://...": the RFC 3986 scheme grammar, so plain text and "#key: value" metadata never qualify. */
    private fun linkScheme(line: String): String {
        val sep = line.indexOf("://")
        if (sep <= 0 || !(line[0] in 'a'..'z' || line[0] in 'A'..'Z')) return ""
        for (i in 1 until sep) {
            val c = line[i]
            if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '+' || c == '.' || c == '-')) return ""
        }
        return line.substring(0, sep)
    }

    /** An http(s) link with a path and no login is a web address: a proxy link holds its path in ?path=, and behind a blank stands a remark. */
    private fun webAddress(link: String): LinkedSubscription? {
        val url = LinkParser.parse(link)
        if (url.scheme != "http" && url.scheme != "https" || url.host.isEmpty()) return null
        if (url.userName.isNotEmpty() || url.password.isNotEmpty() || url.path.takeWhile { !it.isWhitespace() }.length < 2) return null
        return LinkedSubscription(QtStrings.trimmed(url.fragment.orEmpty()), link.takeWhile { !it.isWhitespace() }.substringBefore('#'))
    }

    /** Never the raw link: "scheme://host:port #name", the address taken from the parsed outbound when it has one. */
    private fun linkSource(link: String, ob: Outbound?): String {
        val sep = link.indexOf("://")
        val label = StringBuilder(if (sep > 0) link.substring(0, sep).lowercase() + "://" else "")
        var host = ob?.server?.trim().orEmpty()
        var port = ob?.serverPort ?: 0
        var name = ob?.name.orEmpty()
        if (host.isEmpty() || name.isBlank()) {
            val url = LinkParser.parse(link)
            // Base64 bodies (vmess://, legacy ss://) parse as a host; elsewhere only a host:port authority is an address.
            if (host.isEmpty() && (url.port > 0 || label.startsWith("http")) && url.host.isNotEmpty()) {
                host = url.host
                port = url.port
            }
            if (name.isBlank()) name = url.fragment.orEmpty()
        }
        if (host.isNotEmpty()) {
            label.append(if (host.contains(':')) "[$host]" else host)
            if (port > 0) label.append(':').append(port)
        }
        val shown = elide(name)
        if (shown.isNotEmpty()) label.append(" #").append(shown)
        return label.toString()
    }

    private fun singBoxSource(endpoint: Boolean, tag: String, index: Int): String {
        val name = elide(tag)
        return if (endpoint) {
            if (name.isEmpty()) vtr(R.string.validation_import_singbox_endpoint_index, index.toString())
            else vtr(R.string.validation_import_singbox_endpoint_named, name)
        } else {
            if (name.isEmpty()) vtr(R.string.validation_import_singbox_outbound_index, index.toString())
            else vtr(R.string.validation_import_singbox_outbound_named, name)
        }
    }

    private fun xraySource(tag: String, index: Int): String {
        val name = elide(tag)
        return if (name.isEmpty()) vtr(R.string.validation_import_xray_outbound_index, index.toString())
        else vtr(R.string.validation_import_xray_outbound_named, name)
    }

    private fun xrayConfigSource(remarks: String, index: Int): String {
        val name = elide(remarks)
        return if (name.isEmpty()) vtr(R.string.validation_import_xray_config_index, index.toString())
        else vtr(R.string.validation_import_xray_config_named, name)
    }

    private fun clashSource(proxyName: String, index: Int): String {
        val name = elide(proxyName)
        return if (name.isEmpty()) vtr(R.string.validation_import_clash_proxy_index, index.toString())
        else vtr(R.string.validation_import_clash_proxy_named, name)
    }

    private fun namedFileSource(kind: String, profileName: String): String {
        val name = elide(profileName)
        return if (name.isEmpty()) kind else "$kind \"$name\""
    }

    /** The importers' notes; when the import failed, the last note is the reason. */
    private fun appendImporterNotes(issues: MutableList<Issue>, notes: List<String>, ok: Boolean) {
        for ((i, note) in notes.withIndex()) {
            issues.add(if (!ok && i == notes.size - 1) parserError(note) else parserWarning(note))
        }
    }

    private fun firstObject(arr: JsonArray): JsonObject = if (arr.isEmpty()) JsonObject() else arr[0] as? JsonObject ?: JsonObject()

    /** Xray opens the files a certificate names while it builds the outbound; the phone has none of them. */
    private fun namesFile(certificate: Any?): Boolean = certificate is JsonObject &&
        (certificate.string("certificateFile").isNotEmpty() || certificate.string("keyFile").isNotEmpty())

    /** normalizeXrayVlessForParse's notes (SubscriptionParser.cpp): only the first server and user are imported, and no files. */
    private fun xrayVlessNotes(out: JsonObject, notes: MutableList<Issue>) {
        val stream = out.obj("streamSettings")
        if (stream.string("security").trim().lowercase() == "tls" && stream.obj("tlsSettings").array("certificates").any(::namesFile)) {
            notes.add(parserWarning(vtr(R.string.validation_import_xray_unstorable), "streamSettings.tlsSettings.certificates"))
        }
        val settings = out.obj("settings")
        if (settings.contains("address") && !XrayVless.xrayServerInVnext(settings)) return
        val vnext = settings.array("vnext")
        if (vnext.isEmpty()) return
        val first = vnext[0] as? JsonObject ?: return
        if (first.isEmpty()) return
        val users = first.array("users")
        if (users.isEmpty()) return
        if (vnext.size > 1) notes.add(parserWarning(vplural(R.plurals.validation_import_first_server, vnext.size), "vnext"))
        if (users.size > 1) notes.add(parserWarning(vplural(R.plurals.validation_import_first_user, users.size), "users"))
    }

    /** A value of the wrong type makes Xray's decoder refuse the whole outbound, so it does not count. */
    private fun xrayValueSet(value: Any?, kind: XrayValue): Boolean {
        val text = value is String && value.isNotBlank()
        return when (kind) {
            XrayValue.Flag -> value == true
            XrayValue.Text -> text
            XrayValue.TextOrList -> text || (value is JsonArray && value.isNotEmpty())
            XrayValue.Object -> value is JsonObject && value.isNotEmpty()
            XrayValue.Certificates -> value is JsonArray && value.isNotEmpty() &&
                value.all { it is JsonObject && it.array("certificate").isNotEmpty() && !namesFile(it) }
        }
    }

    private fun xrayCollectUnmodelled(obj: JsonObject, at: String, keys: List<XrayKey>, found: MutableList<XrayUnmodelledKey>) {
        for (k in obj.sortedKeys()) {
            for (key in keys) {
                if (!k.equals(key.name, ignoreCase = true)) continue
                if ((!key.modelled || k != key.name) && xrayValueSet(obj[k], key.value)) {
                    found.add(XrayUnmodelledKey(at + k, if (key.modelled) key.name else "", key.protects))
                }
                break
            }
        }
    }

    /** xrayUnmodelledKeys (SubscriptionParser.cpp): set security keys Xray reads that the typed VLESS model would drop. */
    private fun xrayUnmodelledKeys(out: JsonObject): List<XrayUnmodelledKey> {
        val v = XrayValue.Text
        val found = ArrayList<XrayUnmodelledKey>()
        xrayCollectUnmodelled(out, "", listOf(XrayKey("streamSettings", XrayValue.Object, true, true)), found)
        val stream = out.obj("streamSettings")
        val at = "streamSettings."
        xrayCollectUnmodelled(stream, at, listOf(XrayKey("security", v, true, true)), found)
        val security = stream.string("security").trim().lowercase()
        // Xray reads only the block its security selects, which a security spelled in another case makes unknown.
        var securityCased = false
        for (k in stream.keys()) {
            if (k == "security" || !k.equals("security", ignoreCase = true)) continue
            securityCased = securityCased || xrayValueSet(stream[k], v)
        }
        if (securityCased || security == "tls") {
            xrayCollectUnmodelled(stream, at, listOf(XrayKey("tlsSettings", XrayValue.Object, true, true)), found)
        }
        if (securityCased || security == "reality") {
            xrayCollectUnmodelled(stream, at, listOf(XrayKey("realitySettings", XrayValue.Object, true, true)), found)
        }
        if (security == "tls") {
            xrayCollectUnmodelled(
                stream.obj("tlsSettings"), at + "tlsSettings.", listOf(
                    XrayKey("serverName", v, true, false), XrayKey("pinnedPeerCertSha256", v, true, true),
                    XrayKey("verifyPeerCertByName", v, true, true), XrayKey("alpn", XrayValue.TextOrList, true, false),
                    XrayKey("fingerprint", v, true, false), XrayKey("cipherSuites", v, true, false),
                    XrayKey("echConfigList", v, true, true), XrayKey("useSystemCA", XrayValue.Flag, true, false),
                    XrayKey("allowInsecure", XrayValue.Flag, true, false),
                    XrayKey("minVersion", v, false, false), XrayKey("maxVersion", v, false, false),
                    XrayKey("curvePreferences", XrayValue.TextOrList, false, false),
                    XrayKey("certificates", XrayValue.Certificates, false, false), XrayKey("disableSystemRoot", XrayValue.Flag, false, true),
                ), found,
            )
        } else if (security == "reality") {
            xrayCollectUnmodelled(
                stream.obj("realitySettings"), at + "realitySettings.", listOf(
                    XrayKey("serverName", v, true, false), XrayKey("fingerprint", v, true, false),
                    XrayKey("password", v, true, true), XrayKey("publicKey", v, true, true), XrayKey("shortId", v, true, true),
                    XrayKey("spiderX", v, true, false), XrayKey("mldsa65Verify", v, true, true),
                ), found,
            )
        }
        return found
    }

    private fun xrayUnmodelledIssue(key: XrayUnmodelledKey): Issue = when {
        key.spelling.isEmpty() -> parserWarning(vtr(R.string.validation_import_xray_unstorable), key.path)
        key.protects -> parserError(vtr(R.string.validation_import_xray_rename_protects, key.spelling), key.path)
        else -> parserWarning(vtr(R.string.validation_import_xray_rename, key.spelling), key.path)
    }

    /** xrayTypedRepaired: values the typed parse fixes without a note; a verbatim copy would hand Xray the originals, which it refuses. */
    private fun xrayTypedRepaired(out: JsonObject, typed: XrayVless): Boolean {
        fun differs(obj: JsonObject, key: String, kept: String) = obj.string(key) != kept
        val settings = out.obj("settings")
        val user = if (XrayVless.xrayServerInVnext(settings)) firstObject(firstObject(settings.array("vnext")).array("users")) else settings
        if (differs(user, "flow", typed.flow) || differs(user, "encryption", typed.encryption)) return true
        val stream = out.obj("streamSettings")
        val s = typed.streamSetting
        if (stream.contains("security") && stream.string("security").lowercase() != s.security) return true
        // Old mask names and xdns shapes are upgraded, and a legacy mKCP header or seed becomes masks.
        if (s.finalmask != stream.obj("finalmask")) return true
        // The typed profile keeps neither key in any spelling, while Xray reads every spelling of sockopt.
        for (sk in stream.keys()) {
            if (!sk.equals("sockopt", ignoreCase = true)) continue
            val sockopt = stream[sk] as? JsonObject ?: continue
            for (k in sockopt.keys()) {
                if (k.equals("dialerProxy", ignoreCase = true) || k.equals("domainStrategy", ignoreCase = true)) return true
            }
        }
        // stripForeignState drops them from the download leg too.
        for (leg in xrayDownloadLeg(out)) {
            if (stripXrayDialerState(leg.copy())) return true
        }
        if (s.security == "tls") return differs(stream.obj("tlsSettings"), "fingerprint", s.tls.fingerprint)
        if (s.security != "reality") return false
        val reality = stream.obj("realitySettings")
        val password = reality.string("password")
        // Xray takes any non-empty password over publicKey, so a blank one fails there.
        if (password.isNotEmpty() && password.isBlank()) return true
        val keyField = if (password.isBlank()) "publicKey" else "password"
        // XrayReality.build drops "unsafe", which Xray refuses for REALITY.
        return s.reality.fingerprint.lowercase() == TLS_UNSAFE_FINGERPRINT || differs(reality, "fingerprint", s.reality.fingerprint) ||
            differs(reality, keyField, s.reality.password) || differs(reality, "shortId", s.reality.shortId) ||
            differs(reality, "mldsa65Verify", s.reality.mldsa65Verify)
    }

    /** adoptXrayXDriveFront (SubscriptionParser.cpp): Xray dials the storage at the VLESS address unless the stream names one; Throne keeps such a front in the stream only. */
    private fun adoptXrayXDriveFront(typed: XrayVless) {
        val xdrive = typed.streamSetting.xdrive
        val storage = xdrive.storageHost()
        if (typed.streamSetting.network != "xdrive" || xdrive.frontAddress.isNotEmpty() || storage.isEmpty() || typed.server == storage) return
        xdrive.frontAddress = typed.server
        xdrive.frontPort = typed.serverPort
    }

    private class Parser(
        private val preference: OutboundFactory.XrayVlessPreference,
        private val ctx: BuildContext,
        private val fileName: String,
        private val offerAddresses: Boolean,
    ) {
        val produced = ArrayList<Outbound>()
        val reports = ArrayList<ParseReport>()

        /** Parser::finish: names a lone unnamed profile after the file. */
        fun finish() {
            if (fileName.isNotEmpty() && produced.size == 1) setNameIfEmpty(produced[0], fileName)
        }

        /** [source] is a function: labels are only built for items that have something to report. */
        private fun report(source: () -> String, imported: Boolean, issues: List<Issue>, subscriptions: List<LinkedSubscription> = emptyList()) {
            // A view such as ClashProxy re-reads a key for each block that uses it: one bad value, one issue.
            reports.add(ParseReport(source(), imported, issues.distinct(), subscriptions = subscriptions))
        }

        /** About the whole document rather than one profile: its errors become the import's reasons. */
        private fun reportDocument(source: String, issues: List<Issue>, subscriptions: List<LinkedSubscription> = emptyList()) {
            reports.add(ParseReport(source, false, issues.distinct(), document = true, subscriptions = subscriptions))
        }

        /**
         * Parser::accept: the import checks after a parse; an Error refuses the profile, warnings travel with it.
         * Android also refuses what the core it would run in cannot run (#63, [CoreSupport]).
         */
        private fun accept(outbound: Outbound?, parsed: Boolean, issues: MutableList<Issue>, source: () -> String) =
            accept(outbound, parsed, issues, emptyList(), source)

        private fun accept(
            outbound: Outbound?,
            parsed: Boolean,
            issues: MutableList<Issue>,
            subscriptions: List<LinkedSubscription>,
            source: () -> String,
        ) {
            var imported = false
            if (outbound == null || !parsed) {
                if (!Validation.hasError(issues)) issues.add(parserError(vtr(R.string.validation_import_unparsed)))
            } else {
                try {
                    outbound.stripForeignState(issues)
                    outbound.validate(issues, ctx)
                } catch (e: RuntimeException) {
                    issues.add(parserError(e.message ?: e.javaClass.simpleName))
                }
                CoreSupport.problem(outbound)?.let { issues.add(parserError(it)) }
                imported = !Validation.hasError(issues)
            }
            if (!imported || issues.isNotEmpty() || subscriptions.isNotEmpty()) report(source, imported, issues, subscriptions)
            if (imported) produced.add(outbound!!)
        }

        /** [ParseDiag.scoped], with an unexpected exception of [parse] reported as this item's error instead of aborting the import. */
        private inline fun guarded(issues: MutableList<Issue>, parse: () -> Boolean): Boolean = try {
            ParseDiag.scoped(issues, parse)
        } catch (e: Exception) {
            issues.add(parserError(unreadable(e)))
            false
        }

        private fun unreadable(e: Exception): String =
            e.message?.takeIf { it.isNotBlank() }?.let { vtr(R.string.validation_import_clash_unreadable_reason, it) }
                ?: vtr(R.string.validation_import_clash_unreadable)

        /** Parser::document (SubscriptionParser.cpp); [overrideName] names a WireGuard profile that has none. */
        fun document(raw: String, allowBase64: Boolean, needParse: Boolean, depth: Int, overrideName: String = "") {
            if (depth > MAX_DEPTH) return
            val text = Scan.trim(raw)
            if (text.isEmpty()) return

            if (allowBase64) {
                val decoded = Scan.decodeBase64(text)
                if (decoded != null) {
                    document(decoded, allowBase64 = false, needParse = true, depth = depth + 1, overrideName = overrideName)
                    return
                }
            }

            if (text[0] == '{' || text[0] == '[' || text[0] == '/') {
                // sing-box and Xray read their configs through a comment filter.
                val stripped = Scan.stripJsonComments(text)
                val body = Scan.trim(stripped)
                if (body.isNotEmpty() && (body[0] == '{' || body[0] == '[')) {
                    val parsed = JsonInput.parse(stripped)
                    if (parsed.value != null) {
                        json(parsed.value, body)
                        return
                    }
                    // Whole documents only: the per-line split of a broken one would repeat the error for every brace line.
                    if (needParse && looksLikeJson(body)) {
                        val before = produced.size
                        val reportedBefore = reports.size
                        documentBody(text, needParse, depth, overrideName)
                        if (produced.size == before && reports.size == reportedBefore) reportJsonSyntax(stripped, parsed)
                        return
                    }
                }
            }

            documentBody(text, needParse, depth, overrideName)
        }

        private fun documentBody(text: String, needParse: Boolean, depth: Int, overrideName: String) {
            if (looksLikeClash(text)) {
                clash(text)
                return
            }

            if (hasWireGuardSections(text)) {
                wireguardFile(text, overrideName)
                return
            }

            // At depth 0 the whole file is this one config.
            if (looksLikeOvpnConfig(text)) {
                openVpnFile(text, if (depth == 0) fileName else "")
                return
            }

            if (text.contains("<AnyConnectProfile") || text.contains("<ServerList")) {
                anyConnectFile(text)
                return
            }

            val openConnect = if (needParse) OpenConnect.find(text, ::isShareLink) else null
            if (openConnect != null) {
                val name = if (depth == 0 && openConnect.count { it.arguments != null } == 1) fileName else ""
                for (piece in openConnect) {
                    if (piece.arguments != null) openConnectProfile(piece.arguments, name) else items(piece.text, depth, overrideName)
                }
                return
            }

            if (needParse && text.contains('\n')) items(text, depth, overrideName) else link(text, depth, overrideName)
        }

        private fun items(text: String, depth: Int, overrideName: String) = Scan.forEachItem(text) { item ->
            document(item, allowBase64 = true, needParse = false, depth = depth + 1, overrideName = overrideName)
        }

        /** Whether [line] is a profile by itself; a bare web address can be a VPN server or a page about it too. */
        private fun isShareLink(line: String): Boolean {
            val scheme = linkScheme(line).lowercase()
            return if (scheme.startsWith("http")) line.substringBefore(' ').let { '@' in it || '#' in it }
            else scheme in OTHER_LINKS || scheme.isNotEmpty() && Protocols.forLink("$scheme://") != null
        }

        private fun reportJsonSyntax(text: String, parsed: JsonInput.Result) {
            reportDocument("", listOf(parserError(jsonSyntaxMessage(text, parsed))))
        }

        /** jsonSyntaxMessage (SubscriptionParser.cpp): Qt's error text; the column counts UTF-8 bytes, as on the desktop. */
        private fun jsonSyntaxMessage(text: String, parsed: JsonInput.Result): String {
            val lineColumn = JsonInput.lineColumn(text, parsed.offset)
            return vtr(R.string.validation_import_json_syntax, JsonInput.errorString(parsed.error), lineColumn[0].toString(), lineColumn[1].toString())
        }

        /** Parser::json (SubscriptionParser.cpp): Xray first, its configs share the `outbounds` wrapper with sing-box. */
        private fun json(doc: Any, text: String) {
            val xrayType = xraySubType(doc)
            if (xrayType == XraySubType.OutboundObject) {
                xrayProxySettingsToDialers(JsonArray.of(doc))
                xrayOutbound(doc as JsonObject, 1)
                return
            }
            if (xrayType != XraySubType.Invalid) {
                xray(doc, xrayType)
                return
            }

            val subType = singBoxSubType(doc)
            if (subType == SingBoxSubType.OutboundObject) {
                val tag = (doc as JsonObject).string("tag")
                // The text as given, as the desktop stores it.
                val custom = Custom()
                custom.subtype = Custom.CUSTOM_OUTBOUND
                custom.config = text
                if (tag.isNotEmpty()) custom.name = tag
                accept(custom, true, ArrayList()) { singBoxSource(false, tag, 1) }
                return
            }
            if (subType != SingBoxSubType.Invalid) {
                singBox(doc, subType)
                return
            }

            if (looksLikeSip008Array(doc)) {
                sip008(doc as JsonArray)
                return
            }
            if (looksLikeTrustTunnelSubscription(doc)) {
                trustTunnelSubscription(doc as JsonObject)
                return
            }
            val root = doc as? JsonObject
            val servers = root?.get("servers")
            if (servers is JsonArray && root.array("proxies").isEmpty()) {
                sip008(servers)
                return
            }
            // mihomo loads JSON configs too: YAML is a superset of JSON.
            if (root?.get("proxies") is JsonArray) {
                clash(text)
                return
            }
            reportDocument("", listOf(parserError(vtr(R.string.validation_import_json_unrecognized))))
        }

        /** getSingBoxSubType (SubscriptionParser.cpp). */
        private fun singBoxSubType(doc: Any): SingBoxSubType {
            if (doc is JsonObject) {
                if (doc.contains("outbounds") || doc.contains("endpoints")) return SingBoxSubType.OutboundInJson
                if (doc.contains("type")) return SingBoxSubType.OutboundObject
                return SingBoxSubType.Invalid
            }
            if (doc is JsonArray && doc.isNotEmpty()) {
                val first = doc[0]
                if (first is JsonObject && first.contains("type")) return SingBoxSubType.OutboundJsonArray
            }
            return SingBoxSubType.Invalid
        }

        /** Xray tags outbounds with `protocol` where sing-box uses `type`; its masque-client and shadowsocksr have both. */
        private fun isXrayOutbound(value: Any?): Boolean =
            value is JsonObject && value.contains("protocol") && value.string("type") !in setOf("masque-client", "shadowsocksr")

        /** getXraySubType (SubscriptionParser.cpp). */
        private fun xraySubType(doc: Any): XraySubType {
            if (doc is JsonObject) {
                if (doc.contains("outbounds") && hasXrayOutbound(doc.array("outbounds"))) return XraySubType.OutboundInJson
                if (isXrayOutbound(doc)) return XraySubType.OutboundObject
                return XraySubType.Invalid
            }
            if (doc is JsonArray && doc.isNotEmpty()) {
                val first = doc[0]
                if (first is JsonObject) {
                    if (isXrayOutbound(first)) return XraySubType.OutboundJsonArray
                    if (first.contains("outbounds") && hasXrayOutbound(first.array("outbounds"))) return XraySubType.ConfigJsonArray
                }
            }
            return XraySubType.Invalid
        }

        private fun hasXrayOutbound(outbounds: JsonArray): Boolean = outbounds.any { isXrayOutbound(it) }

        /** Parser::singBox (SubscriptionParser.cpp). */
        private fun singBox(doc: Any, type: SingBoxSubType) {
            val outbounds: JsonArray
            val endpoints: JsonArray
            when (type) {
                SingBoxSubType.OutboundInJson -> {
                    val json = doc as JsonObject
                    outbounds = json.array("outbounds")
                    endpoints = json.array("endpoints")
                }

                SingBoxSubType.OutboundJsonArray -> {
                    outbounds = doc as JsonArray
                    endpoints = JsonArray()
                }

                else -> return
            }
            fun handle(value: Any, endpoint: Boolean, index: Int) {
                val out = value as? JsonObject ?: return
                val source = { singBoxSource(endpoint, out.string("tag"), index) }
                if (out.isEmpty()) {
                    report(source, false, listOf(parserWarning(vtr(R.string.validation_import_empty_object))))
                    return
                }
                val type = out.string("type")
                val profileType = Protocols.forSingBox(type)?.id
                if (profileType == null) {
                    if (isSingBoxInfraType(type)) return
                    val message = if (type.isEmpty()) vtr(R.string.validation_import_missing_type)
                    else vtr(R.string.validation_import_singbox_unsupported, type)
                    report(source, false, listOf(parserWarning(message)))
                    return
                }
                val outbound = OutboundFactory.newByType(profileType)
                val issues = ArrayList<Issue>()
                val parsed = !outbound.invalid && guarded(issues) { outbound.parseFromJson(out) }
                // PasarGuard marks every WireGuard endpoint system; a kernel interface needs privileges and is Throne's to choose.
                if (parsed && outbound is WireGuard) outbound.system = false
                if (parsed) singBoxReportUnmodelled(out, issues)
                accept(outbound, parsed, issues, source)
            }
            for ((i, outbound) in outbounds.withIndex()) handle(outbound, false, i + 1)
            for ((i, endpoint) in endpoints.withIndex()) handle(endpoint, true, i + 1)
        }

        /** Parser::xray (SubscriptionParser.cpp). */
        private fun xray(doc: Any, type: XraySubType) {
            // Each element is a self-contained config (balancers, dialerProxy chains) that must run verbatim.
            if (type == XraySubType.ConfigJsonArray) {
                for ((i, c) in (doc as JsonArray).withIndex()) {
                    val cfg = c as? JsonObject ?: continue
                    xrayProxySettingsToDialers(cfg.array("outbounds"))
                    val custom = Custom.fromXrayFullConfig(cfg) ?: continue
                    val remarks = cfg.string("remarks")
                    accept(custom, true, ArrayList()) { xrayConfigSource(remarks, i + 1) }
                }
                return
            }
            val outbounds: JsonArray = when (type) {
                XraySubType.OutboundInJson -> (doc as JsonObject).array("outbounds")
                XraySubType.OutboundJsonArray -> doc as JsonArray
                else -> return
            }
            xrayProxySettingsToDialers(outbounds)
            if (type == XraySubType.OutboundInJson && keepsWhole(outbounds)) {
                val cfg = doc as JsonObject
                val custom = Custom.fromXrayFullConfig(cfg)
                accept(custom, custom != null, ArrayList()) { xrayConfigSource(cfg.string("remarks"), 1) }
                return
            }
            // An outbound another one dials through is a link of that chain, not a server of its own.
            val objects = outbounds.map { it as? JsonObject ?: JsonObject() }
            val dialers = objects.map { xrayDialerProxyTags(it) }
            val byTag = HashMap<String, Int>()
            val linked = HashSet<String>()
            for ((i, out) in objects.withIndex()) {
                val tag = out.string("tag")
                dialers[i].filterTo(linked) { it != tag }
                if (tag.isNotEmpty()) byTag.putIfAbsent(tag, i)
            }
            for ((i, out) in objects.withIndex()) {
                val index = i + 1
                val tag = out.string("tag")
                if (out.isEmpty() || isXrayInfraProtocol(out.string("protocol"))) continue
                if (tag.isNotEmpty() && tag in linked) continue
                val chain = JsonArray.of(out)
                val seen = hashSetOf(tag)
                val pending = ArrayDeque(dialers[i])
                while (pending.isNotEmpty()) {
                    val next = pending.removeFirst()
                    if (next in seen) continue
                    val at = byTag[next] ?: continue
                    seen.add(next)
                    chain.add(objects[at])
                    pending.addAll(dialers[at])
                }
                if (chain.size == 1) {
                    xrayOutbound(out, index)
                    continue
                }
                // Only the outbounds go: with no routing Xray sends everything to the first one, the head of the chain.
                val custom = Custom()
                custom.subtype = Custom.CUSTOM_XRAY_FULL_CONFIG
                custom.config = JsonWriter.writeIndented(jsonObjectOf("outbounds" to chain))
                if (tag.isNotEmpty()) custom.name = tag
                accept(custom, true, ArrayList()) { xraySource(tag, index) }
            }
        }

        /**
         * Parser::xrayOutbound (SubscriptionParser.cpp): infrastructure protocols are dropped; a VLESS outbound becomes
         * an xrayvless profile unless the typed model would drop a security key Xray reads and keeping it verbatim is
         * safe; everything else is a custom `xrayoutbound` whose config is the Indented JSON text, named after the tag.
         * Android keeps a VLESS outbound over a network the xrayvless profile does not model custom too.
         */
        private fun xrayOutbound(out: JsonObject, index: Int) {
            if (out.isEmpty() || isXrayInfraProtocol(out.string("protocol"))) return
            val source = { xraySource(out.string("tag"), index) }
            val verbatimIssues = ArrayList<Issue>()
            if (out.string("protocol") == "vless") {
                val issues = ArrayList<Issue>()
                xrayVlessNotes(out, issues)
                for (tag in xrayDialerProxyTags(out)) {
                    issues.add(parserWarning(vtr(R.string.validation_import_clash_dialer_proxy, tag), "dialerProxy"))
                }
                val normalized = XrayVless.normalizeForParse(out)
                if (normalized != null) {
                    val vless = XrayVless()
                    if (guarded(issues) { vless.parseFromJson(normalized) } && vless.getXrayStream().network in xrayNetworks) {
                        adoptXrayXDriveFront(vless)
                        val unmodelled = xrayUnmodelledKeys(out)
                        val checked = ArrayList<Issue>()
                        if (unmodelled.isNotEmpty()) {
                            try {
                                vless.validate(checked, ctx)
                            } catch (e: RuntimeException) {
                                checked.add(parserError(e.message ?: e.javaClass.simpleName))
                            }
                        }
                        // A verbatim copy keeps the original values, so it fits only when Xray accepts them and the typed parse fixed nothing.
                        if (unmodelled.isEmpty() || Validation.hasError(checked) || issues.isNotEmpty() || xrayTypedRepaired(out, vless)) {
                            for (key in unmodelled) issues.add(xrayUnmodelledIssue(key))
                            accept(vless, true, issues, source)
                            return
                        }
                        verbatimIssues.add(parserWarning(vtr(R.string.validation_import_xray_verbatim, unmodelled.joinToString(", ") { it.path })))
                    }
                }
            }
            // Kept verbatim, so nothing was lost; the notes of a failed typed parse no longer apply.
            val custom = Custom()
            custom.subtype = Custom.CUSTOM_XRAY_OUTBOUND
            custom.config = JsonWriter.writeIndented(out)
            val tag = out.string("tag")
            if (tag.isNotEmpty()) custom.name = tag
            accept(custom, true, verbatimIssues, source)
        }

        /** xrayProxySettingsToDialers (SubscriptionParser.cpp): the pinned Xray refuses proxySettings; its tag becomes the dialerProxy. */
        private fun xrayProxySettingsToDialers(outbounds: JsonArray) {
            for (o in outbounds) {
                val out = o as? JsonObject ?: continue
                if (!out.contains("proxySettings")) continue
                val tag = out.obj("proxySettings").string("tag")
                out.remove("proxySettings")
                if (tag.isNotEmpty() && xrayDialerProxyTags(out).isEmpty()) setXrayDialerProxy(out, tag)
            }
        }

        /**
         * #88 (Android only): a config whose one egress (a proxy outbound no sibling dials through) dials through a
         * sibling ([xrayDialerProxyTags]) stays one profile, routing included. Otherwise it splits as on the desktop:
         * each egress becomes a profile, with its dialerProxy chain as an outbounds-only full config.
         */
        private fun keepsWhole(outbounds: JsonArray): Boolean {
            val objects = outbounds.mapNotNull { it as? JsonObject }
            val tags = objects.mapNotNullTo(HashSet()) { o -> o.string("tag").takeIf { it.isNotEmpty() } }
            val targeted = HashSet<String>()
            for (out in objects) {
                for (target in xrayDialerProxyTags(out)) if (target in tags) targeted.add(target)
            }
            if (targeted.isEmpty()) return false
            val egresses = objects.count { out ->
                val tag = out.string("tag")
                !isXrayInfraProtocol(out.string("protocol")) && (tag.isEmpty() || tag !in targeted)
            }
            return egresses == 1
        }

        /** Parser::sip008 (SubscriptionParser.cpp). */
        private fun sip008(servers: JsonArray) {
            for ((i, o) in servers.withIndex()) {
                val index = i + 1
                val source = { vtr(R.string.validation_import_sip008_server, index.toString()) }
                val out = o as? JsonObject ?: JsonObject()
                if (out.isEmpty()) {
                    report(source, false, listOf(parserWarning(vtr(R.string.validation_import_empty_server))))
                    continue
                }
                val shadowsocks = Shadowsocks()
                val issues = ArrayList<Issue>()
                val parsed = guarded(issues) { shadowsocks.parseFromSip008(out) }
                accept(shadowsocks, parsed, issues, source)
            }
        }

        /** Parser::trustTunnelSubscription (SubscriptionParser.cpp). */
        private fun trustTunnelSubscription(sub: JsonObject) {
            val trustTunnel = TrustTunnel()
            val issues = ArrayList<Issue>()
            val parsed = guarded(issues) {
                if (!trustTunnel.parseFromJson(trustTunnelSubscriptionOutbound(sub))) return@guarded false
                // The deep link's mapping: chrome_canary, okhttp and boringssl have no fingerprint of their own name.
                val profile = sub.string("tls_profile").trim()
                if (profile.lowercase() in TrustTunnel.TLS_PROFILES) trustTunnel.applyTlsProfile(profile)
                true
            }
            if (parsed && trustTunnel.name.isEmpty()) trustTunnel.name = sub.string("hostname").trim()
            accept(trustTunnel, parsed, issues) { vtr(R.string.validation_import_tt_subscription) }
        }

        /** Parser::clash (SubscriptionParser.cpp): one entry at a time; an unreadable entry is reported, the rest still import. */
        private fun clash(text: String) {
            try {
                val doc = ClashYaml.document(text)
                val proxies = doc.proxies
                val providers = if (doc.mapping) doc.proxyProviders else null
                val providerIssues = ArrayList<Issue>()
                val linked = ArrayList<LinkedSubscription>()
                for (provider in providers.orEmpty()) {
                    val url = provider.url.trim()
                    val scheme = LinkParser.parse(url).scheme
                    if (scheme == "http" || scheme == "https") {
                        providerIssues.add(parserWarning(vtr(R.string.validation_import_clash_provider_linked, provider.name, url)))
                        linked.add(LinkedSubscription(provider.name, url))
                    } else {
                        providerIssues.add(parserWarning(vtr(R.string.validation_import_clash_provider_unread, provider.name)))
                    }
                }
                if (proxies.isNullOrEmpty()) {
                    val message = if (providers != null) vtr(R.string.validation_import_clash_providers)
                    else vtr(R.string.validation_import_clash_no_proxies)
                    providerIssues.add(0, parserError(message))
                    reportDocument("", providerIssues, linked)
                    return
                }
                if (providerIssues.isNotEmpty()) reportDocument("", providerIssues, linked)
                for ((i, node) in proxies.withIndex()) {
                    val index = i + 1
                    try {
                        clashProxy(node, index)
                    } catch (e: Exception) {
                        val reason = e.message?.takeIf { it.isNotBlank() }?.let { vtr(R.string.validation_import_clash_unreadable_reason, it) }
                            ?: vtr(R.string.validation_import_clash_unreadable)
                        report({ clashSource(ClashProxy.proxyName(node), index) }, false, listOf(parserError(reason)))
                    }
                }
            } catch (e: Exception) {
                val reason = e.message?.takeIf { it.isNotBlank() }?.let { vtr(R.string.validation_import_clash_doc_reason, it) }
                    ?: vtr(R.string.validation_import_clash_doc)
                reportDocument("", listOf(parserError(reason)))
            }
        }

        /** Parser::clashProxy: the scope covers the whole read of the entry, as the desktop's struct decode does. */
        private fun clashProxy(node: JsonObject, index: Int) {
            var outbound: Outbound? = null
            var name = ""
            var unsupported = ""
            var infra = false
            var parsed = false
            val issues = ArrayList<Issue>()
            val scope = ParseDiag.Scope()
            try {
                val proxy = ClashProxy(node)
                name = proxy.string("name")
                val profileType = Protocols.forClash(proxy.type)?.id
                if (profileType == null) {
                    infra = proxy.type in CLASH_INFRA_TYPES
                    unsupported = proxy.string("type")
                } else {
                    val created = OutboundFactory.newByType(if (clashUsesXrayVless(proxy)) "xrayvless" else profileType)
                    parsed = created.parseFromClash(node)
                    val dialer = proxy.string("dialer-proxy").trim()
                    if (dialer.isNotEmpty()) ParseDiag.warn("dialer-proxy", vtr(R.string.validation_import_clash_dialer_proxy, dialer))
                    // #63 (Android only): what the entry asked for that its parse dropped without a trace.
                    if (parsed) CoreSupport.clashProblem(proxy, created)?.let { issues.add(parserError(it)) }
                    outbound = created
                }
            } finally {
                issues.addAll(0, scope.take())
                scope.close()
            }
            val source = { clashSource(name, index) }
            if (outbound == null) {
                if (infra) return
                issues.add(
                    parserWarning(
                        if (unsupported.isEmpty()) vtr(R.string.validation_import_missing_type)
                        else vtr(R.string.validation_import_clash_unsupported, unsupported)
                    )
                )
                report(source, false, issues)
                return
            }
            accept(outbound, parsed, issues, source)
        }

        /** clashUsesXrayVless (SubscriptionParser.cpp): the vless:// rule ([OutboundFactory.useXrayVless]) over a Clash entry. */
        private fun clashUsesXrayVless(proxy: ClashProxy): Boolean {
            if (proxy.type != "vless") return false
            // The desktop reads the decoded struct here; the parse reads these fields again and reports them once.
            val traits = ParseDiag.scoped(ArrayList()) {
                val flow = QtStrings.trimmed(proxy.string("flow")).lowercase()
                val encryption = proxy.string("encryption")
                val tls = proxy.bool("tls")
                // mihomo's http is an HTTP/1.1 header, which sing-box can only send without TLS.
                val rawHttpOverTls = tls && proxy.network == "http"
                // Not normalizeXrayNetwork: XrayStreamSetting.parseFromClash folds only tcp and http.
                val transport = if (proxy.network == "tcp" || rawHttpOverTls) "raw" else proxy.network
                OutboundFactory.VlessTraits(
                    transport = transport,
                    reality = tls && proxy.obj("reality-opts").string("public-key").isNotEmpty(),
                    // sing-box VLESS rejects the vision-udp443 flow; Xray accepts it.
                    xrayOnly = (encryption.isNotEmpty() && encryption != "none") ||
                        !(flow.isEmpty() || flow == "none" || flow == "xtls-rprx-vision") ||
                        QtStrings.trimmed(proxy.string("name-cert-verify")).isNotEmpty() ||
                        // sing-box's gRPC escapes a custom path (a service name starting with '/'), which Xray dials.
                        (transport == "grpc" && proxy.obj("grpc-opts").string("grpc-service-name").startsWith('/')),
                    rawHttpOverTls = rawHttpOverTls,
                )
            }
            return OutboundFactory.useXrayVless(traits, preference)
        }

        /** Parser::wireguardFile (SubscriptionParser.cpp). */
        private fun wireguardFile(text: String, overrideName: String) {
            val wireguard = WireGuard()
            val issues = ArrayList<Issue>()
            val parsed = guarded(issues) { wireguard.parseFromLink(text) }
            if (parsed) {
                val names = extractWireGuardNames(text)
                setNameIfEmpty(wireguard, overrideName, names.explicitName, names.peerComment)
            } else if (!Validation.hasError(issues)) {
                if (wireguard.private_key.isBlank()) {
                    issues.add(parserError(vtr(R.string.validation_import_wg_no_private_key), "PrivateKey"))
                }
                if (wireguard.peer.public_key.isBlank()) {
                    issues.add(parserError(vtr(R.string.validation_import_wg_no_public_key), "PublicKey"))
                }
            }
            accept(wireguard, parsed, issues) {
                namedFileSource(vtr(R.string.validation_import_kind_wireguard), if (parsed) wireguard.name else overrideName)
            }
        }

        /**
         * Parser::openVpnFile (SubscriptionParser.cpp): [fallbackName] is set before the parse, so the config's friendly
         * name overrides it and the server host only fills an empty one.
         */
        private fun openVpnFile(text: String, fallbackName: String) {
            val problems = ArrayList<String>()
            val openVpn = OpenVpn()
            openVpn.name = fallbackName
            val issues = ArrayList<Issue>()
            val ok = guarded(issues) { openVpn.parseOvpnConfig(text, problems) }
            appendImporterNotes(issues, problems, ok)
            accept(openVpn, ok, issues) { namedFileSource(vtr(R.string.validation_import_kind_openvpn), openVpn.name) }
        }

        /** The XML half of Parser::openConnectProfile (SubscriptionParser.cpp). */
        private fun anyConnectFile(text: String) {
            val problems = ArrayList<String>()
            val kind = vtr(R.string.validation_import_kind_openconnect)
            val hosts = ArrayList<OpenConnect>()
            val issues = ArrayList<Issue>()
            val ok = guarded(issues) { OpenConnect.parseAnyConnectXml(text, hosts, problems) }
            appendImporterNotes(issues, problems, ok)
            if (!ok) {
                if (!Validation.hasError(issues)) issues.add(parserError(vtr(R.string.validation_import_unparsed)))
                reportDocument(kind, issues)
                return
            }
            if (issues.isNotEmpty()) reportDocument(kind, issues)
            for (host in hosts) accept(host, true, ArrayList()) { namedFileSource(kind, host.name) }
        }

        /** Parser::openConnectProfile (SubscriptionParser.cpp); [fallbackName] as in [openVpnFile]. */
        private fun openConnectProfile(arguments: List<String>, fallbackName: String) {
            val problems = ArrayList<String>()
            val kind = vtr(R.string.validation_import_kind_openconnect)
            val openConnect = OpenConnect()
            openConnect.name = fallbackName
            val issues = ArrayList<Issue>()
            val ok = guarded(issues) { openConnect.parseArguments(arguments, problems) }
            appendImporterNotes(issues, problems, ok)
            accept(openConnect, ok, issues) { namedFileSource(kind, openConnect.name) }
        }

        /**
         * Parser::link (SubscriptionParser.cpp): comments and short lines are skipped, json:// and throne://add/ carry
         * JSON, vless:// goes to xrayvless when [OutboundFactory.useXrayVless] says so, everything else follows the
         * scheme table. [overrideName] only reaches a link of a wireguard scheme.
         */
        private fun link(line: String, depth: Int, overrideName: String) {
            try {
                linkBody(line, depth, overrideName)
            } catch (e: Exception) {
                report({ linkSource(line, null) }, false, listOf(parserError(unreadable(e))))
            }
        }

        private fun linkBody(line: String, depth: Int, overrideName: String) {
            if (line.startsWith("//") || line.startsWith("#") || line.length < 2) return
            if (line.startsWith("json://")) {
                jsonLink(line, false)
                return
            }
            if (line.startsWith("throne://add/", ignoreCase = true)) {
                jsonLink(line, true)
                return
            }
            if (line.startsWith("vpn://", ignoreCase = true)) {
                vpnLink(line, depth)
                return
            }
            val profileType = Protocols.forLink(line)?.id
            if (profileType == null) {
                if (isRoutingLink(line)) return
                val wrapped = unwrapSubscriptionLink(line)
                if (!wrapped.none) {
                    val message = wrapped.refusal.ifEmpty { vtr(R.string.validation_import_wrapped_link) }
                    val linked = if (wrapped.url.isNotEmpty()) listOf(LinkedSubscription(wrapped.name, wrapped.url)) else emptyList()
                    reportDocument(linkSource(line, null), listOf(parserWarning(message)), linked)
                    return
                }
                val written = linkScheme(line)
                if (written.isNotEmpty()) {
                    val lower = written.lowercase()
                    val known = lower == "json" || Protocols.forLink("$lower://") != null
                    val message = if (known) vtr(R.string.validation_import_link_lowercase, lower, written)
                    else vtr(R.string.validation_import_link_unsupported, written)
                    report({ linkSource(line, null) }, false, listOf(parserWarning(message)))
                }
                return
            }
            if (offerAddresses && depth > 0) {
                webAddress(line)?.let {
                    reportDocument(linkSource(line, null), listOf(parserWarning(vtr(R.string.validation_import_web_address))), listOf(it))
                    return
                }
            }
            val outbound = if (line.startsWith("vless://") && OutboundFactory.useXrayVless(line, preference)) {
                OutboundFactory.newByType("xrayvless")
            } else if (line.startsWith("dnst://") && DnsTunnels.linkTransport(line) == "masterdns") {
                OutboundFactory.newByType("masterdns")
            } else if (profileType == "masque" && MasqueClient.isGenericLink(line)) {
                OutboundFactory.newByType("masque-client")
            } else {
                OutboundFactory.newByType(profileType)
            }
            // Go splits the user-info at the last '@', LinkParser at the first; the DNS tunnel links are parsed by hand.
            val parseText = if (profileType == "dnstt" || profileType == "masterdns") line else LinkParser.escapeUserInfoAts(line)
            val issues = ArrayList<Issue>()
            val parsed = ParseDiag.scoped(issues) { outbound.parseFromLink(parseText) }
            if (parsed && profileType == "wireguard") setNameIfEmpty(outbound, overrideName)
            // A refused TrustTunnel deep link may still name its subscription, which the report offers to add.
            val linked = ArrayList<LinkedSubscription>()
            if (!parsed && profileType == "trusttunnel") {
                val url = TrustTunnel.deepLinkSubscription(line)
                if (url.isNotEmpty()) linked.add(LinkedSubscription(outbound.name.trim(), url))
            }
            accept(outbound, parsed, issues, linked) { linkSource(line, outbound) }
        }

        /** Parser::jsonLink (SubscriptionParser.cpp): `throne://add/<base64 of ExportToJson>` or `json://#<base64url>`. */
        private fun jsonLink(str: String, throneAdd: Boolean) {
            var type = ""
            var name = ""
            val source = {
                val label = StringBuilder(if (throneAdd) "throne://add/" else "json://").append(type)
                val shown = elide(name)
                if (shown.isNotEmpty()) label.append(" #").append(shown)
                label.toString()
            }
            fun damaged(message: String) = report(source, false, listOf(parserError(message)))

            val url = LinkParser.parse(str)
            if (!url.isValid) {
                damaged(vtr(R.string.validation_import_link_damaged_url))
                return
            }
            val dataBytes = if (throneAdd) Base64Strict.decodeAny(url.path.drop(1)) else Base64Strict.decode(url.fragment ?: "", urlSafe = true)
            if (dataBytes == null || dataBytes.isEmpty()) {
                damaged(vtr(R.string.validation_import_link_damaged_base64))
                return
            }
            val data = JsonInput.parseObject(dataBytes)
            if (data.isEmpty()) {
                damaged(vtr(R.string.validation_import_link_damaged_object))
                return
            }
            name = data.string("tag")
            val outbound: Outbound
            if (isXrayOutbound(data)) {
                type = "xray" + data.string("protocol")
                outbound = OutboundFactory.newByType(type)
            } else {
                type = data.string("type")
                val refusal = Protocols.find(type)?.refusal ?: 0
                if (refusal != 0) {
                    damaged(vtr(refusal))
                    return
                }
                outbound = OutboundFactory.newByType(type)
            }
            if (outbound.invalid) {
                damaged(if (type.isEmpty()) vtr(R.string.validation_import_missing_type) else vtr(R.string.validation_import_unsupported_type, type))
                return
            }
            val issues = ArrayList<Issue>()
            val parsed = ParseDiag.scoped(issues) { outbound.parseFromJson(data) }
            accept(outbound, parsed, issues, source)
        }

        /**
         * Parser::vpnLink (SubscriptionParser.cpp), the AmneziaVPN share link: base64 (standard, then url-safe),
         * optionally Qt-compressed, holding either the `containers` JSON (each protocol's `last_config` carries a
         * config document) or a config document itself. The #fragment, else the export's `description` or `name`,
         * becomes the name of the WireGuard profiles inside.
         */
        private fun vpnLink(line: String, depth: Int) {
            var raw = line.substring(6)
            var fragmentName = ""
            val fragment = raw.indexOf('#')
            if (fragment != -1) {
                fragmentName = LinkCodec.decodeFully(raw.substring(fragment + 1)).trim()
                raw = raw.substring(0, fragment)
            }
            val source = { namedFileSource("vpn://", fragmentName) }
            raw = LinkCodec.decodeFully(raw)
            val decoded = Base64Strict.decodeAny(raw)?.takeIf { it.isNotEmpty() }
            if (decoded == null) {
                report(source, false, listOf(parserError(vtr(R.string.validation_import_vpn_undecodable))))
                return
            }
            val data = uncompressVpnPayload(decoded) ?: decoded

            val text = String(data, Charsets.UTF_8)
            val trimmed = Scan.trim(text)
            var doc: JsonObject? = null
            // A JSON payload is the export itself, so a broken one reports why instead of being read as a config.
            if (trimmed.startsWith("{")) {
                val parsed = JsonInput.parse(Scan.trim(data))
                if (parsed.value == null) {
                    report(source, false, listOf(parserError(jsonSyntaxMessage(trimmed, parsed))))
                    return
                }
                doc = parsed.value as JsonObject
            }
            val before = produced.size
            val reportedBefore = reports.size
            if (doc != null && doc.contains("containers")) {
                var jsonName = doc.string("description").trim()
                if (jsonName.isEmpty()) jsonName = doc.string("name").trim()
                val targetName = fragmentName.ifEmpty { jsonName }

                val entries = ArrayList<VpnConfigEntry>()
                var wgCount = 0

                for (container in doc.array("containers")) {
                    val containerObj = container as? JsonObject ?: continue
                    val containerType = containerObj.string("container").trim()

                    for (key in containerObj.sortedKeys()) {
                        val protoObj = containerObj[key] as? JsonObject ?: continue
                        var conf = ""
                        var settings = JsonObject()
                        when (val lastConfig = protoObj["last_config"]) {
                            is String -> {
                                settings = JsonInput.parseObject(lastConfig)
                                conf = if (settings.contains("config")) settings.string("config") else lastConfig
                            }

                            is JsonObject -> {
                                settings = lastConfig
                                conf = settings.string("config")
                            }
                        }
                        if (conf.isEmpty()) continue

                        val isWireGuard = hasWireGuardSections(conf)
                        if (isWireGuard) {
                            conf = withLastConfigMtu(conf, settings["mtu"])
                            wgCount++
                        }
                        entries.add(VpnConfigEntry(conf, containerType, isWireGuard))
                    }
                }

                for (e in entries) {
                    // Several WireGuard confs in one export would share a single name, so each is tagged with its container type.
                    var name = targetName
                    if (e.isWireGuard && wgCount > 1 && name.isNotEmpty() && e.containerType.isNotEmpty()) {
                        name += " (" + e.containerType + ")"
                    }
                    document(e.conf, allowBase64 = false, needParse = true, depth = depth + 1, overrideName = name)
                }
            } else {
                document(text, allowBase64 = false, needParse = true, depth = depth + 1, overrideName = fragmentName)
            }
            // Inner items that failed already said why.
            if (produced.size == before && reports.size == reportedBefore) {
                report(source, false, listOf(parserError(vtr(R.string.validation_import_vpn_empty))))
            }
        }

        /**
         * uncompressVpnPayload (SubscriptionParser.cpp): qUncompress data (4-byte big-endian size, then a zlib
         * stream) after validating the header; null when it is not such data.
         */
        private fun uncompressVpnPayload(data: ByteArray): ByteArray? {
            if (data.size < 6) return null
            val expected = ((data[0].toLong() and 0xFF) shl 24) or ((data[1].toLong() and 0xFF) shl 16) or
                ((data[2].toLong() and 0xFF) shl 8) or (data[3].toLong() and 0xFF)
            val cmf = data[4].toInt() and 0xFF
            val flg = data[5].toInt() and 0xFF
            if (expected == 0L || expected > MAX_VPN_PAYLOAD || (cmf and 0x0F) != 8 || ((cmf shl 8) or flg) % 31 != 0) {
                return null
            }
            val inflater = Inflater()
            return try {
                inflater.setInput(data, 4, data.size - 4)
                val out = ByteArrayOutputStream(minOf(expected, 1L shl 20).toInt())
                val buffer = ByteArray(64 * 1024)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buffer)
                    if (n == 0 && !inflater.finished()) return null
                    out.write(buffer, 0, n)
                    if (out.size() > MAX_VPN_PAYLOAD) return null
                }
                out.toByteArray()
            } catch (e: Exception) {
                null
            } finally {
                inflater.end()
            }
        }

        /** looksLikeOvpnConfig (SubscriptionParser.cpp:181-198). */
        private fun looksLikeOvpnConfig(text: String): Boolean {
            var hasRemote = false
            var hasClientMarker = false
            Scan.forEachLine(text) { raw ->
                when (Scan.trim(raw).substringBefore(' ').substringBefore('\t')) {
                    "remote", "<ca>", "<tls-auth>", "<tls-crypt>", "<tls-crypt-v2>", "<secret>" -> hasRemote = true
                    "client", "tls-client", "dev", "dev-type", "proto" -> hasClientMarker = true
                }
                !(hasRemote && hasClientMarker)
            }
            return hasRemote && hasClientMarker
        }
    }

    /** Links [Parser.link] reads that are no protocol's own. */
    private val OTHER_LINKS = setOf("json", "vpn", "throne")

    /** A quoted key has its line for itself in YAML; beside a value it belongs to JSON, which may be one item of several. */
    private val CLASH_LIST = Regex("""(?:proxies|proxy-providers):|^["'](?:proxies|proxy-providers)["']:[ \t]*$""")

    /** A '#' starts a comment or a link's name, where these words say nothing about the text. */
    private fun looksLikeClash(text: String): Boolean = text.lineSequence().any { CLASH_LIST.containsMatchIn(it.substringBefore('#')) }

    /** hasWireGuardSections (SubscriptionParser.cpp): shared by document and vpnLink so both agree on what a WireGuard conf is. */
    private fun hasWireGuardSections(text: String): Boolean {
        var iface = false
        var peer = false
        var at = text.indexOf('[')
        while (at >= 0 && !(iface && peer)) {
            iface = iface || Scan.startsWithNoCase(text, at, "[interface]")
            peer = peer || Scan.startsWithNoCase(text, at, "[peer]")
            at = text.indexOf('[', at + 1)
        }
        return iface && peer
    }

    /**
     * withLastConfigMtu (SubscriptionParser.cpp): AmneziaVPN keeps the MTU in last_config's `mtu` (a string in its
     * exports), not in the INI it carries; the INI gets it as `MTU = <mtu>` after [Interface] unless it has one.
     */
    private fun withLastConfigMtu(conf: String, mtuValue: Any?): String {
        val mtu = if (mtuValue is String) QtStrings.toInt(mtuValue) else JsonValues.toInt(mtuValue)
        if (mtu <= 0) return conf
        val lines = conf.split('\n').toMutableList()
        var interfaceLine = -1
        for ((i, raw) in lines.withIndex()) {
            val comment = raw.indexOf('#')
            val line = QtStrings.trimmed(if (comment < 0) raw else raw.substring(0, comment))
            if (interfaceLine < 0 && line.equals("[Interface]", ignoreCase = true)) interfaceLine = i
            val eq = line.indexOf('=')
            if (eq > 0 && QtStrings.trimmed(line.substring(0, eq)).equals("MTU", ignoreCase = true)) return conf
        }
        if (interfaceLine < 0) return conf
        lines.add(interfaceLine + 1, "MTU = $mtu")
        return lines.joinToString("\n")
    }

    // PCRE2's \s and \w spelled out: Unicode-wide where the desktop sets UseUnicodePropertiesOption, ASCII elsewhere.
    // java.util.regex (ASCII by default) and Android's ICU engine (Unicode) would each get one of them wrong.
    private val WG_NAME_SEPARATOR = Regex("""[\p{Z}\t\n\u000B\f\r\u0085_\-.:]+""")
    private val WG_COMMENT_MARKERS = Regex("""^[#;\p{Z}\t\n\u000B\f\r\u0085]+""")
    private val WG_DIRECTIVE = Regex("""^[A-Za-z0-9_]+[ \t\n\u000B\f\r]*=""")
    private val WG_EXPLICIT_NAME = Regex("""^(?:name|remarks?)[ \t\n\u000B\f\r]*[:=][ \t\n\u000B\f\r]*(.+)$""", RegexOption.IGNORE_CASE)
    private val WG_GENERIC_WORDS = setOf("peer", "server", "wireguard", "configuration", "config", "interface", "client", "wg")

    /**
     * looksLikeName (SubscriptionParser.cpp:108-121): filters dividers and boilerplate headers ("# WireGuard
     * configuration", "# Peer 1") so only a real node name can become a profile name.
     */
    private fun looksLikeName(comment: String): Boolean {
        // QChar::isLetterOrNumber covers every L* and N* category; Char.isLetterOrDigit stops at Nd
        if (comment.none { it.category.code[0] in "LN" }) return false
        for (word in comment.lowercase().split(WG_NAME_SEPARATOR)) {
            val w = word.trimEnd { it.isDigit() }
            if (w.isEmpty()) continue
            if (w !in WG_GENERIC_WORDS) return true
        }
        return false
    }

    /** WireGuardNames (SubscriptionParser.cpp:123-126). */
    private class WireGuardNames {
        var explicitName = ""
        var peerComment = ""
    }

    /**
     * extractWireGuardNames (SubscriptionParser.cpp:128-163): an explicit `name`/`remark(s)` comment, and the comment
     * directly above the last `[Peer]`. Any blank or config line in between drops that comment, so `[Interface]`
     * comments cannot leak in.
     */
    private fun extractWireGuardNames(text: String): WireGuardNames {
        val out = WireGuardNames()
        var lastComment = ""

        Scan.forEachLine(text) { raw ->
            val line = Scan.trim(raw)
            val isComment = line.isNotEmpty() && (line[0] == '#' || line[0] == ';')
            if (!isComment) {
                // Assigned on every [Peer]: the name comes from the last peer, the one WireGuard.parseFromLink keeps.
                if (line.startsWith("[peer]", ignoreCase = true)) out.peerComment = lastComment
                lastComment = ""
                return@forEachLine true
            }

            val comment = WG_COMMENT_MARKERS.replace(line, "").trim()

            if (out.explicitName.isEmpty()) {
                WG_EXPLICIT_NAME.find(comment)?.let { out.explicitName = it.groupValues[1].trim() }
            }

            // Commented-out options such as "# DNS = 1.1.1.1" are not names.
            lastComment = if (!WG_DIRECTIVE.containsMatchIn(comment) && looksLikeName(comment)) comment else ""
            true
        }

        return out
    }

    /**
     * setNameIfEmpty (SubscriptionParser.cpp:165-175): candidates in priority order; a name the link parse already
     * read from a #fragment is never overwritten.
     */
    private fun setNameIfEmpty(outbound: Outbound, vararg candidates: String) {
        if (outbound.name.trim().isNotEmpty()) return
        for (c in candidates) {
            val t = c.trim()
            if (t.isNotEmpty()) {
                outbound.name = t
                return
            }
        }
    }

    /** ConfigEntry of Parser::vpnLink (SubscriptionParser.cpp:669-673): one config document of a `containers` export. */
    private class VpnConfigEntry(val conf: String, val containerType: String, val isWireGuard: Boolean)

    /** Subscription::scan (include/configs/sub/SubscriptionScan.hpp) on strings. */
    internal object Scan {
        private fun isSpace(c: Char): Boolean =
            c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C'

        /** Of either alphabet. */
        private fun isBase64Char(c: Char): Boolean =
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' || c == '-' || c == '_' || c == '='

        /** scan::trim: ASCII whitespace and NBSP on both ends, a BOM at the front. */
        fun trim(s: String): String {
            var start = 0
            var end = s.length
            while (start < end) {
                val c = s[start]
                if (isSpace(c) || c == '\u00A0' || c == '\uFEFF') start++ else break
            }
            while (end > start) {
                val c = s[end - 1]
                if (isSpace(c) || c == '\u00A0') end-- else break
            }
            return s.substring(start, end)
        }

        /** scan::trim on raw bytes, which may hold malformed UTF-8 that a String would replace. */
        fun trim(b: ByteArray): ByteArray {
            fun space(i: Int) = isSpace((b[i].toInt() and 0xFF).toChar())
            fun nbsp(i: Int) = b[i] == 0xC2.toByte() && b[i + 1] == 0xA0.toByte()
            var start = 0
            var end = b.size
            while (true) {
                start += when {
                    start < end && space(start) -> 1
                    end - start >= 2 && nbsp(start) -> 2
                    end - start >= 3 && b[start] == 0xEF.toByte() && b[start + 1] == 0xBB.toByte() && b[start + 2] == 0xBF.toByte() -> 3
                    else -> break
                }
            }
            while (true) {
                end -= when {
                    end > start && space(end - 1) -> 1
                    end - start >= 2 && nbsp(end - 2) -> 2
                    else -> break
                }
            }
            return b.copyOfRange(start, end)
        }

        /** scan::startsWithNoCase at [offset]: only ASCII letters fold, unlike Kotlin's ignoreCase. */
        fun startsWithNoCase(s: String, offset: Int, lowerPrefix: String): Boolean {
            if (s.length - offset < lowerPrefix.length) return false
            for (i in lowerPrefix.indices) {
                var c = s[offset + i]
                if (c in 'A'..'Z') c += 'a' - 'A'
                if (c != lowerPrefix[i]) return false
            }
            return true
        }

        /** scan::matchingClose: the index of the bracket closing the one at [open], honouring JSON string escapes; -1 when unbalanced. */
        fun matchingClose(s: String, open: Int): Int {
            var depth = 0
            var inString = false
            var escaped = false
            var i = open
            while (i < s.length) {
                val c = s[i]
                if (inString) {
                    when {
                        escaped -> escaped = false
                        c == '\\' -> escaped = true
                        c == '"' -> inString = false
                    }
                } else if (c == '"') {
                    inString = true
                } else if (c == '{' || c == '[') {
                    depth++
                } else if (c == '}' || c == ']') {
                    if (--depth == 0) return i
                }
                i++
            }
            return -1
        }

        /**
         * scan::stripJsonComments: `//` and `/* */` comments outside JSON strings, as sing-box and Xray skip them. Each
         * code point of a comment becomes one space and line breaks stay, so both apps give the same text and lines.
         */
        fun stripJsonComments(s: String): String {
            if (s.indexOf('/') < 0) return s
            val out = StringBuilder(s.length)
            var inString = false
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (inString) {
                    out.append(c)
                    if (c == '\\' && i + 1 < s.length) out.append(s[++i]) else if (c == '"') inString = false
                    i++
                    continue
                }
                if (c == '/' && i + 1 < s.length && (s[i + 1] == '/' || s[i + 1] == '*')) {
                    val block = s[i + 1] == '*'
                    val found = if (block) s.indexOf("*/", i + 2) else s.indexOf('\n', i + 2)
                    val end = if (found < 0) s.length else if (block) found + 2 else found
                    for (j in i until end) {
                        val ch = s[j]
                        if (ch == '\n' || ch == '\r') out.append(ch)
                        else if (!(Character.isLowSurrogate(ch) && j > i && Character.isHighSurrogate(s[j - 1]))) out.append(' ')
                    }
                    i = end
                    continue
                }
                if (c == '"') inString = true
                out.append(c)
                i++
            }
            return out.toString()
        }

        /** scan::forEachLine: the segments of QString::split('\n'); [fn] returns false to stop. */
        fun forEachLine(s: String, fn: (String) -> Boolean) {
            var idx = 0
            while (true) {
                val nl = s.indexOf('\n', idx)
                if (nl < 0) {
                    fn(s.substring(idx))
                    return
                }
                if (!fn(s.substring(idx, nl))) return
                idx = nl + 1
            }
        }

        /** scan::forEachItem: one item per line, except that a line opening a bracket yields the whole balanced block. */
        fun forEachItem(s: String, fn: (String) -> Unit) {
            val n = s.length
            var idx = 0
            while (idx < n) {
                if (s[idx] == '\n') {
                    idx++
                    continue
                }
                if (s[idx] == '{' || s[idx] == '[') {
                    val end = matchingClose(s, idx)
                    if (end >= 0) {
                        fn(s.substring(idx, end + 1))
                        idx = end + 1
                        continue
                    }
                }
                var nl = s.indexOf('\n', idx)
                if (nl < 0) nl = n
                fn(s.substring(idx, nl))
                idx = nl + 1
            }
        }

        /** What a subscription or file holds: [text] itself, or what it says when it is one base64 blob, wrapped or not. */
        fun plainBody(text: String): String {
            val body = trim(text)
            return decodeBase64(body)
                ?: (if (looksLikeWrappedBase64(body)) decodeBase64(body.filterNot { isSpace(it) || it == '=' }) else null)
                ?: body
        }

        /**
         * scan::looksLikeWrappedBase64: one blob wrapped at a fixed column, as `base64` and MIME emit it. Padding before
         * the last line, or whole links in every line, show several blobs that happen to have the same length.
         */
        private fun looksLikeWrappedBase64(s: String): Boolean {
            var width = 0
            var lines = 0
            var sawShort = false
            var padded = false
            var links = true
            var ok = true
            forEachLine(s) { raw ->
                var line = raw
                while (line.isNotEmpty() && isSpace(line[line.length - 1])) line = line.substring(0, line.length - 1)
                if (line.isEmpty()) return@forEachLine true
                if (padded || !line.all { isBase64Char(it) }) {
                    ok = false
                    return@forEachLine false
                }
                padded = line.endsWith('=')
                links = links && trim(decodeBase64(line).orEmpty()).let { own ->
                    val (first, last) = own.substringBefore('\n') to own.substringAfterLast('\n')
                    (DETAIL.containsMatchIn(first) || linkScheme(first).isNotEmpty()) &&
                        (last.startsWith('#') || last.startsWith("//") || linkScheme(last).isNotEmpty())
                }
                lines++
                if (width == 0) {
                    width = line.length
                    return@forEachLine true
                }
                if (line.length > width || sawShort) {
                    ok = false
                    return@forEachLine false
                }
                if (line.length < width) sawShort = true
                true
            }
            return ok && !links && lines >= 2 && width % 4 == 0
        }

        /** What a list says about itself, as "#profile-title: Name" or "# Name"; a line that starts with "#Name" goes on with a link. */
        private val DETAIL = Regex("^(?:#|//)(?:[a-z-]+:| )")

        /** scan::decodeBase64 (AbortOnBase64DecodingErrors) in either alphabet: null when [s] is no base64 or empty. */
        fun decodeBase64(s: String): String? =
            if (s.all { isBase64Char(it) }) Base64Strict.decodeAny(s)?.takeIf { it.isNotEmpty() }?.toString(Charsets.UTF_8) else null
    }
}
