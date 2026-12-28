package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.SecurityLevel
import io.nekohasekai.sagernet.outbound.common.TlsChecks
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.validation.CommonChecks
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.Rule
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.jsonLines
import io.nekohasekai.sagernet.validation.readChecked
import io.nekohasekai.sagernet.validation.vtr
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory
import java.io.IOException
import java.io.StringReader

/** The Checks of openconnect.h, shared by the OpenConnect editor and [OpenConnect.validate]. */
object OpenConnectChecks {
    @JvmField
    val FLAVORS: List<String> = listOf("anyconnect", "gp", "fortinet", "f5", "pulse", "nc")

    /** sing-openconnect anyconnect_auth.go, gp_auth.go and pulse_auth.go share this list; the other flavors take anything. */
    @JvmField
    val REPORTED_OS: List<String> = listOf("linux", "linux-64", "win", "mac-intel", "android", "apple-ios")

    @JvmField
    val COMPRESSION_MODES: List<String> = listOf("stateless", "all")

    @JvmField
    val TOKEN_MODES: List<String> = listOf("totp", "hotp", "stoken", "oidc")

    private fun hexDigit(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    /** Only AnyConnect takes a query: the camouflage secret of ocserv, as in https://vpn.example.com/?secret (#226). */
    @JvmStatic
    fun takesServerQuery(flavor: String): Boolean = flavor.isEmpty() || flavor == "anyconnect"

    /** The core parses [OpenConnect.composeServer] with net/url and refuses a fragment, and a query of the other flavors. */
    @JvmStatic
    fun openConnectServerPath(text: String, flavor: String): String {
        val whole = VpnFileImport.trimmed(text)
        if (whole.contains('#')) return vtr(R.string.validation_oc_server_path_fragment)
        if (whole.contains('?') && !takesServerQuery(flavor)) return vtr(R.string.validation_oc_server_path_query)
        val path = whole.substringBefore('?')
        var i = path.indexOf('%')
        while (i >= 0) {
            if (i + 2 >= path.length || !hexDigit(path[i + 1]) || !hexDigit(path[i + 2])) {
                return vtr(R.string.validation_oc_server_path_percent)
            }
            i = path.indexOf('%', i + 1)
        }
        return ""
    }

    /** Warning: the core raises a smaller MTU to 576. */
    @JvmStatic
    fun openConnectMtuFloor(text: String): String {
        val value = Validation.toInt(text) ?: 0L
        if (value <= 0 || value >= 576) return ""
        return vtr(R.string.validation_oc_mtu_floor)
    }

    /** sing-openconnect parsePeerFingerprint. */
    @JvmStatic
    fun openConnectFingerprint(line: String): String {
        val value = QtStrings.trimmed(line)
        if (value.isEmpty()) return ""
        var encoded = value
        var maximum = 40
        var base64 = false
        when {
            value.startsWith("sha1:") -> encoded = value.substring(5)
            value.startsWith("sha256:") -> {
                encoded = value.substring(7)
                maximum = 64
            }

            value.startsWith("pin-sha256:") -> {
                encoded = value.substring(11)
                maximum = 44
                base64 = true
            }

            value.contains(':') -> return vtr(R.string.validation_oc_fingerprint_colons)
        }
        var ok = encoded.length in 4..maximum
        var i = 0
        while (ok && i < encoded.length) {
            val c = encoded[i]
            val isBase64 = c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' || c == '+' || c == '/' ||
                (c == '=' && i >= encoded.length - 2)
            ok = if (base64) isBase64 else hexDigit(c)
            i++
        }
        if (ok && base64 && encoded.length == maximum) ok = Validation.base64Key(encoded, 32).isEmpty()
        if (ok) return ""
        if (base64) return vtr(R.string.validation_oc_fingerprint_pin)
        return vtr(R.string.validation_oc_fingerprint_hex, maximum.toString())
    }

    @JvmStatic
    fun openConnectReportedOs(flavor: String, os: String): String {
        if (flavor.isNotEmpty() && flavor != "anyconnect" && flavor != "gp" && flavor != "pulse") return ""
        return Validation.oneOf(os, REPORTED_OS)
    }

    /** Warning: sing-openconnect NewClient raises a shorter interval to 2s. */
    @JvmStatic
    fun openConnectDpdFloor(text: String): String {
        val ns = Validation.parseDurationNs(QtStrings.trimmed(text)) ?: 0L
        if (ns <= 0 || ns >= 2000000000L) return ""
        return vtr(R.string.validation_oc_dpd_floor)
    }

    @JvmStatic
    fun openConnectCertificatePair(certificate: List<String>, certificatePath: String, key: List<String>, keyPath: String): String {
        val hasCertificate = certificate.isNotEmpty() || QtStrings.trimmed(certificatePath).isNotEmpty()
        val hasKey = key.isNotEmpty() || QtStrings.trimmed(keyPath).isNotEmpty()
        if (hasCertificate == hasKey) return ""
        return vtr(if (hasCertificate) R.string.validation_oc_certificate_needs_key else R.string.validation_oc_key_needs_certificate)
    }

    @JvmStatic
    fun openConnectFormEntry(formId: String, submissionKey: String, name: String, value: String, promote: Boolean): String {
        if (submissionKey.isEmpty() && (formId.isEmpty() || name.isEmpty())) return vtr(R.string.validation_oc_form_entry_target)
        if (promote && value.isNotEmpty()) return vtr(R.string.validation_oc_form_entry_promoted)
        return ""
    }

    @JvmStatic
    fun openConnectToken(profile: OpenConnect): String {
        val token = profile.token
        if (token.mode.isEmpty()) return ""
        Validation.oneOf(token.mode, TOKEN_MODES).let { if (it.isNotEmpty()) return it }
        if (token.secret.isNotEmpty() && token.secret_path.isNotEmpty()) return vtr(R.string.validation_oc_token_secret_both)
        if (token.secret.isEmpty() && token.secret_path.isEmpty()) return vtr(R.string.validation_oc_token_secret_missing)
        return ""
    }

    /** Warning: token fields set without a mode, which exportToJson drops together with the whole token. */
    @JvmStatic
    fun openConnectTokenUnused(profile: OpenConnect): String {
        val token = profile.token
        if (token.mode.isNotEmpty()) return ""
        val used = token.secret.isNotEmpty() || token.secret_path.isNotEmpty() || token.pin.isNotEmpty() ||
            token.password.isNotEmpty() || token.device_id.isNotEmpty() || token.counter > 0
        if (!used) return ""
        return vtr(R.string.validation_oc_token_unused)
    }

    /** Warning: only hotp tokens count. */
    @JvmStatic
    fun openConnectTokenCounter(profile: OpenConnect): String {
        val token = profile.token
        if (token.counter <= 0 || token.mode.isEmpty() || token.mode == "hotp") return ""
        return vtr(R.string.validation_oc_token_counter)
    }

    /** build() emits all three as soon as one is set, and the core refuses an empty one. */
    @JvmStatic
    fun openConnectMobile(profile: OpenConnect): String {
        val mobile = profile.mobile
        val set = listOf(mobile.platform_version, mobile.device_type, mobile.device_unique_id).count { it.isNotEmpty() }
        if (set == 0 || set == 3) return ""
        return vtr(R.string.validation_oc_mobile_partial)
    }

    @JvmStatic
    fun openConnectCompression(profile: OpenConnect): String {
        if (!profile.compression_disabled || profile.compression_mode != "all") return ""
        return vtr(R.string.validation_oc_compression_disabled)
    }
}

/**
 * openconnect (include/configs/outbounds/openconnect.h, src/configs/outbounds/openconnect.cpp): a sing-box
 * endpoint. The core takes a single HTTPS URL, which is stored split into [server], [serverPort] and
 * [server_path] ([setServerUrl]) and rebuilt by [composeServer]. The share "link" is an openconnect command line,
 * an openconnect config file ([parseArguments]) or an AnyConnect XML profile ([parseAnyConnectXml]).
 */
class OpenConnect : Outbound("openconnect") {

    /** OpenConnectToken (openconnect.h). */
    class Token {
        @JvmField var mode: String = ""
        @JvmField var secret: String = ""
        @JvmField var secret_path: String = ""
        @JvmField var pin: String = ""
        @JvmField var password: String = ""
        @JvmField var device_id: String = ""
        @JvmField var counter: Long = 0

        /** OpenConnectToken::ParseFromJson. */
        fun parseFromJson(obj: JsonObject): Boolean {
            if (obj.isEmpty()) return false
            if (obj.contains("mode")) mode = QtStrings.trimmed(obj.string("mode"))
            if (obj.contains("secret")) secret = obj.string("secret")
            if (obj.contains("secret_path")) secret_path = obj.string("secret_path")
            if (obj.contains("pin")) pin = obj.string("pin")
            if (obj.contains("password")) password = obj.string("password")
            if (obj.contains("device_id")) device_id = obj.string("device_id")
            if (obj.contains("counter")) counter = obj.integer("counter")
            return true
        }

        /** OpenConnectToken::ExportToJson. */
        fun exportToJson(): JsonObject {
            val obj = JsonObject()
            if (mode.isEmpty()) return obj
            obj["mode"] = mode
            if (secret.isNotEmpty()) obj["secret"] = secret
            if (secret_path.isNotEmpty()) obj["secret_path"] = secret_path
            if (pin.isNotEmpty()) obj["pin"] = pin
            if (password.isNotEmpty()) obj["password"] = password
            if (device_id.isNotEmpty()) obj["device_id"] = device_id
            if (counter > 0) obj["counter"] = counter
            return obj
        }
    }

    /** OpenConnectMobile (openconnect.h). */
    class Mobile {
        @JvmField var platform_version: String = ""
        @JvmField var device_type: String = ""
        @JvmField var device_unique_id: String = ""

        /** OpenConnectMobile::ParseFromJson. */
        fun parseFromJson(obj: JsonObject): Boolean {
            if (obj.isEmpty()) return false
            if (obj.contains("platform_version")) platform_version = obj.string("platform_version")
            if (obj.contains("device_type")) device_type = obj.string("device_type")
            if (obj.contains("device_unique_id")) device_unique_id = obj.string("device_unique_id")
            return true
        }

        /** OpenConnectMobile::ExportToJson. */
        fun exportToJson(): JsonObject {
            val obj = JsonObject()
            if (platform_version.isEmpty() && device_type.isEmpty() && device_unique_id.isEmpty()) return obj
            obj["platform_version"] = platform_version
            obj["device_type"] = device_type
            obj["device_unique_id"] = device_unique_id
            return obj
        }
    }

    /** OpenConnectWrapper (openconnect.h): the shared shape of the `csd` and `hip` objects. */
    class Wrapper {
        @JvmField var wrapper_path: String = ""

        /** OpenConnectWrapper::ParseFromJson. */
        fun parseFromJson(obj: JsonObject): Boolean {
            if (obj.isEmpty()) return false
            if (obj.contains("wrapper_path")) wrapper_path = obj.string("wrapper_path")
            return true
        }

        /** OpenConnectWrapper::ExportToJson. */
        fun exportToJson(): JsonObject {
            val obj = JsonObject()
            if (wrapper_path.isNotEmpty()) obj["wrapper_path"] = wrapper_path
            return obj
        }
    }

    /** OpenConnectTNCCCertificate (openconnect.h). */
    class TnccCertificate {
        @JvmField var certificate: MutableList<String> = ArrayList()
        @JvmField var certificate_path: String = ""

        /** OpenConnectTNCCCertificate::ParseFromJson. */
        fun parseFromJson(obj: JsonObject): Boolean {
            if (obj.isEmpty()) return false
            if (obj.contains("certificate")) certificate = jsonLines(obj["certificate"], "tncc.certificates.certificate")
            if (obj.contains("certificate_path")) certificate_path = obj.string("certificate_path")
            return true
        }

        /** OpenConnectTNCCCertificate::ExportToJson. */
        fun exportToJson(): JsonObject {
            val obj = JsonObject()
            if (certificate.isNotEmpty()) obj["certificate"] = JsonValues.stringArray(certificate)
            if (certificate_path.isNotEmpty()) obj["certificate_path"] = certificate_path
            return obj
        }
    }

    /** OpenConnectTNCC (openconnect.h). */
    class Tncc {
        /** wrapper_path conflicts with every other field here. */
        @JvmField var wrapper_path: String = ""
        @JvmField var device_id: String = ""
        @JvmField var user_agent: String = ""
        @JvmField var machine_identification_enabled: Boolean = false
        @JvmField var certificates: MutableList<TnccCertificate> = ArrayList()

        /** OpenConnectTNCC::ParseFromJson. */
        fun parseFromJson(obj: JsonObject): Boolean {
            if (obj.isEmpty()) return false
            if (obj.contains("wrapper_path")) wrapper_path = obj.string("wrapper_path")
            if (obj.contains("device_id")) device_id = obj.string("device_id")
            if (obj.contains("user_agent")) user_agent = obj.string("user_agent")
            if (obj.contains("machine_identification_enabled")) machine_identification_enabled = obj.bool("machine_identification_enabled")
            if (obj.contains("certificates")) {
                certificates.clear()
                for (item in obj.array("certificates")) {
                    val cert = TnccCertificate()
                    if (cert.parseFromJson(item as? JsonObject ?: JsonObject())) certificates.add(cert)
                }
            }
            return true
        }

        /** OpenConnectTNCC::ExportToJson. */
        fun exportToJson(): JsonObject {
            val obj = JsonObject()
            if (wrapper_path.isNotEmpty()) obj["wrapper_path"] = wrapper_path
            if (device_id.isNotEmpty()) obj["device_id"] = device_id
            if (user_agent.isNotEmpty()) obj["user_agent"] = user_agent
            if (machine_identification_enabled) obj["machine_identification_enabled"] = true
            if (certificates.isNotEmpty()) {
                val certs = JsonArray()
                for (cert in certificates) {
                    val item = cert.exportToJson()
                    if (item.isNotEmpty()) certs.add(item)
                }
                if (certs.isNotEmpty()) obj["certificates"] = certs
            }
            return obj
        }
    }

    /** OpenConnectFortinetHostCheck (openconnect.h). */
    class FortinetHostCheck {
        @JvmField var hostcheck: String = ""
        @JvmField var check_virtual_desktop: String = ""

        /** OpenConnectFortinetHostCheck::ParseFromJson. */
        fun parseFromJson(obj: JsonObject): Boolean {
            if (obj.isEmpty()) return false
            if (obj.contains("hostcheck")) hostcheck = obj.string("hostcheck")
            if (obj.contains("check_virtual_desktop")) check_virtual_desktop = obj.string("check_virtual_desktop")
            return true
        }

        /** OpenConnectFortinetHostCheck::ExportToJson: an empty hostcheck disables the feature, so the rest is meaningless alone. */
        fun exportToJson(): JsonObject {
            val obj = JsonObject()
            if (hostcheck.isEmpty()) return obj
            obj["hostcheck"] = hostcheck
            if (check_virtual_desktop.isNotEmpty()) obj["check_virtual_desktop"] = check_virtual_desktop
            return obj
        }
    }

    /** OpenConnectFormEntry (openconnect.h). */
    class FormEntry {
        @JvmField var form_id: String = ""
        @JvmField var submission_key: String = ""
        @JvmField var name: String = ""
        @JvmField var value: String = ""
        @JvmField var promote: Boolean = false

        /** OpenConnectFormEntry::ParseFromJson. */
        fun parseFromJson(obj: JsonObject): Boolean {
            if (obj.isEmpty()) return false
            if (obj.contains("form_id")) form_id = obj.string("form_id")
            if (obj.contains("submission_key")) submission_key = obj.string("submission_key")
            if (obj.contains("name")) name = obj.string("name")
            if (obj.contains("value")) value = obj.string("value")
            if (obj.contains("promote")) promote = obj.bool("promote")
            return true
        }

        /** OpenConnectFormEntry::ExportToJson. */
        fun exportToJson(): JsonObject {
            val obj = JsonObject()
            if (submission_key.isEmpty() && (form_id.isEmpty() || name.isEmpty())) return obj
            if (form_id.isNotEmpty()) obj["form_id"] = form_id
            if (submission_key.isNotEmpty()) obj["submission_key"] = submission_key
            if (name.isNotEmpty()) obj["name"] = name
            if (value.isNotEmpty()) obj["value"] = value
            if (promote) obj["promote"] = true
            return obj
        }
    }

    /** OpenConnectTLS (openconnect.h); not the sing-box TLS block, so [hasTls] stays false. */
    class Tls {
        @JvmField var insecure: Boolean = false
        @JvmField var server_name: String = ""
        @JvmField var certificate_authority: MutableList<String> = ArrayList()
        @JvmField var client_certificate: MutableList<String> = ArrayList()
        @JvmField var client_key: MutableList<String> = ArrayList()
        @JvmField var client_key_password: String = ""

        /** Each *_path conflicts with its inline value. */
        @JvmField var peer_fingerprint: MutableList<String> = ArrayList()
        @JvmField var system_trust_disabled: Boolean = false
        @JvmField var certificate_authority_path: String = ""
        @JvmField var client_certificate_path: String = ""
        @JvmField var client_key_path: String = ""
        @JvmField var mca_certificate: MutableList<String> = ArrayList()
        @JvmField var mca_certificate_path: String = ""
        @JvmField var mca_key: MutableList<String> = ArrayList()
        @JvmField var mca_key_path: String = ""
        @JvmField var mca_key_password: String = ""

        /** A pasted value takes the place of its file; the core refuses both. */
        fun dropReplacedPaths() {
            if (certificate_authority.isNotEmpty()) certificate_authority_path = ""
            if (client_certificate.isNotEmpty()) client_certificate_path = ""
            if (client_key.isNotEmpty()) client_key_path = ""
        }

        /** OpenConnectTLS::ParseFromJson. */
        fun parseFromJson(obj: JsonObject): Boolean {
            if (obj.isEmpty()) return false
            if (obj.contains("insecure")) insecure = obj.bool("insecure")
            if (obj.contains("server_name")) server_name = obj.string("server_name")
            if (obj.contains("peer_fingerprint")) peer_fingerprint = jsonLines(obj["peer_fingerprint"], "tls.peer_fingerprint")
            if (obj.contains("system_trust_disabled")) system_trust_disabled = obj.bool("system_trust_disabled")
            if (obj.contains("certificate_authority")) certificate_authority = jsonLines(obj["certificate_authority"], "tls.certificate_authority")
            if (obj.contains("certificate_authority_path")) certificate_authority_path = obj.string("certificate_authority_path")
            if (obj.contains("client_certificate")) client_certificate = jsonLines(obj["client_certificate"], "tls.client_certificate")
            if (obj.contains("client_certificate_path")) client_certificate_path = obj.string("client_certificate_path")
            if (obj.contains("client_key")) client_key = jsonLines(obj["client_key"], "tls.client_key")
            if (obj.contains("client_key_path")) client_key_path = obj.string("client_key_path")
            if (obj.contains("client_key_password")) client_key_password = obj.string("client_key_password")
            if (obj.contains("mca_certificate")) mca_certificate = jsonLines(obj["mca_certificate"], "tls.mca_certificate")
            if (obj.contains("mca_certificate_path")) mca_certificate_path = obj.string("mca_certificate_path")
            if (obj.contains("mca_key")) mca_key = jsonLines(obj["mca_key"], "tls.mca_key")
            if (obj.contains("mca_key_path")) mca_key_path = obj.string("mca_key_path")
            if (obj.contains("mca_key_password")) mca_key_password = obj.string("mca_key_password")
            return true
        }

        /** OpenConnectTLS::ExportToJson. */
        fun exportToJson(): JsonObject {
            val obj = JsonObject()
            if (insecure) obj["insecure"] = true
            if (server_name.isNotEmpty()) obj["server_name"] = Hosts.toAceHost(server_name)
            if (peer_fingerprint.isNotEmpty()) obj["peer_fingerprint"] = JsonValues.stringArray(peer_fingerprint)
            if (system_trust_disabled) obj["system_trust_disabled"] = true
            if (certificate_authority.isNotEmpty()) obj["certificate_authority"] = JsonValues.stringArray(certificate_authority)
            if (certificate_authority_path.isNotEmpty()) obj["certificate_authority_path"] = certificate_authority_path
            if (client_certificate.isNotEmpty()) obj["client_certificate"] = JsonValues.stringArray(client_certificate)
            if (client_certificate_path.isNotEmpty()) obj["client_certificate_path"] = client_certificate_path
            if (client_key.isNotEmpty()) obj["client_key"] = JsonValues.stringArray(client_key)
            if (client_key_path.isNotEmpty()) obj["client_key_path"] = client_key_path
            if (client_key_password.isNotEmpty()) obj["client_key_password"] = client_key_password
            if (mca_certificate.isNotEmpty()) obj["mca_certificate"] = JsonValues.stringArray(mca_certificate)
            if (mca_certificate_path.isNotEmpty()) obj["mca_certificate_path"] = mca_certificate_path
            if (mca_key.isNotEmpty()) obj["mca_key"] = JsonValues.stringArray(mca_key)
            if (mca_key_path.isNotEmpty()) obj["mca_key_path"] = mca_key_path
            if (mca_key_password.isNotEmpty()) obj["mca_key_password"] = mca_key_password
            return obj
        }

        /** OpenConnectTLS::Build: the core reads each fingerprint line verbatim, so they go out trimmed. */
        fun build(ctx: BuildContext): JsonObject {
            val obj = exportToJson()
            if (peer_fingerprint.isNotEmpty()) {
                val fingerprints = peer_fingerprint.map { QtStrings.trimmed(it) }.filter { it.isNotEmpty() }
                if (fingerprints.isEmpty()) {
                    obj.remove("peer_fingerprint")
                } else {
                    obj["peer_fingerprint"] = JsonValues.stringArray(fingerprints)
                }
            }
            return obj
        }
    }

    @JvmField var flavor: String = ""
    @JvmField var username: String = ""
    @JvmField var password: String = ""
    @JvmField var auth_group: String = ""
    @JvmField var server_path: String = ""
    @JvmField var mtu: Int = 0
    @JvmField var tls: Tls = Tls()
    /** Throne-only, never sent to the core (openconnect.h); Android has no OTP store, so it only round-trips. */
    @JvmField var otp_profile_id: Int = -1
    @JvmField var only_advertised_routes: Boolean = true
    @JvmField var tunnel_dns: String = TUNNEL_DNS_PREFER

    @JvmField var cookie: String = ""
    @JvmField var token: Token = Token()
    @JvmField var reported_os: String = ""
    @JvmField var user_agent: String = ""
    @JvmField var version: String = ""
    @JvmField var local_hostname: String = ""
    @JvmField var mobile: Mobile = Mobile()
    @JvmField var csd: Wrapper = Wrapper()
    @JvmField var hip: Wrapper = Wrapper()
    @JvmField var tncc: Tncc = Tncc()
    @JvmField var fortinet_host_check: FortinetHostCheck = FortinetHostCheck()
    @JvmField var form_entries: MutableList<FormEntry> = ArrayList()
    @JvmField var no_udp: Boolean = false
    @JvmField var dtls_local_port: Int = 0
    @JvmField var compression_disabled: Boolean = false
    @JvmField var compression_mode: String = ""
    @JvmField var ipv6_disabled: Boolean = false
    @JvmField var http_keepalive_disabled: Boolean = false
    @JvmField var xml_post_disabled: Boolean = false
    @JvmField var external_auth_disabled: Boolean = false
    @JvmField var password_authentication_disabled: Boolean = false
    @JvmField var tcp_keep_alive_enabled: Boolean = false
    @JvmField var pfs: Boolean = false
    @JvmField var base_mtu: Int = 0
    @JvmField var dpd_interval: String = ""
    @JvmField var reconnect_timeout: String = ""
    @JvmField var trojan_interval: String = ""
    @JvmField var queue_length: Int = 0
    @JvmField var allow_insecure_crypto: Boolean = false
    @JvmField var system: Boolean = false
    /** sing-box "name" (system interface name); [name] is the tag (openconnect.h). */
    @JvmField var interface_name: String = ""
    @JvmField var udp_timeout: String = ""
    @JvmField var udp_mapping: String = ""
    @JvmField var udp_filtering: String = ""
    @JvmField var udp_nat_max: Int = 0

    /** openconnect::ParseFromJson: the DB loader too, so only an import drops values. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "openconnect") return false
        super.parseFromJson(obj)
        // Before the server, whose query depends on it.
        if (obj.contains("flavor")) flavor = QtStrings.trimmed(obj.string("flavor"))
        if (obj.contains("server")) setServerUrl(obj.string("server"))
        if (obj.contains("server_path")) server_path = obj.string("server_path")

        if (obj.contains("username")) username = obj.string("username")
        if (obj.contains("password")) password = obj.string("password")
        if (obj.contains("auth_group")) auth_group = obj.string("auth_group")
        if (obj.contains("cookie")) cookie = obj.string("cookie")
        if (obj.contains("token")) token.parseFromJson(obj.obj("token"))
        reported_os = readChecked(obj, "reported_os", reported_os) { OpenConnectChecks.openConnectReportedOs(flavor, it) }
        if (obj.contains("user_agent")) user_agent = obj.string("user_agent")
        if (obj.contains("version")) version = obj.string("version")
        if (obj.contains("local_hostname")) local_hostname = obj.string("local_hostname")
        if (obj.contains("mobile")) mobile.parseFromJson(obj.obj("mobile"))
        if (obj.contains("csd")) csd.parseFromJson(obj.obj("csd"))
        if (obj.contains("hip")) hip.parseFromJson(obj.obj("hip"))
        if (obj.contains("tncc")) tncc.parseFromJson(obj.obj("tncc"))
        if (obj.contains("fortinet_host_check")) fortinet_host_check.parseFromJson(obj.obj("fortinet_host_check"))
        if (obj.contains("no_udp")) no_udp = obj.bool("no_udp")
        dtls_local_port = readChecked(obj, "dtls_local_port", dtls_local_port) { if (it == "0") "" else Validation.port(it) }
        if (obj.contains("compression_disabled")) compression_disabled = obj.bool("compression_disabled")
        compression_mode = readChecked(obj, "compression_mode", compression_mode) {
            Validation.oneOf(it, OpenConnectChecks.COMPRESSION_MODES)
        }
        if (obj.contains("ipv6_disabled")) ipv6_disabled = obj.bool("ipv6_disabled")
        if (obj.contains("http_keepalive_disabled")) http_keepalive_disabled = obj.bool("http_keepalive_disabled")
        if (obj.contains("xml_post_disabled")) xml_post_disabled = obj.bool("xml_post_disabled")
        if (obj.contains("external_auth_disabled")) external_auth_disabled = obj.bool("external_auth_disabled")
        if (obj.contains("password_authentication_disabled")) password_authentication_disabled = obj.bool("password_authentication_disabled")
        if (obj.contains("tcp_keep_alive_enabled")) tcp_keep_alive_enabled = obj.bool("tcp_keep_alive_enabled")
        if (obj.contains("pfs")) pfs = obj.bool("pfs")
        val mtuRule: Rule = { Validation.int(it, 0, 65535) }
        mtu = readChecked(obj, "mtu", mtu, rule = mtuRule)
        base_mtu = readChecked(obj, "base_mtu", base_mtu, rule = mtuRule)
        val durationRule: Rule = { Validation.duration(it) }
        dpd_interval = readChecked(obj, "dpd_interval", dpd_interval, rule = durationRule)
        reconnect_timeout = readChecked(obj, "reconnect_timeout", reconnect_timeout, rule = durationRule)
        trojan_interval = readChecked(obj, "trojan_interval", trojan_interval, rule = durationRule)
        if (obj.contains("queue_length")) queue_length = obj.int("queue_length")
        if (obj.contains("allow_insecure_crypto")) allow_insecure_crypto = obj.bool("allow_insecure_crypto")
        if (obj.contains("tls")) tls.parseFromJson(obj.obj("tls"))
        if (obj.contains("form_entries")) {
            form_entries.clear()
            for (item in obj.array("form_entries")) {
                val entry = FormEntry()
                if (entry.parseFromJson(item as? JsonObject ?: JsonObject())) form_entries.add(entry)
            }
        }
        if (obj.contains("system")) system = obj.bool("system")
        if (obj.contains("name")) interface_name = obj.string("name")
        udp_timeout = readChecked(obj, "udp_timeout", udp_timeout, rule = durationRule)
        if (obj.contains("udp_mapping")) udp_mapping = obj.string("udp_mapping")
        if (obj.contains("udp_filtering")) udp_filtering = obj.string("udp_filtering")
        if (obj.contains("udp_nat_max")) udp_nat_max = obj.int("udp_nat_max")

        if (obj.contains("otp_profile_id")) otp_profile_id = obj.int("otp_profile_id")
        if (obj.contains("only_advertised_routes")) only_advertised_routes = obj.bool("only_advertised_routes")
        // Profiles saved before the mode existed carry the two checkboxes it replaced.
        if (obj.contains("tunnel_dns")) tunnel_dns = obj.string("tunnel_dns")
        else if (obj.bool("block_outside_dns")) tunnel_dns = TUNNEL_DNS_STRICT
        else if (obj.contains("use_tunnel_dns") && !obj.bool("use_tunnel_dns")) tunnel_dns = TUNNEL_DNS_NONE
        return true
    }

    /**
     * openconnect::Validate. The desktop's reminder about an unbound {otp} placeholder is left out: Android never
     * substitutes it.
     */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        fun report(field: String, message: String, value: String = "", severity: Severity = Severity.Error) =
            issues.addIssue(severity, field, message, value)

        report("flavor", Validation.oneOf(flavor, OpenConnectChecks.FLAVORS), flavor)
        report("server_path", OpenConnectChecks.openConnectServerPath(server_path, flavor), server_path)
        val mtuText = mtu.toString()
        report("mtu", Validation.int(mtuText, 0, 65535), mtuText)
        report("mtu", OpenConnectChecks.openConnectMtuFloor(mtuText), mtuText, Severity.Warning)
        val baseMtuText = base_mtu.toString()
        report("base_mtu", Validation.int(baseMtuText, 0, 65535), baseMtuText)
        report("base_mtu", OpenConnectChecks.openConnectMtuFloor(baseMtuText), baseMtuText, Severity.Warning)
        if (dtls_local_port != 0) {
            val portText = dtls_local_port.toString()
            report("dtls_local_port", Validation.port(portText), portText)
        }
        report("reported_os", OpenConnectChecks.openConnectReportedOs(flavor, reported_os), reported_os)
        report("compression_mode", Validation.oneOf(compression_mode, OpenConnectChecks.COMPRESSION_MODES), compression_mode)
        report("dpd_interval", Validation.duration(dpd_interval), dpd_interval)
        report("dpd_interval", OpenConnectChecks.openConnectDpdFloor(dpd_interval), dpd_interval, Severity.Warning)
        report("reconnect_timeout", Validation.duration(reconnect_timeout), reconnect_timeout)
        report("trojan_interval", Validation.duration(trojan_interval), trojan_interval)
        report("udp_timeout", Validation.duration(udp_timeout), udp_timeout)
        report("tls.server_name", CommonChecks.serverName(tls.server_name), tls.server_name)
        for (line in tls.peer_fingerprint) {
            val message = OpenConnectChecks.openConnectFingerprint(line)
            if (message.isNotEmpty()) {
                report("tls.peer_fingerprint", message, line)
                break
            }
        }

        report("tls.certificate_authority", OpenVpnChecks.vpnMaterialConflict(tls.certificate_authority, tls.certificate_authority_path))
        report("tls.client_certificate", OpenVpnChecks.vpnMaterialConflict(tls.client_certificate, tls.client_certificate_path))
        report("tls.client_key", OpenVpnChecks.vpnMaterialConflict(tls.client_key, tls.client_key_path))
        report("tls.mca_certificate", OpenVpnChecks.vpnMaterialConflict(tls.mca_certificate, tls.mca_certificate_path))
        report("tls.mca_key", OpenVpnChecks.vpnMaterialConflict(tls.mca_key, tls.mca_key_path))
        report(
            "tls.client_certificate",
            OpenConnectChecks.openConnectCertificatePair(tls.client_certificate, tls.client_certificate_path, tls.client_key, tls.client_key_path),
        )
        report(
            "tls.mca_certificate",
            OpenConnectChecks.openConnectCertificatePair(tls.mca_certificate, tls.mca_certificate_path, tls.mca_key, tls.mca_key_path),
        )
        report("tls.certificate_authority", TlsChecks.pemCertificates(tls.certificate_authority))
        report("tls.client_certificate", TlsChecks.pemCertificates(tls.client_certificate))
        report("tls.client_key", TlsChecks.pemPrivateKey(tls.client_key))
        report("tls.mca_certificate", TlsChecks.pemCertificates(tls.mca_certificate))
        report("tls.mca_key", TlsChecks.pemPrivateKey(tls.mca_key))
        for ((i, certificate) in tncc.certificates.withIndex()) {
            report("tncc.certificates[$i]", OpenVpnChecks.vpnMaterialConflict(certificate.certificate, certificate.certificate_path))
            report("tncc.certificates[$i]", TlsChecks.pemCertificates(certificate.certificate))
        }
        report("token", OpenConnectChecks.openConnectToken(this), token.mode)
        report("token", OpenConnectChecks.openConnectTokenUnused(this), severity = Severity.Warning)
        report("token.counter", OpenConnectChecks.openConnectTokenCounter(this), severity = Severity.Warning)
        report("mobile", OpenConnectChecks.openConnectMobile(this))
        report("compression_mode", OpenConnectChecks.openConnectCompression(this), compression_mode)
        for ((i, entry) in form_entries.withIndex()) {
            report(
                "form_entries[$i]",
                OpenConnectChecks.openConnectFormEntry(entry.form_id, entry.submission_key, entry.name, entry.value, entry.promote),
            )
        }
        // Android-only: build drops the flag.
        if (system) report("system", vtr(R.string.validation_system_interface_android), severity = Severity.Warning)
        // Android-only: the file stayed on the computer the config was written for.
        val paths = listOf(
            "tls.certificate_authority" to tls.certificate_authority_path,
            "tls.client_certificate" to tls.client_certificate_path,
            "tls.client_key" to tls.client_key_path,
            "tls.mca_certificate" to tls.mca_certificate_path,
            "tls.mca_key" to tls.mca_key_path,
            "token.secret" to token.secret_path,
        )
        for ((field, path) in paths) if (path.isNotEmpty()) report(field, vtr(R.string.validation_ikev2_file_paths), path, Severity.Warning)
    }

    /** openconnect::Fields: what the stored form and the core's form share. */
    private fun fields(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "openconnect"
        if (flavor.isNotEmpty()) obj["flavor"] = flavor
        if (username.isNotEmpty()) obj["username"] = username
        if (password.isNotEmpty()) obj["password"] = password
        if (auth_group.isNotEmpty()) obj["auth_group"] = auth_group
        if (cookie.isNotEmpty()) obj["cookie"] = cookie
        val tokenObj = token.exportToJson()
        if (tokenObj.isNotEmpty()) obj["token"] = tokenObj
        if (reported_os.isNotEmpty()) obj["reported_os"] = reported_os
        if (user_agent.isNotEmpty()) obj["user_agent"] = user_agent
        if (version.isNotEmpty()) obj["version"] = version
        if (local_hostname.isNotEmpty()) obj["local_hostname"] = local_hostname
        val mobileObj = mobile.exportToJson()
        if (mobileObj.isNotEmpty()) obj["mobile"] = mobileObj
        val csdObj = csd.exportToJson()
        if (csdObj.isNotEmpty()) obj["csd"] = csdObj
        val hipObj = hip.exportToJson()
        if (hipObj.isNotEmpty()) obj["hip"] = hipObj
        val tnccObj = tncc.exportToJson()
        if (tnccObj.isNotEmpty()) obj["tncc"] = tnccObj
        val fortinetObj = fortinet_host_check.exportToJson()
        if (fortinetObj.isNotEmpty()) obj["fortinet_host_check"] = fortinetObj
        if (no_udp) obj["no_udp"] = true
        if (dtls_local_port > 0) obj["dtls_local_port"] = dtls_local_port
        if (compression_disabled) obj["compression_disabled"] = true
        if (compression_mode.isNotEmpty()) obj["compression_mode"] = compression_mode
        if (ipv6_disabled) obj["ipv6_disabled"] = true
        if (http_keepalive_disabled) obj["http_keepalive_disabled"] = true
        if (xml_post_disabled) obj["xml_post_disabled"] = true
        if (external_auth_disabled) obj["external_auth_disabled"] = true
        if (password_authentication_disabled) obj["password_authentication_disabled"] = true
        if (tcp_keep_alive_enabled) obj["tcp_keep_alive_enabled"] = true
        if (pfs) obj["pfs"] = true
        if (mtu > 0) obj["mtu"] = mtu
        if (base_mtu > 0) obj["base_mtu"] = base_mtu
        if (dpd_interval.isNotEmpty()) obj["dpd_interval"] = dpd_interval
        if (reconnect_timeout.isNotEmpty()) obj["reconnect_timeout"] = reconnect_timeout
        if (trojan_interval.isNotEmpty()) obj["trojan_interval"] = trojan_interval
        if (queue_length > 0) obj["queue_length"] = queue_length
        if (allow_insecure_crypto) obj["allow_insecure_crypto"] = true
        if (form_entries.isNotEmpty()) {
            val entries = JsonArray()
            for (entry in form_entries) {
                val item = entry.exportToJson()
                if (item.isNotEmpty()) entries.add(item)
            }
            if (entries.isNotEmpty()) obj["form_entries"] = entries
        }
        if (interface_name.isNotEmpty()) obj["name"] = interface_name
        if (udp_timeout.isNotEmpty()) obj["udp_timeout"] = udp_timeout
        if (udp_mapping.isNotEmpty()) obj["udp_mapping"] = udp_mapping
        if (udp_filtering.isNotEmpty()) obj["udp_filtering"] = udp_filtering
        if (udp_nat_max > 0) obj["udp_nat_max"] = udp_nat_max
        return obj
    }

    /** openconnect::ExportToJson. */
    override fun exportToJson(): JsonObject {
        val obj = fields()
        obj.merge(baseExportToJson())
        if (server_path.isNotEmpty()) obj["server_path"] = server_path
        val tlsObj = tls.exportToJson()
        if (tlsObj.isNotEmpty()) obj["tls"] = tlsObj
        if (system) obj["system"] = true

        if (otp_profile_id >= 0) obj["otp_profile_id"] = otp_profile_id
        obj["only_advertised_routes"] = only_advertised_routes
        obj["tunnel_dns"] = tunnel_dns
        return obj
    }

    /** openconnect::Build. */
    override fun build(ctx: BuildContext): BuildResult {
        // No `system` on Android: the app cannot open a system TUN, so the core runs the endpoint on its userspace stack.
        val obj = fields()
        if (name.isNotEmpty()) obj["tag"] = name
        obj.merge(dial.build(ctx))
        val url = composeServer()
        if (url.isNotEmpty()) obj["server"] = url
        val tlsObj = tls.build(ctx)
        if (tlsObj.isNotEmpty()) obj["tls"] = tlsObj
        return BuildResult(obj)
    }

    /** openconnect::ComposeServer: `host[:port unless 443][/path][?query]`. */
    fun composeServer(): String {
        if (server.isEmpty()) return ""
        var url = Hosts.wrapIpv6(server)
        if (serverPort > 0 && serverPort != OcImport.DEFAULT_PORT) url += ":$serverPort"
        if (server_path.isNotEmpty()) {
            url += if (server_path.startsWith("/")) server_path else "/$server_path"
        }
        return url
    }

    /** openconnect::SetServerUrl: a URL or bare host[:port][/path][?query]; an unparsable value leaves the fields alone. */
    fun setServerUrl(url: String) {
        var text = VpnFileImport.trimmed(url)
        if (text.isEmpty()) return
        if (!text.contains("://")) {
            // A bare IPv6 literal has to be bracketed before QUrl will parse it.
            text = "https://" + Hosts.wrapIpv6(text)
        }
        val parsed = LinkParser.parse(text)
        if (!parsed.isValid || parsed.host.isEmpty()) return
        server = parsed.host
        if (parsed.port > 0) serverPort = parsed.port
        // composeServer re-emits the path, so escaped delimiters such as %3F and %2F stay escaped.
        server_path = parsed.pathEncodeDelimiters()
        if (server_path == "/") server_path = ""
        // As written: ocserv compares the secret with the raw query.
        val query = text.substringBefore('#').substringAfter('?', "")
        if (query.isNotEmpty() && OpenConnectChecks.takesServerQuery(flavor)) server_path += "?$query"
    }

    /** openconnect::DisplayAddress, without the camouflage secret. */
    override fun displayAddress(): String = composeServer().substringBefore("/?").substringBefore('?')

    /** openconnect::DisplayType. */
    override fun displayType(): String = "OpenConnect"

    /** openconnect::GetSecurity: the core still checks a pinned fingerprint when insecure is set. */
    override fun security(): SecurityInfo {
        if (tls.insecure && tls.peer_fingerprint.isEmpty()) return SecurityInfo("Insecure TLS", "", SecurityLevel.Weak)
        return SecurityInfo("TLS", "", SecurityLevel.Secure)
    }

    /** openconnect::IsEndpoint. */
    override fun isEndpoint(): Boolean = true

    /** composeServer leaves the port out, which means the HTTPS default, 443. */
    override fun serverPortOptional(): Boolean = true

    /** openconnect::StripForeignState: the authenticator binding belongs to another installation, and each wrapper is an executable the core starts during authentication. */
    override fun stripForeignState(issues: MutableList<Issue>) {
        super.stripForeignState(issues)
        if (otp_profile_id >= 0) {
            otp_profile_id = -1
            issues.add(Issue(Severity.Warning, "otp_profile_id", vtr(R.string.validation_oc_otp_removed)))
        }
        if (csd.wrapper_path.isNotEmpty()) {
            issues.add(Issue(Severity.Warning, "csd.wrapper_path", vtr(R.string.validation_oc_csd_wrapper_removed), csd.wrapper_path))
            csd.wrapper_path = ""
        }
        if (hip.wrapper_path.isNotEmpty()) {
            issues.add(Issue(Severity.Warning, "hip.wrapper_path", vtr(R.string.validation_oc_hip_wrapper_removed), hip.wrapper_path))
            hip.wrapper_path = ""
        }
        if (tncc.wrapper_path.isNotEmpty()) {
            issues.add(Issue(Severity.Warning, "tncc.wrapper_path", vtr(R.string.validation_oc_tncc_wrapper_removed), tncc.wrapper_path))
            tncc.wrapper_path = ""
        }
    }

    /**
     * ParseOpenConnectProfile (vpnFileImport.cpp) applied to this profile: the [arguments] of an `openconnect` command or
     * a config file ([find]). Every note the desktop would show is appended to [notes]; a fatal problem appends its
     * reason last.
     */
    fun parseArguments(arguments: List<String>, notes: MutableList<String>): Boolean {
        tls.peer_fingerprint.clear()
        form_entries.clear()

        val unread = ArrayList<String>()
        val fatal = OcImport.walkArgs(arguments, this, notes, unread)
        unread.mapTo(notes) { vtr(R.string.validation_oc_option_unknown, it) }
        if (fatal.isNotEmpty()) {
            notes.add(fatal)
            return false
        }

        if (server.isEmpty()) {
            notes.add(vtr(R.string.validation_oc_no_server))
            return false
        }
        // The protocol can stand behind the server.
        if (!OpenConnectChecks.takesServerQuery(flavor)) server_path = server_path.substringBefore('?')
        if (name.isEmpty()) name = server
        if (token.secret.isNotEmpty()) token.secret_path = ""
        return true
    }

    companion object {
        /**
         * ParseAnyConnectXml (vpnFileImport.cpp): an AnyConnect / Cisco Secure Client XML profile lists one host per
         * entry; one profile per usable entry is appended to [out]. True when at least one was produced.
         */
        @JvmStatic
        fun parseAnyConnectXml(xml: String, out: MutableList<OpenConnect>, notes: MutableList<String>): Boolean {
            val entries = ArrayList<OcImport.HostEntry>()
            if (!OcImport.readAnyConnectHosts(xml, entries, notes)) return false
            for (entry in entries) {
                val host = OpenConnect()
                if (OcImport.applyHostEntry(entry, host, notes)) out.add(host)
            }
            return out.isNotEmpty()
        }

        /** A piece of a text: one openconnect profile as its [arguments], or [text] that holds something else. */
        class Piece(val arguments: List<String>?, val text: String = "")

        /**
         * The openconnect commands or the config file in [text] with what stands between them; null when it has neither.
         * [isLink] tells the share links, which belong to no command.
         */
        fun find(text: String, isLink: (String) -> Boolean): List<Piece>? {
            if (!text.contains("openconnect") && !text.contains("protocol")) return null
            val lines = text.split('\n').map { OcImport.Line(it, isLink) }
            fun rest(lines: List<OcImport.Line>) = Piece(null, lines.joinToString("\n") { it.source })
            fun around(piece: Piece, isRead: (OcImport.Line) -> Boolean): List<Piece> {
                val at = lines.indexOfFirst(isRead)
                return listOf(rest(lines.take(at)), piece, rest(lines.drop(at).filterNot(isRead)))
            }
            val own = lines.filter { it.isOwn }
            val alone = own.size == 1 && lines.none { it.isLink }

            // A mail or a page breaks a command at any blank: the text is one command when it names the program once and no word is left over.
            val isOne = own.firstOrNull()?.isCommand == true && own.drop(1).none { "openconnect " in it.text }
            val whole = if (isOne) OcImport.argumentsIn(own, alone) else null
            if (whole != null && OcImport.isComplete(whole)) return around(Piece(whole)) { it.isOwn }

            if (own.any { it.isFile }) {
                val arguments = OcImport.split(own, alone).flatMap { (command, between) -> command ?: between.map { OcImport.fileArgument(it.text) } }
                return around(Piece(arguments)) { it.isOwn }
            }

            val blocks = OcImport.split(lines, alone)
            val (labelled, plain) = blocks.mapNotNull { it.first }.partition(OcImport::isLabelled)
            val servers = plain.mapNotNullTo(HashSet(), OcImport::serverIn)
            if (isOne && servers.isEmpty() && lines.none { it.isLink || '{' in it.text }) {
                // One that names its server in its own line takes nothing but options from the mail around it.
                val namesServer = labelled.any { OcImport.serverIn(it) != null }
                fun isRead(line: OcImport.Line) = if (namesServer) line === own[0] || line.holdsOptions else line.isOwn
                val note = OcImport.noteIn(own.filter(::isRead))
                if (note != null) return around(Piece(note)) { isRead(it) || it.isPage }
            }
            if (blocks.any { it.first != null }) {
                // "openconnect server: vpn.example.com" says nothing new beside a command for that server.
                return blocks.filterNot { (command) -> command != null && OcImport.isLabelled(command) && OcImport.serverIn(command) in servers }
                    .map { (command, between) -> if (command != null) Piece(command) else rest(between.filterNot { it.isPage }) }
            }
            // Only to say why it cannot be read.
            val unread = own.firstOrNull { it.namesProtocol } ?: return null
            return around(Piece(listOf(OcImport.fileArgument(unread.text)))) { it === unread }
        }
    }
}

/** The openconnect half of vpnFileImport.cpp's anonymous namespace (`vpnfiOc*`). */
private object OcImport {
    /** kOpenConnectDefaultPort (openconnect.cpp). */
    const val DEFAULT_PORT = 443

    class HostEntry {
        @JvmField var name: String = ""
        @JvmField var address: String = ""
        @JvmField var group: String = ""
        @JvmField var protocol: String = ""
        @JvmField var fingerprints: MutableList<String> = ArrayList()
    }

    /** vpnfiOcOptionHasValue. */
    val OPTION_HAS_VALUE: Set<String> = setOf(
        "authgroup", "base-mtu", "cafile", "cert-expire-warning", "certificate", "compression", "config",
        "cookie", "csd-user", "csd-wrapper", "dpd", "dtls-local-port", "force-dpd", "force-trojan",
        "form-entry", "gnutls-priority", "http-auth", "interface", "key-password", "key-type",
        "local-hostname", "localname", "mca-certificate", "mca-key", "mca-key-password", "mtu", "os",
        "pid-file", "protocol", "proxy", "proxy-auth", "queue-len", "reconnect-timeout", "resolve", "script",
        "server", "servercert", "setuid", "sni", "sslkey", "token-mode", "token-secret", "user", "useragent",
        "user-agent", "usergroup", "version-string", "xmlconfig",
    )

    /** vpnfiOcIgnored. */
    val IGNORED: Set<String> = setOf(
        "authenticate", "background", "cert-expire-warning", "config", "cookie-on-stdin", "cookieonly",
        "csd-user", "deflate", "dump-http-traffic", "gnutls-debug", "gnutls-priority", "help", "interface",
        "key-password-from-fsid", "key-type", "libproxy", "no-deflate", "no-proxy", "non-inter", "passtos",
        "passwd-on-stdin", "pid-file", "printcookie", "quiet", "resolve", "script", "script-tun", "setuid",
        "syslog", "timestamp", "verbose", "version", "xmlconfig",
    )

    /** vpnfiOcFlags: kept apart so only an unknown option may swallow a detached argument. */
    val FLAGS: Set<String> = setOf(
        "allow-insecure-crypto", "disable-ipv6", "juniper", "no-compression", "no-dtls", "no-external-auth",
        "no-http-keepalive", "no-passwd", "no-system-trust", "no-xmlpost", "pfs",
    )

    /** vpnfiOcLongName. */
    fun longName(shortName: Char): String = when (shortName) {
        'b' -> "background"
        'C' -> "cookie"
        'c' -> "certificate"
        'e' -> "cert-expire-warning"
        'F' -> "form-entry"
        'g' -> "usergroup"
        'h' -> "help"
        'i' -> "interface"
        'k' -> "sslkey"
        'l' -> "syslog"
        'm' -> "mtu"
        'p' -> "key-password"
        'P' -> "proxy"
        'Q' -> "queue-len"
        'q' -> "quiet"
        'S' -> "script-tun"
        's' -> "script"
        't' -> "token-mode"
        'U' -> "setuid"
        'u' -> "user"
        'V' -> "version"
        'v' -> "verbose"
        'x' -> "xmlconfig"
        else -> ""
    }

    /** `--usergroup` outranks the URL path whichever came first. */
    private fun setServer(out: OpenConnect, url: String) {
        val group = out.server_path
        out.setServerUrl(url)
        if (group.isNotEmpty()) out.server_path = group
    }

    /**
     * vpnfiApplyOcOption: a value the endpoint would refuse is dropped with a note ([VpnFileImport.accept]). Returns
     * the reason the profile cannot be imported, or "".
     */
    fun applyOption(out: OpenConnect, name: String, value: String, hasValue: Boolean, notes: MutableList<String>): String {
        when (name) {
            "protocol" -> {
                // Another flavor would speak AnyConnect to the server, which never connects.
                val flavor = value.lowercase()
                if (flavor in OpenConnectChecks.FLAVORS) out.flavor = flavor
                else return vtr(R.string.validation_oc_protocol_unsupported, value)
            }
            "juniper" -> out.flavor = "nc"
            "server" -> setServer(out, value)
            "user" -> out.username = value
            "authgroup" -> out.auth_group = value
            "usergroup" -> out.server_path = value
            "cookie" -> out.cookie = value
            "certificate" -> out.tls.client_certificate_path = value
            "sslkey" -> out.tls.client_key_path = value
            "key-password" -> out.tls.client_key_password = value
            "mca-certificate" -> out.tls.mca_certificate_path = value
            "mca-key" -> out.tls.mca_key_path = value
            "mca-key-password" -> out.tls.mca_key_password = value
            "cafile" -> out.tls.certificate_authority_path = value
            "servercert" -> if (value.isNotEmpty()) out.tls.peer_fingerprint.add(value)
            "no-system-trust" -> out.tls.system_trust_disabled = true
            "sni" -> out.tls.server_name = value
            "no-dtls" -> out.no_udp = true
            "dtls-local-port" -> if (VpnFileImport.accept(name, value, Validation.port(value), notes)) out.dtls_local_port = QtStrings.toInt(value)
            "compression" -> {
                val mode = value.lowercase()
                if (mode == "none") out.compression_disabled = true
                else if (mode == "stateless" || mode == "all") out.compression_mode = mode
                else notes.add(vtr(R.string.validation_oc_compression_unknown, value))
            }
            "no-compression" -> out.compression_disabled = true
            "disable-ipv6" -> out.ipv6_disabled = true
            "no-http-keepalive" -> out.http_keepalive_disabled = true
            "no-xmlpost" -> out.xml_post_disabled = true
            "no-external-auth" -> out.external_auth_disabled = true
            "no-passwd" -> out.password_authentication_disabled = true
            "pfs" -> out.pfs = true
            "allow-insecure-crypto" -> out.allow_insecure_crypto = true
            "mtu" -> if (VpnFileImport.accept(name, value, Validation.int(value, 0, 65535), notes)) out.mtu = QtStrings.toInt(value)
            "base-mtu" -> if (VpnFileImport.accept(name, value, Validation.int(value, 0, 65535), notes)) out.base_mtu = QtStrings.toInt(value)
            "dpd", "force-dpd" -> {
                val interval = VpnFileImport.duration(name, value, notes)
                // The core raises a shorter interval to 2s itself.
                val ns = Validation.parseDurationNs(interval) ?: 0L
                if (ns > 0 && ns < 2000000000L) {
                    notes.add(vtr(R.string.validation_oc_dpd_raised, name, value))
                    out.dpd_interval = "2s"
                } else {
                    out.dpd_interval = interval
                }
            }
            "reconnect-timeout" -> out.reconnect_timeout = VpnFileImport.duration(name, value, notes)
            "force-trojan" -> out.trojan_interval = VpnFileImport.duration(name, value, notes)
            "queue-len" -> if (VpnFileImport.accept(name, value, Validation.int(value, 0, 2147483647L), notes)) out.queue_length = QtStrings.toInt(value)
            "useragent", "user-agent" -> out.user_agent = value
            "version-string" -> out.version = value
            "local-hostname", "localname" -> out.local_hostname = value
            "os" -> {
                if (value.lowercase() in OpenConnectChecks.REPORTED_OS) out.reported_os = value.lowercase()
                else notes.add(vtr(R.string.validation_oc_reported_os_unknown, value))
            }
            "csd-wrapper" -> out.csd.wrapper_path = value
            "token-mode" -> {
                // OpenConnect's `rsa` is the endpoint's `stoken`.
                val mode = value.lowercase()
                if (mode == "rsa" || mode == "stoken") out.token.mode = "stoken"
                else if (mode == "totp" || mode == "hotp" || mode == "oidc") out.token.mode = mode
                else notes.add(vtr(R.string.validation_oc_token_mode_unsupported, value))
            }
            "token-secret" -> {
                if (value.startsWith('@')) out.token.secret_path = value.substring(1)
                else out.token.secret = value
            }
            "form-entry" -> {
                val colon = value.indexOf(':')
                val equals = value.indexOf('=', colon + 1)
                if (colon < 0 || equals < 0) {
                    notes.add(vtr(R.string.validation_oc_form_entry_format, value))
                    return ""
                }
                val entry = OpenConnect.FormEntry()
                entry.form_id = value.substring(0, colon)
                entry.name = value.substring(colon + 1, equals)
                entry.value = value.substring(equals + 1)
                out.form_entries.add(entry)
            }
            "proxy", "proxy-auth", "http-auth" -> notes.add(vtr(R.string.validation_oc_proxy_ignored, name))
            else -> {
                if (name in IGNORED) return ""
                notes.add(vtr(R.string.validation_oc_option_unknown, if (hasValue) "$name=$value" else name))
            }
        }
        return ""
    }

    /**
     * vpnfiWalkOcArgs: GNU long options, bundled short options and the positional server; returns the last fatal reason or
     * "". [unread] gets the words that belong to nothing.
     */
    fun walkArgs(argv: List<String>, out: OpenConnect, notes: MutableList<String>, unread: MutableList<String>): String {
        var fatal = ""
        fun apply(name: String, value: String, hasValue: Boolean) {
            applyOption(out, name, value, hasValue, notes).let { if (it.isNotEmpty()) fatal = it }
        }
        val lastAddress = argv.indexOfLast(::isAddress)
        var i = 0
        while (i < argv.size) {
            val token = argv[i]
            if (token.startsWith("--")) {
                var name = token.substring(2)
                var value = ""
                var hasValue = false
                val equals = name.indexOf('=')
                if (equals >= 0) {
                    value = name.substring(equals + 1)
                    name = name.substring(0, equals)
                    hasValue = true
                } else if (name in OPTION_HAS_VALUE && i + 1 < argv.size) {
                    value = argv[++i]
                    hasValue = true
                } else if (name !in FLAGS && name !in IGNORED && i + 2 < argv.size && !argv[i + 1].startsWith('-') &&
                    (!isAddress(argv[i + 1]) || lastAddress >= i + 2)
                ) {
                    // Swallow a detached value only while a trailing positional is left.
                    value = argv[++i]
                    hasValue = true
                }
                apply(name, value, hasValue)
                i++
                continue
            }
            if (token.length > 1 && token.startsWith('-')) {
                var c = 1
                while (c < token.length) {
                    val name = longName(token[c])
                    if (name.isEmpty()) {
                        notes.add(vtr(R.string.validation_oc_option_unknown, "-${token[c]}"))
                        break
                    }
                    if (name !in OPTION_HAS_VALUE) {
                        apply(name, "", false)
                        c++
                        continue
                    }
                    var value = ""
                    if (c + 1 < token.length) value = token.substring(c + 1)
                    else if (i + 1 < argv.size) value = argv[++i]
                    apply(name, value, true)
                    break
                }
                i++
                continue
            }
            // The shell's `< file` and `2>&1` are no arguments.
            if (REDIRECTION.matches(token)) i += if (token.last() in "<>") 2 else 1
            else unread.add(argv[i++])
        }
        // OpenConnect takes one server; the other words belong to an unknown option or to a sentence around the command.
        val server = unread.firstOrNull(::isAddress) ?: unread.singleOrNull()?.takeIf { word -> word.all { it.code < 128 } }
        if (server != null && out.server.isEmpty()) {
            setServer(out, server)
            if (out.server.isNotEmpty()) unread.remove(server)
        }
        return fatal
    }

    private fun read(arguments: List<String>, unread: MutableList<String> = ArrayList()): OpenConnect =
        OpenConnect().also { walkArgs(arguments, it, ArrayList(), unread) }

    /** The server that the [arguments] name. */
    fun serverIn(arguments: List<String>): Pair<String, Int>? =
        read(arguments).run { if (server.isEmpty()) null else server to if (serverPort > 0) serverPort else DEFAULT_PORT }

    /** Whether the first of the [arguments] that belongs to no option is an address. */
    private fun startsWithServer(arguments: List<String>): Boolean {
        val words = ArrayList<String>()
        // With a server set every word is left.
        walkArgs(arguments, OpenConnect().also { it.server = "any" }, ArrayList(), words)
        return if (words.isEmpty()) serverIn(arguments) != null else isAddress(words[0])
    }

    /** Whether the [arguments] name a server and leave no word over. */
    fun isComplete(arguments: List<String>): Boolean {
        val unread = ArrayList<String>()
        return read(arguments, unread).server.isNotEmpty() && unread.isEmpty()
    }

    // PCRE2's ASCII \s and \b spelled out: Android's ICU engine reads them as Unicode.
    private val CLI_PROTOCOL = Regex("""(?:^|[ \t\u000B\f\r])(?:--|—|––?)protocol[= ](?:anyconnect|nc|gp|pulse|f5|fortinet|array)(?![A-Za-z0-9_])""")
    private val FILE_PROTOCOL = Regex("""protocol(?:[ \t]*=[ \t]*|[ \t]+)(?:anyconnect|nc|gp|pulse|f5|fortinet|array)""")
    private val OPTION = Regex("""(?:--?|—|––?)[A-Za-z].*""")
    /** What messengers make of the two dashes, and word processors of the one in front of a letter. */
    private val LONG_DASH = Regex("""^(?:—|––?)(?=[A-Za-z])""")
    private val WEB = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val PAGE = Regex("""https?://[^/]+/[^/]+/.*""", RegexOption.IGNORE_CASE)
    private val PORT_LAST = Regex(""":\d+/?$""")
    private val VERSION = Regex("""v?\d+(\.\d+){1,2}(-\d(.*\d)?)?""")
    private val VARIABLE = Regex("""[A-Za-z_][A-Za-z0-9_]*=.*""")
    private val PROMPT = Regex("""[$%]|[^\s@]*@.*[$#%>]""")
    /** An item of a list without a blank behind its dash, as "-user: alice"; `-vv` and `-bq` are options. */
    private val ITEM = Regex("""-(?![bhlqSVv]+(?:[ \t]|$))[A-Za-z]{2,}.*""")
    /** One that says something other than the server; its value would be taken for it. */
    private val FIELD = Regex("""-[A-Za-z]{2,}:[ \t]+[^.:]*""")
    private val LIST_MARK = Regex("""[-*+•]|\d+[.)]""")
    private val REDIRECTION = Regex("""[0-9&]?[<>]{1,3}[^<>]*""")
    private val RUNNERS = setOf("sudo", "doas", "nohup", "env", "exec")
    private val NO_CONNECTION = setOf("-h", "--help", "-V", "--version")
    /** What pages and messengers leave at the edge of a word without showing it. */
    private val INVISIBLE = "[\u200B-\u200F\u2060-\u206F\uFEFF]+".let { Regex("""(?<!\S)$it|$it(?!\S)""") }

    /** A line of a text; [text] is what openconnect may read of it: no quote mark of a mail, and nothing of a line that is a comment. */
    class Line(val source: String, isLink: (String) -> Boolean) {
        val text = VpnFileImport.trimmed(source.replace(INVISIBLE, "")).trimStart('>', ' ')
            .takeUnless { it.startsWith('#') || it.startsWith(';') || it.startsWith("//") }.orEmpty()
        val isLink = isLink(text)
        val isWeb = WEB.matches(text)

        /** Whether openconnect can have a use for it; a web address with a user name can be an HTTP proxy, but the server as well. */
        val isOwn get() = text.isNotEmpty() && (isWeb || !isLink)

        /** A web page rather than an HTTP proxy, which has its port at the end. */
        val isPage get() = !isLink && text.substringBefore(' ').let { WEB.matches(it) && !PORT_LAST.containsMatchIn(it) }

        /** Whether a command can start here; the options alone are one too. */
        val isCommand get() = !isLink && (text.contains("openconnect") || isOption)
        val isOption get() = OPTION.matches(text)
        /** Also behind a label, as in "Options: --protocol=gp". */
        val holdsOptions get() = isOption || text.substringAfter(": ", "").trimStart().startsWith("--")

        /** Whether it can only come from a config file. */
        val isFile get() = FILE_PROTOCOL.matches(text)
        val namesProtocol get() = CLI_PROTOCOL.containsMatchIn(text)

        /** Whether it ends with the sign of a Unix, Windows or PowerShell shell for a command that goes on below. */
        val goesOn get() = text.endsWith('\\') || text.endsWith(" ^") || text.endsWith(" `")
    }

    /** The commands of [lines] as their arguments, and null with the lines that stand between them. */
    fun split(lines: List<Line>, alone: Boolean): List<Pair<List<String>?, List<Line>>> {
        val blocks = ArrayList<Pair<List<String>?, List<Line>>>()
        var between = ArrayList<Line>()
        var i = 0
        while (i < lines.size) {
            val from = i++
            var arguments: List<String>? = null
            if (lines[from].isCommand) {
                while (i < lines.size && goesOn(lines.subList(from, i), lines[i])) i++
                arguments = argumentsIn(lines.subList(from, i), alone)
                // The options can stand below a heading.
                if (arguments == null && i > from + 1) arguments = argumentsIn(lines.subList(from + 1, i), alone)?.also { between.add(lines[from]) }
            }
            if (arguments == null) {
                between.addAll(lines.subList(from, i))
                continue
            }
            if (between.isNotEmpty()) blocks.add(null to between)
            blocks.add(arguments to emptyList())
            between = ArrayList()
        }
        if (between.isNotEmpty()) blocks.add(null to between)
        return blocks
    }

    /**
     * Whether [next] belongs to the [command] above it. Options may stand there without a sign, and so may the server when
     * the command, or its options below a heading, names none or a mere word. What looks like a list item is an option only
     * as long as no server is named.
     */
    private fun goesOn(command: List<Line>, next: Line): Boolean {
        if (!next.isOwn) return false
        if (command.last().goesOn || next.isOption && !ITEM.matches(next.text)) return true
        // Each further line reads the command anew, and no list of options is that long.
        if (!next.isOption && !isAddress(next.text) || isAddress(command.last().text) || command.size > 50) return false
        val server = read(argumentsIn(command, false) ?: argumentsIn(command.drop(1), false) ?: return false).server
        return server.isEmpty() || !next.isOption && !next.isPage && !isAddress(server)
    }

    /**
     * What the [lines] of one command hand to openconnect to connect; null where they only name it, as `apt install openconnect`,
     * `openconnect --version` and "openconnect asks for a password" do. [alone] when the text has no other line.
     */
    fun argumentsIn(lines: List<Line>, alone: Boolean): List<String>? {
        val command = lines.filterNot { FIELD.matches(it.text) }.joinToString(" ") { if (it.goesOn) it.text.dropLast(1) else it.text }
        val words = VpnFileImport.tokenize(command, shell = true)
        // No command names the program over and over.
        for (at in words.indices.filter { isProgram(words[it]) }.take(20)) {
            val own = argumentsOf(words, at + 1)
            val next = own.firstOrNull() ?: continue
            if (next in NO_CONNECTION) continue
            val before = words.subList(0, at)
            val front = withoutRunner(before)
            val isRun = front.size < at
            val hasOption = own.any(OPTION::matches)
            // In a list or a sentence not just any word is the server, nor is a page about the program.
            fun isClear(page: Boolean) = startsWithServer(own) && (page || own.none(PAGE::matches))
            val connects = when {
                isLabelled(own) -> at == 0 && isNote(own) && labelsServer(own)
                OPTION.matches(next) || isAddress(next) || own.size > 1 && OPTION.matches(own[1]) ->
                    isRun || startsCommand(before) || isItem(before) && (isClear(hasOption) || serverIn(own) == null) || hasOption && isClear(false)
                // A word without a dot or a port can be a server too, but also any other word.
                front.isEmpty() -> isRun || alone || isAddress(next.substringAfterLast('@'))
                else -> PROMPT.matches(front.joinToString(" "))
            }
            if (connects) return own
        }
        return if (OPTION.matches(command) && CLI_PROTOCOL.containsMatchIn(command)) argumentsOf(words, 0) else null
    }

    /** Whether the [arguments] start with words for the reader, as "server: vpn.example.com" and "Germany vpn.example.com". */
    fun isLabelled(arguments: List<String>): Boolean =
        !OPTION.matches(arguments[0]) && !isAddress(arguments[0]) && arguments.size > 1 && !OPTION.matches(arguments[1]) && !REDIRECTION.matches(arguments[1])

    /** Whether the words in front of the one address among the [arguments] are a label and no sentence. */
    private fun labelsServer(arguments: List<String>): Boolean {
        val at = arguments.indexOfFirst(::isAddress)
        val host = arguments[at]
        // A price behind a colon can look like an address in the digits of another script.
        if (arguments[at - 1].endsWith(':')) return host.any(Char::isLetter) || host.all { it.code < 128 }
        val isNamed = at == 1 || arguments[at - 1].none(Char::isLetter) || arguments.take(at).none { it.firstOrNull()?.isLowerCase() == true }
        val isLast = at == arguments.lastIndex || OPTION.matches(arguments[at + 1])
        return if (PORT_LAST.containsMatchIn(host)) isNamed || isLast else isNamed && isLast
    }

    /** The arguments in a note such as "openconnect --protocol=gp", "Server: vpn.example.com": its one address is the server. */
    fun noteIn(lines: List<Line>): List<String>? {
        val read = lines.filterNot { line -> ITEM.matches(line.text) && VpnFileImport.tokenize(line.text, shell = true).none(::isAddress) }
        val words = VpnFileImport.tokenize(read.joinToString(" ") { it.text }, shell = true)
        if (words.firstOrNull() != "openconnect") return null
        return argumentsOf(words, 1).takeIf { isNote(it) && it[0] !in NO_CONNECTION }
    }

    /** Whether the one address among the [arguments] can only be the server. */
    private fun isNote(arguments: List<String>) = arguments.count(::isAddress) == 1 && arguments.none(PAGE::matches)

    /** The [words] of a command [from] its first argument on; a bare `--` says nothing, nor does the sign of a sentence behind an address. */
    private fun argumentsOf(words: List<String>, from: Int): List<String> = words.subList(from, words.size)
        .takeWhile { it != VpnFileImport.COMMAND_END }.filter { it != "--" }
        .map { word -> word.replace(LONG_DASH, if (word.length == 2) "-" else "--").let { it.trimEnd(',', ':', '.').takeIf(::isAddress) ?: it } }

    /** The program's name, also with its path. */
    private fun isProgram(word: String): Boolean =
        word == "openconnect" || word.endsWith("openconnect.exe") || word.endsWith("/openconnect") && word[0] in "/.~"

    /** Whether a word can only be a server: a URL, an IP address, a host name with a dot or a port. */
    private fun isAddress(word: String): Boolean {
        val host = word.substringBefore('/')
        return WEB.matches(word) || ('.' in host.dropLast(1) || ':' in host) && !VERSION.matches(host) && Validation.hostPort(host, false).isEmpty()
    }

    /** The words in front of `sudo` and the like when only their options and variables follow. */
    private tailrec fun withoutRunner(words: List<String>): List<String> {
        val runner = words.indexOfLast { it in RUNNERS }
        val rest = words.drop(runner + 1)
        val runs = runner >= 0 && rest.indices.all { '=' in rest[it] || rest[it].startsWith('-') || it > 0 && rest[it - 1].startsWith('-') }
        return if (runs) withoutRunner(words.take(runner)) else words
    }

    /** Whether a program can stand behind [before]: at the start of a line, behind a prompt, an operator or variables. */
    private fun startsCommand(before: List<String>): Boolean {
        val last = before.dropLastWhile(VARIABLE::matches).lastOrNull() ?: return true
        return last == VpnFileImport.COMMAND_END || last == "%" || last.isNotEmpty() && last.last() in "$#>~"
    }

    /** Whether [before] is a list mark or ends with a label. */
    private fun isItem(before: List<String>): Boolean = before.last().endsWith(':') || before.size == 1 && LIST_MARK.matches(before[0])

    /** The argument a [line] of a config file stands for: an option, or a word alone, which can only be the server. */
    fun fileArgument(line: String): String {
        val word = line.takeWhile { !VpnFileImport.isSpace(it) }
        if (WEB.matches(word) && VpnFileImport.tokenize(line).size == 1) return word
        // OpenConnect's next_option(): the name ends at whitespace or '=', then whitespace and one '=' are skipped.
        val name = line.takeWhile { !VpnFileImport.isSpace(it) && it != '=' }
        var from = name.length
        var equals = false
        while (from < line.length && (VpnFileImport.isSpace(line[from]) || (line[from] == '=' && !equals))) {
            if (line[from] == '=') equals = true
            from++
        }
        var value = line.substring(from)
        // OpenConnect takes a value as it is written, but no server holds quotes or a comment.
        if (name == "server" || isAddress(name)) value = VpnFileImport.tokenize(value).joinToString(" ")
        return when {
            equals || value.isNotEmpty() -> "--$name=$value"
            // An empty argument keeps the walk from taking the next line as the value.
            name in OPTION_HAS_VALUE -> "--$name="
            name in FLAGS || name in IGNORED -> "--$name"
            else -> name
        }
    }

    /** QXmlStreamReader::readElementText(IncludeChildElements): every character run below the current element. */
    private fun readElementText(parser: XmlPullParser): String {
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (parser.nextToken()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF, XmlPullParser.IGNORABLE_WHITESPACE ->
                    sb.append(parser.text ?: "")
                XmlPullParser.END_DOCUMENT -> throw XmlPullParserException("Premature end of document.")
            }
        }
        return sb.toString()
    }

    /** vpnfiReadAnyConnectHosts; untrusted input: a DTD is the only place entities are declared. */
    fun readAnyConnectHosts(xml: String, out: MutableList<HostEntry>, notes: MutableList<String>): Boolean {
        try {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            try {
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            } catch (e: XmlPullParserException) {
                // local names are then derived from the qualified name below
            }
            parser.setInput(StringReader(xml))
            var current = HostEntry()
            var inEntry = false
            // kxml2 ends a truncated document silently where QXmlStreamReader reports an error, hence the depth count.
            var depth = 0
            while (true) {
                val token = parser.nextToken()
                if (token == XmlPullParser.END_DOCUMENT) {
                    if (depth != 0) throw XmlPullParserException("Premature end of document.")
                    break
                }
                if (token == XmlPullParser.DOCDECL) {
                    notes.add(vtr(R.string.validation_oc_anyconnect_dtd))
                    return false
                }
                if (token == XmlPullParser.END_TAG) depth--
                if (token == XmlPullParser.START_TAG) {
                    val element = (parser.name ?: "").substringAfter(':')
                    if (element.equals("HostEntry", ignoreCase = true)) {
                        depth++
                        current = HostEntry()
                        inEntry = true
                        continue
                    }
                    if (!inEntry) {
                        depth++
                        continue
                    }
                    val text = VpnFileImport.trimmed(readElementText(parser))
                    if (text.isEmpty()) continue
                    if (element.equals("HostName", ignoreCase = true)) current.name = text
                    else if (element.equals("HostAddress", ignoreCase = true)) current.address = text
                    else if (element.equals("UserGroup", ignoreCase = true)) current.group = text
                    else if (element.equals("PrimaryProtocol", ignoreCase = true)) current.protocol = text
                    else if (element.endsWith("CertificateHash", ignoreCase = true)) current.fingerprints.add(text)
                    continue
                }
                if (token == XmlPullParser.END_TAG && inEntry &&
                    (parser.name ?: "").substringAfter(':').equals("HostEntry", ignoreCase = true)
                ) {
                    out.add(current)
                    current = HostEntry()
                    inEntry = false
                }
            }
        } catch (e: XmlPullParserException) {
            notes.add(vtr(R.string.validation_oc_anyconnect_malformed, e.message.orEmpty()))
            return false
        } catch (e: IOException) {
            notes.add(vtr(R.string.validation_oc_anyconnect_malformed, e.message.orEmpty()))
            return false
        }
        if (out.isEmpty()) {
            notes.add(vtr(R.string.validation_oc_anyconnect_no_hosts))
            return false
        }
        return true
    }

    /** vpnfiApplyHostEntry. */
    fun applyHostEntry(entry: HostEntry, out: OpenConnect, notes: MutableList<String>): Boolean {
        val address = if (entry.address.isEmpty()) entry.name else entry.address
        if (address.isEmpty()) {
            notes.add(vtr(R.string.validation_oc_host_no_address))
            return false
        }
        // The element's own children follow its name.
        if (entry.protocol.startsWith("IPsec", ignoreCase = true)) {
            notes.add(vtr(R.string.validation_oc_host_ipsec, address))
            return false
        }
        out.flavor = "anyconnect"
        out.setServerUrl(address)
        if (out.server.isEmpty()) {
            notes.add(vtr(R.string.validation_oc_host_unreadable, address))
            return false
        }
        if (entry.group.isNotEmpty()) out.server_path = entry.group
        out.name = if (entry.name.isEmpty()) address else entry.name
        for (fingerprint in entry.fingerprints) out.tls.peer_fingerprint.add(fingerprint)
        return true
    }
}
