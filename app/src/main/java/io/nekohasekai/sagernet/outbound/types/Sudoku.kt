package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.SecurityLevel
import io.nekohasekai.sagernet.outbound.common.Tls
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.JsonWriter
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.link.LinkBuilder
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.link.LinkQuery
import io.nekohasekai.sagernet.validation.CommonChecks
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.keepOnImport
import io.nekohasekai.sagernet.validation.readChecked
import io.nekohasekai.sagernet.validation.vtr

const val SUDOKU_UDP_ON = "on"
const val SUDOKU_UDP_OFF = "off"
const val SUDOKU_UDP_FORCE = "force"

/** The core allocates the pool up front. */
const val SUDOKU_MAX_CONNECTIONS = 256
const val SUDOKU_DEFAULT_CONNECTIONS = 2

/** The Checks of sudoku.h. */
object SudokuChecks {
    @JvmField
    val UDP_MODES: List<String> = listOf(SUDOKU_UDP_ON, SUDOKU_UDP_OFF, SUDOKU_UDP_FORCE)

    @JvmField
    val TABLE_TYPES: List<String> = listOf("prefer_ascii", "prefer_entropy")

    private val NUMBER = Regex("[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?")

    /** The number [text] holds, 0 when it is blank or none. */
    fun paddingRateValue(text: String): Double = QtStrings.trimmed(text).takeIf(NUMBER::matches)?.toDouble() ?: 0.0

    @JvmStatic
    fun paddingRate(text: String): String {
        val rate = QtStrings.trimmed(text)
        if (rate.isEmpty() || (NUMBER.matches(rate) && rate.toDouble() in 0.0..1.0)) return ""
        return vtr(R.string.validation_sudoku_padding_rate)
    }

    @JvmStatic
    fun forceTls(udpMode: String, httpMask: Boolean, tls: Boolean): String {
        if (!httpMask || tls || udpMode != SUDOKU_UDP_FORCE) return ""
        return vtr(R.string.validation_sudoku_force_tls)
    }
}

/**
 * sudoku (include/configs/outbounds/sudoku.h, src/configs/outbounds/sudoku.cpp): version 2 of the protocol, tsudoku's;
 * version 1 is a different one under the same name.
 */
class Sudoku : Outbound("sudoku") {
    @JvmField var private_key: String = ""
    @JvmField var server_public_key: String = ""
    @JvmField var udp_mode: String = SUDOKU_UDP_ON
    @JvmField var connections: Int = SUDOKU_DEFAULT_CONNECTIONS
    @JvmField var padding_rate: Double = 0.0
    @JvmField var table_type: String = SudokuChecks.TABLE_TYPES.first()
    @JvmField var http_mask: Boolean = false
    @JvmField var http_mask_host: String = ""
    @JvmField var tls: Tls = Tls()

    override fun hasTls(): Boolean = true
    override fun getTls(): Tls = tls
    override fun dropsReality(): Boolean = udp_mode == SUDOKU_UDP_FORCE

    fun tlsOverTcp(): Boolean = http_mask && udp_mode != SUDOKU_UDP_FORCE

    /** The Host the core sends when [http_mask_host] is empty. */
    fun defaultHttpMaskHost(): String {
        val host = if (tls.enabled && tls.server_name.isNotEmpty()) Hosts.toAceHost(tls.server_name) else server
        return if (serverPort == defaultPort(tls.enabled)) Hosts.wrapIpv6(host) else Hosts.displayAddress(host, serverPort)
    }

    override fun parseFromLink(link: String): Boolean {
        // v1 links are bare base64.
        if ('@' !in link.substringBefore('#')) return refuseV1()
        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        val q = url.query
        super.parseFromLink(url)
        server_public_key = QtStrings.trimmed(url.userName)
        private_key = QtStrings.trimmed(url.password)

        readUdpMode("udp", JsonValues.toStringValue(linkValue(q, "udp")))
        readConnections("conns", JsonValues.toInt(linkValue(q, "conns")))
        if (q.has("padding-rate")) readPaddingRate("padding-rate", q.valueFully("padding-rate"))
        if (JsonValues.toBool(linkValue(q, "low-entropy"))) table_type = "prefer_entropy"
        return !q.has("httpht") || parseLinkHttpht(linkValue(q, "httpht") as? JsonObject ?: JsonObject())
    }

    /** `{"enable": true, "host": "https://cdn.example.com"}`, where https turns TLS on. A link may leave the server to the host. */
    private fun parseLinkHttpht(httpht: JsonObject): Boolean {
        http_mask = httpht.bool("enable")
        val text = QtStrings.trimmed(httpht.string("host"))
        if (!http_mask || text.isEmpty()) return true
        val message = Validation.url(text, listOf("http", "https"))
        if (message.isNotEmpty()) {
            ParseDiag.error("httpht.host", message, text)
            return false
        }
        val address = LinkParser.parse(text)
        if (address.path.isNotEmpty() && address.path != "/") {
            ParseDiag.warn("httpht.host", vtr(R.string.validation_sudoku_mask_path), address.path)
        }
        tls.enabled = address.scheme == "https"
        val port = address.port(defaultPort(tls.enabled))
        if (server.isEmpty()) {
            server = address.host
            serverPort = port
        }
        if (address.host != server || port != serverPort) {
            http_mask_host = if (address.port > 0) Hosts.displayAddress(address.host, port) else Hosts.wrapIpv6(address.host)
        }
        return true
    }

    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "sudoku") return false
        super.parseFromJson(obj)
        if (obj.contains("private_key")) private_key = QtStrings.trimmed(obj.string("private_key"))
        if (obj.contains("server_public_key")) server_public_key = QtStrings.trimmed(obj.string("server_public_key"))
        readUdpMode("udp_mode", obj.string("udp_mode"))
        readConnections("connections", obj.int("connections"))
        if (obj.contains("padding_rate")) readPaddingRate("padding_rate", JsonWriter.formatDouble(obj.double("padding_rate")))
        table_type = readChecked(obj, "table_type", table_type) { Validation.oneOf(it, SudokuChecks.TABLE_TYPES) }
            .ifEmpty { SudokuChecks.TABLE_TYPES.first() }
        val mask = obj.obj("http_mask")
        http_mask = mask.bool("enabled")
        http_mask_host = QtStrings.trimmed(mask.string("host"))
        if (obj.contains("tls")) tls.parseFromJson(obj.obj("tls"))
        return true
    }

    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "sudoku") return false
        baseParseFromClash(proxy)
        server_public_key = QtStrings.trimmed(proxy.string("server-key"))
        // mihomo takes an entry without it for v1.
        if (server_public_key.isEmpty()) return refuseV1()
        private_key = QtStrings.trimmed(proxy.string("key"))
        readUdpMode("udp-mode", proxy.string("udp-mode"))
        readConnections("conns", proxy.int("conns"))
        readPaddingRate("padding-rate", proxy.string("padding-rate"))
        var table = QtStrings.trimmed(proxy.string("table-type")).lowercase()
        if (table == "ascii" || table == "entropy") table = "prefer_$table"
        if (table.isNotEmpty() && keepOnImport("table-type", table) { Validation.oneOf(it, SudokuChecks.TABLE_TYPES) }) table_type = table
        val mask = proxy.obj("httpmask")
        if (proxy.present("httpmask") && !mask.bool("disable")) {
            http_mask = true
            http_mask_host = QtStrings.trimmed(mask.string("host"))
            tls.enabled = mask.bool("tls")
        }
        return true
    }

    /** tsudoku refuses a link with any other parameter, so TLS and dial options stay out. */
    override fun exportToLink(): String {
        val url = LinkBuilder("sudoku")
        url.setUserName(server_public_key)
        url.setPassword(private_key)
        url.host = server
        url.port = serverPort
        if (name.isNotEmpty()) url.fragment = name
        if (udp_mode != SUDOKU_UDP_ON) url.addQueryItem("udp", udp_mode)
        if (connections != SUDOKU_DEFAULT_CONNECTIONS) url.addQueryItem("conns", connections.toString())
        if (padding_rate != 0.0) url.addQueryItem("padding-rate", JsonWriter.formatDouble(padding_rate))
        if (table_type == "prefer_entropy") url.addQueryItem("low-entropy", "true")
        if (http_mask) {
            val httpht = jsonObjectOf("enable" to true)
            if (tls.enabled || http_mask_host.isNotEmpty()) {
                val host = if (http_mask_host.isEmpty()) defaultHttpMaskHost() else Hosts.toAceHost(http_mask_host)
                httpht["host"] = (if (tls.enabled) "https://" else "http://") + host
            }
            url.addQueryItem("httpht", httpht.toCompact())
        }
        return url.build()
    }

    private fun writeFields(obj: JsonObject) {
        if (private_key.isNotEmpty()) obj["private_key"] = private_key
        if (server_public_key.isNotEmpty()) obj["server_public_key"] = server_public_key
        if (udp_mode != SUDOKU_UDP_ON) obj["udp_mode"] = udp_mode
        if (connections != SUDOKU_DEFAULT_CONNECTIONS) obj["connections"] = connections
        if (padding_rate != 0.0) obj["padding_rate"] = padding_rate
        if (table_type != SudokuChecks.TABLE_TYPES.first()) obj["table_type"] = table_type
        if (http_mask) {
            val mask = jsonObjectOf("enabled" to true)
            if (http_mask_host.isNotEmpty()) mask["host"] = Hosts.toAceHost(http_mask_host)
            obj["http_mask"] = mask
        }
    }

    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "sudoku"
        obj.merge(baseExportToJson())
        writeFields(obj)
        // The core refuses TLS without the mask.
        if (http_mask) tls.exportToJson().let { if (it.isNotEmpty()) obj["tls"] = it }
        return obj
    }

    override fun exportIdentity(): JsonObject {
        val obj = super.exportIdentity()
        if (http_mask) obj["http_mask"] = true else obj.remove("tls")
        return obj
    }

    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "sudoku"
        obj.merge(baseBuild(ctx))
        writeFields(obj)
        if (http_mask) {
            val tlsObj = tls.build(ctx)
            // HTTP/3 dials through qtls, which takes neither uTLS nor REALITY.
            if (udp_mode == SUDOKU_UDP_FORCE) {
                tlsObj.remove("utls")
                tlsObj.remove("reality")
            }
            if (tlsObj.isNotEmpty()) obj["tls"] = tlsObj
        }
        return BuildResult(obj)
    }

    override fun displayType(): String = "Sudoku"

    /** The session is encrypted and authenticated by the keys, with or without TLS around it. */
    override fun security(): SecurityInfo {
        val transport = if (udp_mode == SUDOKU_UDP_FORCE) "QUIC" else if (http_mask) "HTTP" else ""
        return SecurityInfo("Encrypted", transport, SecurityLevel.Secure)
    }

    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Error, "private_key", Validation.base64Key(private_key, 32, urlAlphabet = true, padded = false))
        issues.addIssue(Severity.Error, "server_public_key", Validation.base64Key(server_public_key, 32, urlAlphabet = true, padded = false))
        issues.addIssue(Severity.Error, "udp_mode", Validation.oneOf(udp_mode, SudokuChecks.UDP_MODES), udp_mode)
        val count = connections.toString()
        issues.addIssue(Severity.Error, "connections", Validation.int(count, 1, SUDOKU_MAX_CONNECTIONS.toLong()), count)
        val rate = JsonWriter.formatDouble(padding_rate)
        issues.addIssue(Severity.Error, "padding_rate", SudokuChecks.paddingRate(rate), rate)
        issues.addIssue(Severity.Error, "table_type", Validation.oneOf(table_type, SudokuChecks.TABLE_TYPES), table_type)
        if (!http_mask) {
            if (tls.enabled) issues.addIssue(Severity.Warning, "tls", vtr(R.string.validation_sudoku_tls_ignored))
            return
        }
        issues.addIssue(Severity.Error, "http_mask.host", CommonChecks.hostHeader(http_mask_host, false), http_mask_host)
        issues.addIssue(Severity.Error, "udp_mode", SudokuChecks.forceTls(udp_mode, http_mask, tls.enabled), udp_mode)
        if (tls.enabled && dropsReality() && tls.utls.enabled && tls.utls.fingerPrint.isNotEmpty()) {
            issues.addIssue(Severity.Warning, "tls.utls.fingerprint", vtr(R.string.validation_http3_utls), tls.utls.fingerPrint)
        }
    }

    private fun readUdpMode(field: String, value: String) {
        val text = QtStrings.trimmed(value)
        if (text.isNotEmpty() && keepOnImport(field, text) { Validation.oneOf(it, SudokuChecks.UDP_MODES) }) udp_mode = text
    }

    private fun readConnections(field: String, value: Int) {
        val rule = Validation.Rules.int(1, SUDOKU_MAX_CONNECTIONS.toLong())
        if (value > 0 && keepOnImport(field, value.toString(), rule)) connections = value
    }

    private fun readPaddingRate(field: String, value: String) {
        if (keepOnImport(field, QtStrings.trimmed(value), SudokuChecks::paddingRate)) padding_rate = SudokuChecks.paddingRateValue(value)
    }

    private companion object {
        fun defaultPort(tls: Boolean) = if (tls) 443 else 80

        fun refuseV1(): Boolean {
            ParseDiag.error("server-key", vtr(R.string.validation_sudoku_v1))
            return false
        }

        /** tsudoku writes a parameter as JSON, or a string bare. */
        fun linkValue(query: LinkQuery, key: String): Any {
            val text = QtStrings.trimmed(query.valueFully(key))
            val items = JsonInput.parseValue("[$text]") as? JsonArray
            return items?.singleOrNull() ?: text
        }
    }
}
