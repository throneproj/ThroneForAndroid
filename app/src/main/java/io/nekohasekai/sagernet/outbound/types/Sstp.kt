package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.Tls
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

/** The Checks of sstp.h, shared by the editor and [Sstp.validate]. */
object SstpChecks {
    /** kSSTPAuthMethods: sing-sstp's own preference when auth_methods is empty. */
    @JvmField
    val AUTH_METHODS: List<String> = listOf("eap-tls", "mschapv2", "eap-mschapv2", "peap", "eap-md5", "mschap", "chap", "pap")

    /** SSTPMtu (sing-sstp tunnelMTU): from the IPv4 minimum up to what one SSTP packet carries. */
    @JvmStatic
    fun sstpMtu(text: String): String {
        val value = QtStrings.trimmed(text)
        return if (value.isEmpty() || value == "0") "" else Validation.int(value, 68, 4087)
    }

    /** SSTPAuthMethods (sing-sstp auth.Config.Validate, client side). */
    @JvmStatic
    fun sstpAuthMethods(profile: Sstp): String {
        val password = profile.username.isNotEmpty() || profile.password.isNotEmpty()
        val certificate = profile.client_certificate.isNotEmpty()
        for (method in profile.auth_methods) {
            when (method) {
                "eap-tls" -> if (!certificate) return vtr(R.string.validation_sstp_eap_tls_certificate)
                "peap" -> if (!password && !certificate) return vtr(R.string.validation_sstp_peap_credentials)
                in AUTH_METHODS -> if (!password) return vtr(R.string.validation_sstp_method_password)
            }
        }
        return ""
    }
}

/** sstpKeep: only an import drops an optional value the core would refuse; DB loads and clones keep it. */
private fun sstpKeep(field: String, value: String, rule: Rule): Boolean =
    !ParseDiag.active() || acceptOptional(field, rule(value), value)

/**
 * sstp (include/configs/outbounds/sstp.h, src/configs/outbounds/sstp.cpp): the sing-box `sstp-client` endpoint.
 * [only_advertised_routes] and [tunnel_dns] are Throne's own.
 */
class Sstp : Outbound("sstp") {

    @JvmField var host: String = ""
    @JvmField var username: String = ""
    @JvmField var password: String = ""
    @JvmField var identity: String = ""
    /** Empty: every method the credentials allow. */
    @JvmField var auth_methods: MutableList<String> = ArrayList()
    @JvmField var mppe: Boolean = false
    @JvmField var mtu: Int = 0

    /** Any of these makes build() emit eap_tls, and the inner TLS then stops reusing the outer one's verification. */
    @JvmField var client_certificate: MutableList<String> = ArrayList()
    @JvmField var client_key: MutableList<String> = ArrayList()
    @JvmField var eap_server_name: String = ""
    @JvmField var eap_certificate: MutableList<String> = ArrayList()
    @JvmField var eap_insecure: Boolean = false
    @JvmField var tls: Tls = Tls()

    /** Throne-only, never sent to the core. */
    @JvmField var only_advertised_routes: Boolean = false
    @JvmField var tunnel_dns: String = TUNNEL_DNS_PREFER

    init {
        serverPort = 443
        tls.enabled = true
    }

    override fun hasTls(): Boolean = true
    override fun mustTls(): Boolean = true
    override fun getTls(): Tls = tls

    /** sstp::ParseFromJson: the DB loader too, so only an import drops values. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty()) return false
        val type = obj.string("type")
        if (type != "sstp" && type != "sstp-client") return false
        super.parseFromJson(obj)

        if (obj.contains("host")) {
            val value = QtStrings.trimmed(obj.string("host"))
            if (sstpKeep("host", value) { CommonChecks.hostHeader(it, false) }) host = value
        }
        if (obj.contains("username")) username = obj.string("username")
        if (obj.contains("password")) password = obj.string("password")
        if (obj.contains("identity")) identity = obj.string("identity")
        if (obj.contains("auth_methods")) {
            val known = Validation.Rules.oneOf(SstpChecks.AUTH_METHODS, Empty.Required)
            auth_methods = jsonStringList(obj["auth_methods"], "auth_methods").map { QtStrings.trimmed(it) }
                .filterTo(ArrayList()) { sstpKeep("auth_methods", it, known) }
        }
        if (obj.contains("mppe")) mppe = obj.bool("mppe")
        if (obj.contains("mtu")) {
            val value = obj.int("mtu")
            if (sstpKeep("mtu", value.toString(), SstpChecks::sstpMtu)) mtu = value
        }

        val eap = obj.obj("eap_tls")
        if (eap.contains("server_name")) {
            val value = QtStrings.trimmed(eap.string("server_name"))
            if (sstpKeep("eap_tls.server_name", value, CommonChecks::serverName)) eap_server_name = value
        }
        if (eap.contains("insecure")) eap_insecure = eap.bool("insecure")
        if (eap.contains("certificate")) eap_certificate = ikev2Pem(eap["certificate"], "eap_tls.certificate")
        if (eap.contains("client_certificate")) client_certificate = ikev2Pem(eap["client_certificate"], "eap_tls.client_certificate")
        if (eap.contains("client_key")) client_key = ikev2Pem(eap["client_key"], "eap_tls.client_key")

        val tlsObj = obj.obj("tls")
        if (obj.contains("tls")) tls.parseFromJson(tlsObj)
        if (!tlsObj.bool("enabled")) ParseDiag.warn("tls", vtr(R.string.validation_sstp_tls_forced))
        tls.enabled = true
        if (ParseDiag.active()) dropFilePaths(tlsObj, eap)

        if (obj.contains("only_advertised_routes")) only_advertised_routes = obj.bool("only_advertised_routes")
        if (obj.contains("tunnel_dns")) tunnel_dns = obj.string("tunnel_dns")
        return true
    }

    /** The core would read any file it is pointed at, so only inline material is taken. */
    private fun dropFilePaths(tlsObj: JsonObject, eap: JsonObject) {
        val paths = ArrayList<String>()
        fun collect(source: JsonObject, prefix: String) {
            for (key in source.sortedKeys()) {
                if (key.endsWith("_path") && QtStrings.trimmed(source.string(key)).isNotEmpty()) paths.add(prefix + key)
            }
        }
        collect(tlsObj, "tls.")
        collect(tlsObj.obj("ech"), "tls.ech.")
        collect(eap, "eap_tls.")
        if (paths.isEmpty()) return
        tls.certificate_path = ""
        tls.client_certificate_path = ""
        tls.client_key_path = ""
        tls.ech.config_path = ""
        ParseDiag.warn(paths.joinToString(", "), vtr(R.string.validation_ikev2_file_paths))
    }

    /** sstp::ExportToLink: there is no link format. */
    override fun exportToLink(): String = ""

    /** sstp::ExportToJson. */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "sstp"
        obj.merge(baseExportToJson())
        writeFields(obj)
        obj["tls"] = tls.exportToJson()
        obj["only_advertised_routes"] = only_advertised_routes
        obj["tunnel_dns"] = tunnel_dns
        return obj
    }

    /** sstp::ExportIdentity: accounts on one server share its address; the user name tells them apart. */
    override fun exportIdentity(): JsonObject {
        val obj = super.exportIdentity()
        if (username.isNotEmpty()) obj["username"] = username
        return obj
    }

    /** sstp::Build. */
    override fun build(ctx: BuildContext): BuildResult {
        tls.enabled = true
        val obj = JsonObject()
        obj["type"] = "sstp-client"
        if (name.isNotEmpty()) obj["tag"] = name
        obj.merge(baseBuild(ctx))
        writeFields(obj)
        obj["tls"] = tls.build(ctx)
        return BuildResult(obj)
    }

    /** sstpWriteFields. */
    private fun writeFields(obj: JsonObject) {
        if (host.isNotEmpty()) obj["host"] = Hosts.toAceHost(host)
        if (username.isNotEmpty()) obj["username"] = username
        if (password.isNotEmpty()) obj["password"] = password
        if (identity.isNotEmpty()) obj["identity"] = identity
        if (auth_methods.isNotEmpty()) obj["auth_methods"] = JsonValues.stringArray(auth_methods)
        if (mppe) obj["mppe"] = true
        if (mtu > 0) obj["mtu"] = mtu
        val eap = JsonObject()
        if (eap_server_name.isNotEmpty()) eap["server_name"] = Hosts.toAceHost(eap_server_name)
        if (eap_insecure) eap["insecure"] = true
        if (eap_certificate.isNotEmpty()) eap["certificate"] = JsonValues.stringArray(eap_certificate)
        if (client_certificate.isNotEmpty()) eap["client_certificate"] = JsonValues.stringArray(client_certificate)
        if (client_key.isNotEmpty()) eap["client_key"] = JsonValues.stringArray(client_key)
        if (eap.isNotEmpty()) obj["eap_tls"] = eap
    }

    /** sstp::Validate. */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        fun report(field: String, message: String, value: String = "", severity: Severity = Severity.Error) =
            issues.addIssue(severity, field, message, value)

        report("host", CommonChecks.hostHeader(host, false), host)
        // A client certificate alone signs in through EAP-TLS.
        if (client_certificate.isEmpty()) {
            if (username.isEmpty()) report("username", vtr(R.string.validation_ikev2_username_missing))
            if (password.isEmpty()) report("password", vtr(R.string.validation_ikev2_password_missing))
        }
        report(
            "auth_methods",
            Validation.eachItem(auth_methods.joinToString(","), Validation.Split.Comma, Validation.Rules.oneOf(SstpChecks.AUTH_METHODS)),
        )
        report("auth_methods", SstpChecks.sstpAuthMethods(this))
        report("eap_tls.client_certificate", TlsChecks.pemCertificates(client_certificate))
        report("eap_tls.client_key", TlsChecks.pemPrivateKey(client_key))
        report("eap_tls.client_key", TlsChecks.clientCertificatePair(client_certificate.isNotEmpty(), client_key.isNotEmpty()))
        report("eap_tls.server_name", CommonChecks.serverName(eap_server_name), eap_server_name)
        report("eap_tls.certificate", TlsChecks.pemCertificates(eap_certificate))
        val mtuText = mtu.toString()
        report("mtu", SstpChecks.sstpMtu(mtuText), mtuText)
        report("eap_tls", innerTls(), severity = Severity.Warning)
    }

    /** sstpInnerTls. */
    private fun innerTls(): String {
        val ownVerification = eap_server_name.isNotEmpty() || eap_certificate.isNotEmpty() || eap_insecure
        val certificateAuth = client_certificate.isNotEmpty() || client_key.isNotEmpty()
        val outerVerification = tls.insecure || tls.certificate.isNotEmpty() || tls.certificate_sha256.isNotEmpty() ||
            tls.certificate_public_key_sha256.isNotEmpty()
        return if (certificateAuth && !ownVerification && outerVerification) vtr(R.string.validation_sstp_inner_tls) else ""
    }

    /** sstp::DisplayType. */
    override fun displayType(): String = "SSTP"

    /** sstp::IsEndpoint. */
    override fun isEndpoint(): Boolean = true

    /** sstp::SupportsCredentialStrip. */
    override fun supportsCredentialStrip(): Boolean = true

    /** sstp::StripCredentials. */
    override fun stripCredentials() {
        username = ""
        password = ""
        client_key.clear()
        tls.client_key.clear()
        tls.client_key_path = ""
    }
}
