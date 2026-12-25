package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.SecurityLevel
import io.nekohasekai.sagernet.outbound.common.XrayMultiplex
import io.nekohasekai.sagernet.outbound.common.XrayStreamSetting
import io.nekohasekai.sagernet.outbound.common.normalizeXrayNetwork
import io.nekohasekai.sagernet.outbound.common.stripXrayDialerState
import io.nekohasekai.sagernet.outbound.common.stripXrayFinalmaskKeyLog
import io.nekohasekai.sagernet.outbound.common.withXrayDownloadLeg
import io.nekohasekai.sagernet.outbound.common.xrayDownloadLeg
import io.nekohasekai.sagernet.outbound.common.xrayTlsPinsPeer
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.link.Base64Strict
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.link.LinkBuilder
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.acceptOptional
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.vtr

/** xrayFlows (xrayVless.h). */
val xrayFlows = listOf("xtls-rprx-vision", "xtls-rprx-vision-udp443")

/** The Checks of xrayVless.h. */
object XrayVlessChecks {
    /**
     * "none" or mlkem768x25519plus.<native|xorpub|random>.<1rtt|0rtt>.<padding>.<keys>. Also runs the key and padding checks
     * Xray leaves to outbound start, where one bad string fails the whole instance (Throne #2165).
     */
    @JvmStatic
    fun xrayVlessEncryption(encryption: String): String {
        if (encryption.isEmpty()) return vtr(R.string.validation_xray_vless_encryption_none)
        if (encryption == "none") return ""
        val parts = encryption.split('.')
        if (parts.size < 4 || parts[0] != "mlkem768x25519plus") return vtr(R.string.validation_xray_vless_encryption_format)
        if (parts[1] != "native" && parts[1] != "xorpub" && parts[1] != "random") return vtr(R.string.validation_xray_vless_encryption_mode)
        if (parts[2] != "1rtt" && parts[2] != "0rtt") return vtr(R.string.validation_xray_vless_encryption_rtt)
        // Parts under 20 characters are padding; Xray cuts their total length off the front, so they must lead.
        val padding = ArrayList<String>()
        var keys = 0
        for (i in 3 until parts.size) {
            if (parts[i].length < 20) {
                if (keys > 0) return vtr(R.string.validation_xray_vless_encryption_padding_order)
                padding.add(parts[i])
                continue
            }
            keys++
            if (Validation.base64Key(parts[i], 32, true, false).isEmpty()) continue
            if (Validation.base64Key(parts[i], 1184, true, false).isNotEmpty()) return vtr(R.string.validation_xray_vless_encryption_key)
            if (!mlkem768KeyValid(Base64Strict.decode(parts[i].trim(), urlSafe = true))) return vtr(R.string.validation_xray_vless_encryption_mlkem)
        }
        if (keys == 0) return vtr(R.string.validation_xray_vless_encryption_no_key)
        return xrayVlessPaddingProblem(padding)
    }

    /** FIPS 203 modulus check, as Go's mlkem.NewEncapsulationKey768: the first 1152 bytes pack 768 12-bit coefficients, each below q. */
    private fun mlkem768KeyValid(key: ByteArray?): Boolean {
        val q = 3329
        if (key == null || key.size != 1184) return false
        for (i in 0 until 1152 step 3) {
            val b0 = key[i].toInt() and 0xFF
            val b1 = key[i + 1].toInt() and 0xFF
            val b2 = key[i + 2].toInt() and 0xFF
            if ((b0 or ((b1 and 0x0F) shl 8)) >= q || ((b1 shr 4) or (b2 shl 4)) >= q) return false
        }
        return true
    }

    /** strconv.Atoi: digits with an optional sign, and '-' is the separator here. */
    private fun xrayPaddingNumber(text: String): Long? {
        val digits = text.removePrefix("+")
        if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
        return digits.toLongOrNull()
    }

    /** Xray's ParsePadding: parts alternate chance-min-max lengths and gaps; only lengths count toward the cap. */
    private fun xrayVlessPaddingProblem(padding: List<String>): String {
        val maxTotal = 18L + 65535L
        var total = 0L
        for ((i, part) in padding.withIndex()) {
            val fields = part.split('-')
            val y = LongArray(3)
            for (j in 0 until 3) {
                y[j] = fields.getOrNull(j)?.let { xrayPaddingNumber(it) } ?: return vtr(R.string.validation_xray_vless_padding_format)
            }
            if (i == 0 && (y[0] < 100 || y[1] < 18 + 17 || y[2] < 18 + 17)) return vtr(R.string.validation_xray_vless_padding_first)
            if (i % 2 == 0) total = minOf(total + minOf(maxOf(y[1], y[2]), maxTotal + 1), maxTotal + 1)
        }
        if (total > maxTotal) return vtr(R.string.validation_xray_vless_padding_total)
        return ""
    }

    /** Without VLESS encryption, Vision needs TLS or REALITY directly on the raw network, so [network] is "http" with an HTTP header between them. */
    @JvmStatic
    fun xrayVlessVision(flow: String, encryption: String, network: String, security: String): String {
        if (!flow.startsWith("xtls-rprx-vision") || XrayVless.isVlessEncrypted(encryption)) return ""
        val normalized = normalizeXrayNetwork(network)
        if ((normalized.isEmpty() || normalized == "raw") && (security == "tls" || security == "reality")) return ""
        return vtr(R.string.validation_xray_vless_vision)
    }

    /** Xray runs XDRIVE only for VLESS with encryption and no flow. */
    @JvmStatic
    fun xrayXDriveEncryption(encryption: String, network: String): String {
        if (normalizeXrayNetwork(network.trim()) != "xdrive" || XrayVless.isVlessEncrypted(encryption.trim())) return ""
        return vtr(R.string.validation_xray_xdrive_encryption)
    }

    @JvmStatic
    fun xrayXDriveFlow(flow: String, network: String): String {
        val f = flow.trim()
        if (normalizeXrayNetwork(network.trim()) != "xdrive" || f.isEmpty() || f.equals("none", ignoreCase = true)) return ""
        return vtr(R.string.validation_xray_xdrive_flow)
    }

    /** A warning for Mux Off, which Xray overrides on XDRIVE; [muxState] as XrayMultiplex.getMuxState(): 0 Keep Default, 1 On, 2 Off, 3 Custom. */
    @JvmStatic
    fun xrayXDriveMux(muxState: Int, network: String): String {
        if (normalizeXrayNetwork(network.trim()) != "xdrive" || muxState != 2) return ""
        return vtr(R.string.validation_xray_xdrive_mux)
    }

    /** A warning for TCP muxed over XHTTP; [multiplex] as XrayMuxSettings.build(). */
    @JvmStatic
    fun xrayXHTTPMux(multiplex: JsonObject, network: String): String {
        if (normalizeXrayNetwork(network.trim()) != "xhttp" || multiplex.int("maxInnerConns") <= 0) return ""
        return vtr(R.string.validation_xray_xhttp_mux)
    }
}

/**
 * xrayVless (include/configs/outbounds/xrayVless.h, src/configs/outbounds/xrayVless.cpp): the Xray-core VLESS
 * outbound. Its JSON is the Xray outbound shape (`protocol`, `settings`, `streamSettings`, `mux`), never a
 * sing-box `type` object; [build] only yields the dummy the desktop uses for config validation, the real hop
 * is [buildXray] (the generator adds `tag` and the dialer proxy).
 */
class XrayVless : Outbound("xrayvless") {
    @JvmField var uuid: String = ""
    @JvmField var encryption: String = "none"
    @JvmField var flow: String = ""
    @JvmField var streamSetting: XrayStreamSetting = XrayStreamSetting()
    @JvmField var multiplex: XrayMultiplex = XrayMultiplex()

    override fun isXray(): Boolean = true
    override fun hasXrayStream(): Boolean = true
    override fun getXrayStream(): XrayStreamSetting = streamSetting

    /** xrayVless::ParseFromClash. */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "vless" || proxy.reportTlsWrapper("VLESS")) return false
        baseParseFromClash(proxy)
        uuid = proxy.string("uuid")
        val clashFlow = proxy.string("flow")
        if (clashFlow.isNotEmpty()) flow = importFlow(clashFlow)
        val clashEncryption = proxy.string("encryption")
        if (clashEncryption.isNotEmpty()) encryption = importEncryption(clashEncryption)
        streamSetting.parseFromClash(proxy)
        multiplex.parseFromClash(proxy)
        dropUnusableFlow()
        return true
    }

    /** xrayVless::ParseFromLink: a network the Xray stream refuses drops the link. */
    override fun parseFromLink(link: String): Boolean {
        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        val q = url.query
        super.parseFromLink(url)
        uuid = url.userName
        if (serverPort == 0) serverPort = 443
        encryption = importEncryption(q.valueOr("encryption", "none"))
        flow = importFlow(q.valueFully("flow"))
        if (!streamSetting.parseFromLink(url)) return false
        streamSetting.nameFromLinkHost(server).let { if (it.isNotEmpty()) streamSetting.tls.serverName = it }
        multiplex.parseFromLink(url)
        dropUnusableFlow()
        return !(uuid.isEmpty() || server.isEmpty())
    }

    /**
     * xrayVless::ParseFromJson on the flat `settings` object (no base parse: no dial fields). A real Xray outbound with
     * `settings.vnext` is flattened first the way the desktop subscription parser does before calling this
     * ([normalizeForParse]). False when the stream does not parse, so the importer keeps a lossless custom Xray
     * outbound; the DB loader ignores the result.
     */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("protocol") != "vless") return false
        val source = normalizeForParse(obj) ?: obj
        if (source.contains("tag")) name = source.string("tag")
        val settings = source.obj("settings")
        if (settings.isNotEmpty()) {
            if (settings.contains("address")) server = Hosts.toAceHost(settings.string("address"))
            if (settings.contains("port")) serverPort = settings.int("port")
            if (settings.contains("flow")) flow = settings.string("flow")
            if (settings.contains("id")) uuid = settings.string("id")
            if (settings.contains("encryption")) encryption = settings.string("encryption")
        }
        var streamParsed = true
        val stream = source.obj("streamSettings")
        if (stream.isNotEmpty()) streamParsed = streamSetting.parseFromJson(stream)
        // Moved, not copied: a cleared bind interface must not come back from sockopt.
        val iface = streamSetting.sockopt.remove("interface") as? String ?: ""
        if (iface.isNotEmpty()) dial.bind_interface = iface
        val mux = source.obj("mux")
        if (mux.isNotEmpty()) multiplex.parseFromJson(mux)
        // Xray now reads only settings.multiplex and ignores the old top-level mux, which stays Throne's storage.
        (settings["multiplex"] as? JsonObject)?.let { multiplex.parseFromMultiplex(it) }
        if (ParseDiag.active()) {
            flow = importFlow(flow)
            encryption = importEncryption(encryption)
            dropUnusableFlow()
        }
        return streamParsed
    }

    /**
     * xrayVless::ExportToLink: bind_interface is the one dial field Xray takes, and [parseFromLink] reads it back through
     * the base parse. '+' goes out as %2B so receivers don't decode it as a space.
     */
    override fun exportToLink(): String {
        // Callers fall back to exportJsonLink, which keeps the storage settings a vless:// link cannot carry.
        if (normalizeXrayNetwork(streamSetting.network) == "xdrive") return ""
        val url = LinkBuilder("vless")
        url.plusAsEscape = true
        // a uuid missing from the link or JSON is a null QString on the desktop, which adds no user-info
        if (uuid.isNotEmpty()) url.setUserName(uuid)
        url.host = server
        url.port = serverPort
        if (name.isNotEmpty()) url.fragment = name
        url.addQueryItem("encryption", encryption)
        if (flow.isNotEmpty()) url.addQueryItem("flow", flow)
        url.addQueryItems(streamSetting.exportToLink())
        // Without a name parseFromLink would take the host, while this profile uses the server address.
        if (streamSetting.nameFromLinkHost(server).isNotEmpty()) url.addQueryItem("sni", server)
        url.addQueryItems(multiplex.exportToLink())
        if (dial.bind_interface.isNotEmpty()) url.addQueryItem("bind_interface", dial.bind_interface)
        return url.build()
    }

    /** xrayVless::ExportToJson: Xray has no dial fields, so bind_interface travels as streamSettings.sockopt.interface. */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        if (name.isNotEmpty()) obj["tag"] = name
        obj["protocol"] = "vless"
        obj["settings"] = settingsJson()
        val streamObj = streamSetting.exportToJson()
        if (dial.bind_interface.isNotEmpty()) {
            val sockopt = streamObj.obj("sockopt").copy()
            sockopt["interface"] = dial.bind_interface
            streamObj["sockopt"] = sockopt
        }
        if (streamObj.isNotEmpty()) obj["streamSettings"] = streamObj
        val muxObj = multiplex.exportToJson()
        if (muxObj.isNotEmpty()) obj["mux"] = muxObj
        return obj
    }

    /** xrayVless::Build: the sing-box side placeholder (CheckConfig / IsValid only). */
    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "socks"
        obj["server"] = "127.0.0.1"
        return BuildResult(obj)
    }

    /** xrayVless::BuildXray without the bind interface or BindXrayDownloadLeg: binding is wired by the core. */
    override fun buildXray(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["protocol"] = "vless"
        val settings = settingsJson()
        val network = normalizeXrayNetwork(streamSetting.network)
        // Xray multiplexes XDRIVE even without settings.multiplex; Keep Default sends the preset there.
        val xdrive = network == "xdrive"
        // Each XDNS connection is its own mKCP session that opens a socket per resolver; Mux shares one. XHTTP pools
        // connections with its own XMUX, and Xray servers from 24.12 until VLESS Multiplex refuse TCP muxed over it.
        val muxObj = multiplex.buildMux(ctx, xdrive || streamSetting.isXdns() || (network != "xhttp" && ctx.xrayMuxDefaultOn))
        if (muxObj.isNotEmpty()) {
            // Xray refuses "skip" on XDRIVE, where no traffic may leave the mux.
            if (xdrive && muxObj.string("xudpProxyUDP443") == "skip") muxObj.remove("xudpProxyUDP443")
            settings["multiplex"] = muxObj
        }
        obj["settings"] = settings
        val stream = streamSetting.build(ctx, displayTypeAndName())
        if (!stream.ok) return BuildResult(JsonObject(), stream.error)
        if (stream.json.isNotEmpty()) obj["streamSettings"] = stream.json
        return BuildResult(obj)
    }

    /** xrayVless ExportToJson / BuildXray: address, port, id and encryption always; flow unless empty or "none". */
    private fun settingsJson(): JsonObject {
        val settings = JsonObject()
        settings["address"] = server
        settings["port"] = serverPort
        settings["id"] = uuid
        settings["encryption"] = encryption
        if (flow.isNotEmpty() && flow != "none") settings["flow"] = flow
        return settings
    }

    /** xrayVless.h. */
    override fun displayType(): String = "VLESS (Xray)"

    /** xrayVless::GetSecurity. */
    override fun security(): SecurityInfo {
        var info = super.security()
        val tls = streamSetting.tls
        if (streamSetting.security == "tls" && !xrayTlsPinsPeer(tls.pinnedPeerCertSha256, tls.verifyPeerCertByName)) {
            // Without a pin or names only the CA check stands, which allowInsecure and the global skip_cert turn off.
            info = if (tls.allowInsecure) info.copy(label = "Insecure TLS", level = SecurityLevel.Weak) else info.copy(caVerified = true)
        }
        // VLESS Encryption wraps the whole XHTTP connection and authenticates the server, so neither TLS nor the download leg can weaken it.
        if (isVlessEncrypted(encryption)) {
            if (info.level == SecurityLevel.None || info.level == SecurityLevel.Weak) info = info.copy(label = "Encrypted", level = SecurityLevel.Secure)
            return info.copy(caVerified = false)
        }
        if (normalizeXrayNetwork(streamSetting.network) != "xhttp") return info
        val stream = jsonObjectOf("network" to "xhttp", "xhttpSettings" to streamSetting.xhttp.exportToJson())
        return withXrayDownloadLeg(info, getAddress(), xrayDownloadLeg(jsonObjectOf("streamSettings" to stream)))
    }

    /** xrayVless::StripForeignState: the XHTTP download leg is a whole Xray stream kept as written, so it can carry a TLS key log and the source's dialer settings. */
    override fun stripForeignState(issues: MutableList<Issue>) {
        val download = streamSetting.xhttp.extra.obj("downloadSettings")
        stripXrayStreamKeyLog(download, "streamSettings.xhttpSettings.extra.downloadSettings.", issues)
        stripXrayDialerState(download)
        stripXrayFinalmaskKeyLog(streamSetting.finalmask, "streamSettings.finalmask.", issues)
    }

    /** xrayVless::Validate. */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Error, "id", Validation.xrayId(uuid))
        issues.addIssue(Severity.Error, "encryption", XrayVlessChecks.xrayVlessEncryption(encryption))
        issues.addIssue(Severity.Error, "flow", flowProblem(), flow)
        issues.addIssue(Severity.Error, "encryption", XrayVlessChecks.xrayXDriveEncryption(encryption, streamSetting.network))
        issues.addIssue(Severity.Warning, "mux", XrayVlessChecks.xrayXDriveMux(multiplex.getMuxState(), streamSetting.network))
        multiplex.validate(issues)
    }

    /** xrayVlessFlowProblem: shared by [validate] and the import's [dropUnusableFlow]. */
    private fun flowProblem(): String {
        Validation.oneOf(flow, listOf("", "none") + xrayFlows).let { if (it.isNotEmpty()) return it }
        val network = if (streamSetting.rawSettings.obj("header").string("type") == "http") "http" else streamSetting.network
        XrayVlessChecks.xrayVlessVision(flow, encryption, network, streamSetting.security).let { if (it.isNotEmpty()) return it }
        return XrayVlessChecks.xrayXDriveFlow(flow, streamSetting.network)
    }

    /** dropUnusableXrayVlessFlow: no flow is Xray's default; an unknown one stops it and a misplaced Vision fails every connection. */
    private fun dropUnusableFlow() {
        if (!acceptOptional("flow", flowProblem(), flow)) flow = ""
    }

    companion object {
        /**
         * IsVlessEncrypted (xrayVless.h): Xray loads only "none" or an mlkem768x25519plus key string, which
         * encrypts the payload without transport security.
         */
        @JvmStatic
        fun isVlessEncrypted(encryption: String): Boolean = encryption.isNotEmpty() && encryption != "none"

        /** xrayVlessImportFlow: Xray compares flow names exactly. */
        private fun importFlow(raw: String): String = QtStrings.trimmed(raw).lowercase()

        /**
         * xrayVlessImportEncryption: empty (share links leave it out for none, which Xray refuses) or "none" in any
         * case becomes "none"; key strings are kept as written.
         */
        private fun importEncryption(raw: String): String {
            val value = QtStrings.trimmed(raw)
            return if (value.isEmpty() || value.equals("none", ignoreCase = true)) "none" else value
        }

        /** xrayServerInVnext (SubscriptionParser.cpp): a flat address outranks a vnext list. */
        fun xrayServerInVnext(settings: JsonObject): Boolean = settings.contains("vnext") && settings.string("address").isEmpty()

        /**
         * normalizeXrayVlessForParse (SubscriptionParser.cpp): a real Xray outbound nests the server under
         * `settings.vnext[0]` and the user under its `users[0]`, while [parseFromJson] reads a flat `settings`.
         * Returns the object unchanged when it is already flat, the flattened copy when the nested form is complete,
         * and null when it is not a vless outbound or the nested form is incomplete (the desktop then keeps such an
         * outbound as a custom Xray outbound instead).
         */
        @JvmStatic
        fun normalizeForParse(obj: JsonObject): JsonObject? {
            if (obj.string("protocol") != "vless") return null
            val settings = obj.obj("settings")
            if (settings.contains("address") && !xrayServerInVnext(settings)) return obj
            val vnext = settings.array("vnext")
            if (vnext.isEmpty()) return null
            val first = vnext[0] as? JsonObject ?: return null
            if (first.isEmpty()) return null
            val users = first.array("users")
            if (users.isEmpty()) return null
            val user = users[0] as? JsonObject ?: JsonObject()
            val simple = JsonObject()
            if (first.contains("address")) simple["address"] = first["address"]
            if (first.contains("port")) simple["port"] = first["port"]
            if (user.contains("id")) simple["id"] = user["id"]
            simple["encryption"] = if (user.contains("encryption")) user["encryption"] else "none"
            if (user.contains("flow")) simple["flow"] = user["flow"]
            if (settings.contains("multiplex")) simple["multiplex"] = settings["multiplex"]
            val normalized = obj.copy()
            normalized["settings"] = simple
            return normalized
        }
    }
}
