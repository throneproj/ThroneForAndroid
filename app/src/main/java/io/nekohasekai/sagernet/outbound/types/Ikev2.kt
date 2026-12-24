package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.SecurityLevel
import io.nekohasekai.sagernet.outbound.common.TlsChecks
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.validation.CommonChecks
import io.nekohasekai.sagernet.validation.Empty
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Rule
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.acceptOptional
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.jsonStringList
import io.nekohasekai.sagernet.validation.vtr

/** kIKEv2Auth* (ikev2.h). */
const val IKEV2_AUTH_PSK = "psk"
const val IKEV2_AUTH_EAP_MSCHAPV2 = "eap_mschapv2"
const val IKEV2_AUTH_CERTIFICATE = "certificate"
const val IKEV2_AUTH_EAP_TLS = "eap_tls"

/** The Checks of ikev2.h and the helpers of ikev2.cpp's anonymous namespace, shared by the editor and [Ikev2.validate]. */
object Ikev2Checks {
    @JvmField
    val TRANSPORTS: List<String> = listOf("udp", "udp_encapsulation", "tcp")

    @JvmField
    val AUTHS: List<String> = listOf(IKEV2_AUTH_PSK, IKEV2_AUTH_EAP_MSCHAPV2, IKEV2_AUTH_CERTIFICATE, IKEV2_AUTH_EAP_TLS)

    @JvmField
    val POST_QUANTUM: List<String> = listOf("preferred", "required")

    internal val PATH_KEYS = listOf("certificate_path", "client_certificate_path", "client_key_path")

    private enum class Algorithm { Cbc, Aead, Integrity, Prf, KeyExchange, KeyExchangeNone, Kem, Esn }

    /** sing-ikev2 proposal_parse.go proposalKeywords. */
    private val KEYWORDS: Map<String, Algorithm> = HashMap<String, Algorithm>().apply {
        for (k in listOf("aes", "aes128", "aes192", "aes256")) put(k, Algorithm.Cbc)
        for (k in listOf(
            "aes128gcm", "aes128gcm16", "aes128gcm128", "aes192gcm", "aes192gcm16", "aes192gcm128",
            "aes256gcm", "aes256gcm16", "aes256gcm128", "chacha20poly1305",
        )) put(k, Algorithm.Aead)
        for (k in listOf("sha", "sha1", "sha256", "sha2_256", "sha384", "sha2_384", "sha512", "sha2_512")) put(k, Algorithm.Integrity)
        for (k in listOf("prfsha1", "prfsha256", "prfsha384", "prfsha512")) put(k, Algorithm.Prf)
        for (k in listOf("none", "modpnone")) put(k, Algorithm.KeyExchangeNone)
        for (k in listOf("modp1024", "modp2048", "modp3072", "modp4096", "ecp256", "ecp384", "ecp521", "curve25519", "x25519")) {
            put(k, Algorithm.KeyExchange)
        }
        for (k in listOf("mlkem768", "mlkem1024")) put(k, Algorithm.Kem)
        put("noesn", Algorithm.Esn)
    }

    private val ADDITIONAL_METHOD = Regex("ke[1-7]_(.+)")
    private val LEGACY = setOf("sha", "sha1", "prfsha1", "modp1024")
    private val DN_TYPES = setOf(
        "CN", "SN", "SERIALNUMBER", "C", "L", "ST", "STREET", "O", "OU", "T", "TITLE", "POSTALCODE", "GN", "GIVENNAME",
        "DC", "UID", "E", "EMAILADDRESS",
    )
    private val DN_OID = Regex("\\d+(\\.\\d+)+")
    private val KEY_ID = Regex("([0-9A-Fa-f]{2})+")

    /** ke1_ to ke7_ in front of a key exchange method makes it an additional one. */
    private fun additionalMethod(token: String): String = ADDITIONAL_METHOD.matchEntire(token)?.groupValues?.get(1).orEmpty()

    @JvmStatic
    fun udpTransport(transport: String): Boolean = transport.isEmpty() || transport == "udp"

    /** ikev2::DefaultPort. */
    @JvmStatic
    fun defaultPort(transport: String): Int = if (udpTransport(transport)) 500 else 4500

    /** ikev2OptionalPort: 0 is the core's default. */
    @JvmStatic
    fun optionalPort(port: String): String = if (port == "0") "" else Validation.port(port, Empty.Allowed)

    /** IKEv2Proposal (sing-ikev2 parseProposal): '-' separated algorithm names. */
    @JvmStatic
    fun ikev2Proposal(text: String, ike: Boolean): String {
        var cbc = false
        var aead = false
        var integrity = false
        var prf = false
        var keyExchange = false
        var kem = false
        var esn = false
        for (token in QtStrings.trimmed(text).lowercase().split('-')) {
            val found = KEYWORDS[token]
            if (found == null) {
                val method = additionalMethod(token)
                val additional = KEYWORDS[method]
                val known = additional == Algorithm.KeyExchange || additional == Algorithm.KeyExchangeNone || additional == Algorithm.Kem
                if (method.isEmpty() || !known) return vtr(R.string.validation_ikev2_unknown_algorithm, token)
                continue
            }
            when (found) {
                Algorithm.Cbc -> cbc = true
                Algorithm.Aead -> aead = true
                Algorithm.Integrity -> integrity = true
                Algorithm.Prf -> prf = true
                Algorithm.KeyExchange -> keyExchange = true
                Algorithm.KeyExchangeNone -> {}
                Algorithm.Kem -> kem = true
                Algorithm.Esn -> esn = true
            }
        }
        if (!cbc && !aead) return vtr(R.string.validation_ikev2_encryption_missing)
        if (cbc && aead) return vtr(R.string.validation_ikev2_aead_mixed)
        if (!aead && !integrity) return vtr(R.string.validation_ikev2_integrity_missing)
        if (!ike) return ""
        // An AEAD proposal drops its integrity algorithms, so only an explicit PRF is left to derive from.
        if (!prf && aead) return vtr(R.string.validation_ikev2_prf_missing)
        if (esn) return vtr(R.string.validation_ikev2_noesn_ike)
        if (!keyExchange && !kem) return vtr(R.string.validation_ikev2_key_exchange_missing)
        if (kem) return vtr(R.string.validation_ikev2_mlkem_additional)
        return ""
    }

    /** The first of sha1, modp1024 and prfsha1 (which the core only takes when named) in [text], else null. */
    private fun legacyToken(text: String): String? {
        for (token in QtStrings.trimmed(text).lowercase().split('-')) {
            if (token in LEGACY || additionalMethod(token) == "modp1024") return token
        }
        return null
    }

    @JvmStatic
    fun isLegacyProposal(text: String): Boolean = legacyToken(text) != null

    /** IKEv2LegacyProposal: a warning. */
    @JvmStatic
    fun ikev2LegacyProposal(text: String): String = legacyToken(text)?.let { vtr(R.string.validation_ikev2_weak_algorithm, it) } ?: ""

    /** IKEv2Identity: sing-ikev2 parseConfiguredIdentification and validateIdentificationSemantics. */
    @JvmStatic
    fun ikev2Identity(text: String): String {
        val value = QtStrings.trimmed(text)
        if (value.isEmpty() || value == "%null") return ""
        fun printable(data: String) = data.isNotEmpty() && data.all { it.code in 0x21..0x7e }
        if (value.startsWith("dn:")) {
            // Attributes end at an unescaped ',' or '+'; only each one's type is checked, as sing-ikev2 parses it.
            val attributes = arrayListOf(StringBuilder())
            val dn = value.substring(3)
            var i = 0
            while (i < dn.length) {
                val c = dn[i]
                if (c == '\\' && i + 1 < dn.length) {
                    attributes.last().append(dn, i, i + 2)
                    i += 2
                    continue
                }
                if (c == ',' || c == '+') attributes.add(StringBuilder()) else attributes.last().append(c)
                i++
            }
            for (attribute in attributes) {
                val separator = attribute.indexOf("=")
                if (separator < 0) return vtr(R.string.validation_ikev2_identity_dn)
                val type = QtStrings.trimmed(attribute.substring(0, separator))
                if (type.uppercase() !in DN_TYPES && !DN_OID.matches(type)) return vtr(R.string.validation_ikev2_identity_dn)
            }
            return ""
        }
        if (value.startsWith("@#")) {
            return if (KEY_ID.matches(value.substring(2))) "" else vtr(R.string.validation_ikev2_identity_key_id)
        }
        if (value.startsWith("@@")) {
            return if (value.length == 2) vtr(R.string.validation_ikev2_identity_empty) else ""
        }
        if (value.startsWith('@')) {
            return if (printable(value.substring(1))) "" else vtr(R.string.validation_ikev2_identity_domain)
        }
        if (Validation.ip(value).isEmpty() || value.contains('@')) return ""
        if (!printable(value)) return vtr(R.string.validation_ikev2_identity_domain)
        return ""
    }

    /** IKEv2PostQuantum. */
    @JvmStatic
    fun ikev2PostQuantum(profile: Ikev2): String {
        if (profile.post_quantum.isEmpty() || profile.ike_proposals.isEmpty()) return ""
        return vtr(R.string.validation_ikev2_post_quantum_proposals)
    }
}

/** Import only: an optional value the core would refuse is dropped with a warning; DB loads and clones keep it. */
private fun ikev2ReadChecked(obj: JsonObject, key: String, current: String, rule: Rule): String {
    if (!obj.contains(key)) return current
    val value = QtStrings.trimmed(obj.string(key))
    return if (!ParseDiag.active() || acceptOptional(key, rule(value), value)) value else current
}

private fun ikev2ReadCheckedInt(obj: JsonObject, key: String, current: Int, rule: Rule): Int {
    if (!obj.contains(key)) return current
    val value = obj.int(key)
    val text = value.toString()
    return if (!ParseDiag.active() || acceptOptional(key, rule(text), text)) value else current
}

/** sing-box listables accept a bare string as well as an array; the editors keep PEM as lines. */
internal fun ikev2Pem(value: Any?, field: String): MutableList<String> {
    val lines = ArrayList<String>()
    for (item in jsonStringList(value, field)) {
        for (line in item.split('\n')) {
            val trimmed = QtStrings.trimmed(line)
            if (trimmed.isNotEmpty()) lines.add(trimmed)
        }
    }
    return lines
}

private fun ikev2Items(value: Any?, field: String): MutableList<String> =
    jsonStringList(value, field).map { QtStrings.trimmed(it) }.filterTo(ArrayList()) { it.isNotEmpty() }

/**
 * ikev2 (include/configs/outbounds/ikev2.h, src/configs/outbounds/ikev2.cpp): the sing-box `ikev2-client` endpoint.
 * [auth] picks the one sign-in method build() emits; [only_advertised_routes] and [tunnel_dns] are Throne's own.
 */
class Ikev2 : Outbound("ikev2") {

    /** Empty means udp. */
    @JvmField var transport: String = ""
    /** Throne-only: the one method build() emits, the core refuses more than one. */
    @JvmField var auth: String = IKEV2_AUTH_EAP_MSCHAPV2
    @JvmField var pre_shared_key: String = ""
    @JvmField var username: String = ""
    @JvmField var password: String = ""
    /** Certificate and EAP-TLS share the pair; build() puts it at the top level or inside eap_tls. */
    @JvmField var client_certificate: MutableList<String> = ArrayList()
    @JvmField var client_key: MutableList<String> = ArrayList()
    @JvmField var eap_identity: String = ""
    @JvmField var eap_server_name: String = ""
    @JvmField var eap_certificate: MutableList<String> = ArrayList()
    @JvmField var local_id: String = ""
    @JvmField var remote_id: String = ""
    @JvmField var certificate: MutableList<String> = ArrayList()

    @JvmField var nat_traversal_port: Int = 0
    @JvmField var tcp_fallback: Boolean = false
    @JvmField var tcp_fallback_port: Int = 0
    @JvmField var ike_proposals: MutableList<String> = ArrayList()
    @JvmField var esp_proposals: MutableList<String> = ArrayList()
    @JvmField var post_quantum: String = ""
    @JvmField var mtu: Int = 0
    @JvmField var dpd_interval: String = ""
    @JvmField var ike_lifetime: String = ""
    @JvmField var child_lifetime: String = ""

    /** Throne-only, never sent to the core. */
    @JvmField var only_advertised_routes: Boolean = true
    @JvmField var tunnel_dns: String = TUNNEL_DNS_PREFER

    init {
        serverPort = 500
    }

    /** ikev2::ParseFromJson: the DB loader too, so only an import drops values. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty()) return false
        val type = obj.string("type")
        if (type != "ikev2" && type != "ikev2-client") return false
        super.parseFromJson(obj)
        // An absent port is the transport's default, so the constructor's 500 must not survive a tcp import.
        serverPort = obj.int("server_port")

        transport = ikev2ReadChecked(obj, "transport", transport) { Validation.oneOf(it, Ikev2Checks.TRANSPORTS) }
        nat_traversal_port = ikev2ReadCheckedInt(obj, "nat_traversal_port", nat_traversal_port, Ikev2Checks::optionalPort)
        if (obj.contains("tcp_fallback")) tcp_fallback = obj.bool("tcp_fallback")
        tcp_fallback_port = ikev2ReadCheckedInt(obj, "tcp_fallback_port", tcp_fallback_port, Ikev2Checks::optionalPort)
        local_id = ikev2ReadChecked(obj, "local_id", local_id, Ikev2Checks::ikev2Identity)
        remote_id = ikev2ReadChecked(obj, "remote_id", remote_id, Ikev2Checks::ikev2Identity)
        if (obj.contains("certificate")) certificate = ikev2Pem(obj["certificate"], "certificate")

        if (obj.contains("pre_shared_key")) pre_shared_key = obj.string("pre_shared_key")
        if (obj.contains("username")) username = obj.string("username")
        if (obj.contains("password")) password = obj.string("password")
        if (obj.contains("client_certificate")) client_certificate = ikev2Pem(obj["client_certificate"], "client_certificate")
        if (obj.contains("client_key")) client_key = ikev2Pem(obj["client_key"], "client_key")
        val topLevelCertificate = client_certificate.isNotEmpty() || client_key.isNotEmpty() ||
            QtStrings.trimmed(obj.string("client_certificate_path")).isNotEmpty() ||
            QtStrings.trimmed(obj.string("client_key_path")).isNotEmpty()
        val hasEapTls = obj.isObject("eap_tls")
        val eap = obj.obj("eap_tls")
        if (hasEapTls) {
            if (eap.contains("identity")) eap_identity = QtStrings.trimmed(eap.string("identity"))
            eap_server_name = ikev2ReadChecked(eap, "server_name", eap_server_name, CommonChecks::serverName)
            if (eap.contains("certificate")) eap_certificate = ikev2Pem(eap["certificate"], "eap_tls.certificate")
            if (eap.contains("client_certificate")) client_certificate = ikev2Pem(eap["client_certificate"], "eap_tls.client_certificate")
            if (eap.contains("client_key")) client_key = ikev2Pem(eap["client_key"], "eap_tls.client_key")
        }

        if (obj.contains("ike_proposals")) ike_proposals = ikev2Items(obj["ike_proposals"], "ike_proposals")
        if (obj.contains("esp_proposals")) esp_proposals = ikev2Items(obj["esp_proposals"], "esp_proposals")
        post_quantum = ikev2ReadChecked(obj, "post_quantum", post_quantum) { Validation.oneOf(it, Ikev2Checks.POST_QUANTUM) }
        mtu = ikev2ReadCheckedInt(obj, "mtu", mtu) { Validation.int(it, 0, 65535) }
        val duration: Rule = { Validation.duration(it) }
        dpd_interval = ikev2ReadChecked(obj, "dpd_interval", dpd_interval, duration)
        ike_lifetime = ikev2ReadChecked(obj, "ike_lifetime", ike_lifetime, duration)
        child_lifetime = ikev2ReadChecked(obj, "child_lifetime", child_lifetime, duration)

        // The core would read any file it is pointed at, so only inline material is taken.
        val paths = ArrayList<String>()
        for (key in Ikev2Checks.PATH_KEYS) {
            if (QtStrings.trimmed(obj.string(key)).isNotEmpty()) paths.add(key)
            if (QtStrings.trimmed(eap.string(key)).isNotEmpty()) paths.add("eap_tls.$key")
        }
        if (paths.isNotEmpty()) ParseDiag.warn(paths.joinToString(", "), vtr(R.string.validation_ikev2_file_paths))

        if (obj.contains("auth")) {
            auth = obj.string("auth")
        } else {
            val methods = ArrayList<String>()
            if (pre_shared_key.isNotEmpty()) methods.add(IKEV2_AUTH_PSK)
            if (username.isNotEmpty() || password.isNotEmpty()) methods.add(IKEV2_AUTH_EAP_MSCHAPV2)
            if (topLevelCertificate) methods.add(IKEV2_AUTH_CERTIFICATE)
            if (hasEapTls) methods.add(IKEV2_AUTH_EAP_TLS)
            if (methods.size > 1) ParseDiag.error("auth", vtr(R.string.validation_ikev2_auth_multiple))
            if (methods.isNotEmpty()) auth = methods.first()
        }

        if (obj.contains("only_advertised_routes")) only_advertised_routes = obj.bool("only_advertised_routes")
        if (obj.contains("tunnel_dns")) tunnel_dns = obj.string("tunnel_dns")
        return true
    }

    /** ikev2::ExportToLink: there is no link format. */
    override fun exportToLink(): String = ""

    /** ikev2::ExportToJson. */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "ikev2"
        obj.merge(baseExportToJson())
        if (transport.isNotEmpty()) obj["transport"] = transport
        if (nat_traversal_port > 0) obj["nat_traversal_port"] = nat_traversal_port
        if (tcp_fallback) obj["tcp_fallback"] = true
        if (tcp_fallback_port > 0) obj["tcp_fallback_port"] = tcp_fallback_port
        writeCredentials(obj)
        writeProtocol(obj)

        obj["auth"] = auth
        obj["only_advertised_routes"] = only_advertised_routes
        obj["tunnel_dns"] = tunnel_dns
        return obj
    }

    /** ikev2::Build. */
    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "ikev2-client"
        if (name.isNotEmpty()) obj["tag"] = name
        obj.merge(dial.build(ctx))
        if (server.isNotEmpty()) obj["server"] = server
        if (serverPort > 0) obj["server_port"] = serverPort

        // The core refuses each of these outside its transport; validate() warns that they are ignored.
        val udp = Ikev2Checks.udpTransport(transport)
        if (transport.isNotEmpty()) obj["transport"] = transport
        if (udp && nat_traversal_port > 0) obj["nat_traversal_port"] = nat_traversal_port
        if (transport != "tcp" && tcp_fallback) {
            obj["tcp_fallback"] = true
            if (tcp_fallback_port > 0) obj["tcp_fallback_port"] = tcp_fallback_port
        }
        writeCredentials(obj)
        writeProtocol(obj)
        return BuildResult(obj)
    }

    /** ikev2WriteCredentials. */
    private fun writeCredentials(obj: JsonObject) {
        when (auth) {
            IKEV2_AUTH_PSK -> if (pre_shared_key.isNotEmpty()) obj["pre_shared_key"] = pre_shared_key
            IKEV2_AUTH_EAP_MSCHAPV2 -> {
                if (username.isNotEmpty()) obj["username"] = username
                if (password.isNotEmpty()) obj["password"] = password
            }

            IKEV2_AUTH_CERTIFICATE -> {
                if (client_certificate.isNotEmpty()) obj["client_certificate"] = JsonValues.stringArray(client_certificate)
                if (client_key.isNotEmpty()) obj["client_key"] = JsonValues.stringArray(client_key)
            }

            IKEV2_AUTH_EAP_TLS -> {
                // The object's presence alone selects EAP-TLS in the core.
                val eap = JsonObject()
                if (eap_identity.isNotEmpty()) eap["identity"] = eap_identity
                if (eap_server_name.isNotEmpty()) eap["server_name"] = Hosts.toAceHost(eap_server_name)
                if (eap_certificate.isNotEmpty()) eap["certificate"] = JsonValues.stringArray(eap_certificate)
                if (client_certificate.isNotEmpty()) eap["client_certificate"] = JsonValues.stringArray(client_certificate)
                if (client_key.isNotEmpty()) eap["client_key"] = JsonValues.stringArray(client_key)
                obj["eap_tls"] = eap
            }
        }
    }

    /** ikev2WriteProtocol. */
    private fun writeProtocol(obj: JsonObject) {
        if (local_id.isNotEmpty()) obj["local_id"] = local_id
        if (remote_id.isNotEmpty()) obj["remote_id"] = remote_id
        if (certificate.isNotEmpty()) obj["certificate"] = JsonValues.stringArray(certificate)
        if (ike_proposals.isNotEmpty()) obj["ike_proposals"] = JsonValues.stringArray(ike_proposals)
        if (esp_proposals.isNotEmpty()) obj["esp_proposals"] = JsonValues.stringArray(esp_proposals)
        if (post_quantum.isNotEmpty()) obj["post_quantum"] = post_quantum
        if (mtu > 0) obj["mtu"] = mtu
        if (dpd_interval.isNotEmpty()) obj["dpd_interval"] = dpd_interval
        if (ike_lifetime.isNotEmpty()) obj["ike_lifetime"] = ike_lifetime
        if (child_lifetime.isNotEmpty()) obj["child_lifetime"] = child_lifetime
    }

    /** ikev2::Validate. */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        fun report(field: String, message: String, value: String = "", severity: Severity = Severity.Error) =
            issues.addIssue(severity, field, message, value)
        fun missing(field: String, empty: Boolean, message: Int) {
            if (empty) report(field, vtr(message))
        }

        report("transport", Validation.oneOf(transport, Ikev2Checks.TRANSPORTS), transport)
        report("auth", Validation.oneOf(auth, Ikev2Checks.AUTHS, Empty.Required), auth)
        when (auth) {
            IKEV2_AUTH_PSK -> missing("pre_shared_key", pre_shared_key.isEmpty(), R.string.validation_ikev2_psk_missing)
            IKEV2_AUTH_EAP_MSCHAPV2 -> {
                missing("username", username.isEmpty(), R.string.validation_ikev2_username_missing)
                missing("password", password.isEmpty(), R.string.validation_ikev2_password_missing)
            }

            IKEV2_AUTH_CERTIFICATE, IKEV2_AUTH_EAP_TLS -> {
                val prefix = if (auth == IKEV2_AUTH_EAP_TLS) "eap_tls." else ""
                missing(prefix + "client_certificate", client_certificate.isEmpty(), R.string.validation_ikev2_client_certificate_missing)
                missing(prefix + "client_key", client_key.isEmpty(), R.string.validation_ikev2_client_key_missing)
                report(prefix + "client_certificate", TlsChecks.pemCertificates(client_certificate))
                report(prefix + "client_key", TlsChecks.pemPrivateKey(client_key))
                if (auth == IKEV2_AUTH_EAP_TLS) report("eap_tls.certificate", TlsChecks.pemCertificates(eap_certificate))
            }
        }
        report("certificate", TlsChecks.pemCertificates(certificate))
        report("eap_tls.server_name", CommonChecks.serverName(eap_server_name), eap_server_name)
        report("local_id", Ikev2Checks.ikev2Identity(local_id), local_id)
        report("remote_id", Ikev2Checks.ikev2Identity(remote_id), remote_id)

        if (nat_traversal_port != 0) {
            val text = nat_traversal_port.toString()
            report("nat_traversal_port", Ikev2Checks.optionalPort(text), text)
            if (!Ikev2Checks.udpTransport(transport)) {
                report("nat_traversal_port", vtr(R.string.validation_ikev2_nat_port_ignored), severity = Severity.Warning)
            }
        }
        if (tcp_fallback_port != 0) {
            val text = tcp_fallback_port.toString()
            report("tcp_fallback_port", Ikev2Checks.optionalPort(text), text)
        }
        if (tcp_fallback && transport == "tcp") {
            report("tcp_fallback", vtr(R.string.validation_ikev2_tcp_fallback_ignored), severity = Severity.Warning)
        } else if (!tcp_fallback && tcp_fallback_port != 0) {
            report("tcp_fallback_port", vtr(R.string.validation_ikev2_tcp_fallback_port_ignored), severity = Severity.Warning)
        }

        fun proposals(field: String, list: List<String>, ike: Boolean) {
            for (proposal in list) {
                val message = Ikev2Checks.ikev2Proposal(proposal, ike)
                if (message.isNotEmpty()) {
                    report(field, message, proposal)
                    break
                }
            }
            for (proposal in list) {
                val message = Ikev2Checks.ikev2LegacyProposal(proposal)
                if (message.isNotEmpty()) {
                    report(field, message, proposal, Severity.Warning)
                    break
                }
            }
        }
        proposals("ike_proposals", ike_proposals, true)
        proposals("esp_proposals", esp_proposals, false)
        report("post_quantum", Validation.oneOf(post_quantum, Ikev2Checks.POST_QUANTUM), post_quantum)
        report("post_quantum", Ikev2Checks.ikev2PostQuantum(this), post_quantum)
        val mtuText = mtu.toString()
        report("mtu", Validation.int(mtuText, 0, 65535), mtuText)
        report("dpd_interval", Validation.duration(dpd_interval), dpd_interval)
        report("ike_lifetime", Validation.duration(ike_lifetime), ike_lifetime)
        report("child_lifetime", Validation.duration(child_lifetime), child_lifetime)
    }

    /** ikev2::DisplayAddress: an empty port is the transport's default. */
    override fun displayAddress(): String =
        Hosts.displayAddress(server, if (serverPort > 0) serverPort else Ikev2Checks.defaultPort(transport))

    /** ikev2::DisplayType. */
    override fun displayType(): String = "IKEv2"

    /** ikev2::GetSecurity. */
    override fun security(): SecurityInfo {
        if ((ike_proposals + esp_proposals).any(Ikev2Checks::isLegacyProposal)) return SecurityInfo("Weak Cipher", "", SecurityLevel.Weak)
        return SecurityInfo("IPsec", "", SecurityLevel.Secure)
    }

    /** ikev2::IsEndpoint. */
    override fun isEndpoint(): Boolean = true

    /** The core picks the transport's own default, 500 or 4500. */
    override fun serverPortOptional(): Boolean = true

    /** ikev2::GetPort. */
    override fun getPort(): String = if (serverPort > 0) serverPort.toString() else ""

    /** ikev2::SupportsCredentialStrip. */
    override fun supportsCredentialStrip(): Boolean = true

    /** ikev2::StripCredentials. */
    override fun stripCredentials() {
        pre_shared_key = ""
        username = ""
        password = ""
        client_key.clear()
    }
}
