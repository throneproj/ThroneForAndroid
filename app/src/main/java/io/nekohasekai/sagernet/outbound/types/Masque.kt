package io.nekohasekai.sagernet.outbound.types

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.import.ClashProxy
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.SecurityInfo
import io.nekohasekai.sagernet.outbound.SecurityLevel
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.common.QuicFields
import io.nekohasekai.sagernet.outbound.common.Tls
import io.nekohasekai.sagernet.outbound.common.certificatePinsFromHex
import io.nekohasekai.sagernet.outbound.config.WarpHop
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import io.nekohasekai.sagernet.outbound.link.LinkParser
import io.nekohasekai.sagernet.outbound.link.LinkQuery
import io.nekohasekai.sagernet.outbound.link.XrayOnlyLinkLayer
import io.nekohasekai.sagernet.outbound.link.reportXrayOnlyLinkKeys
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

private val masqueHttpVersions = listOf("0", "2", "3")

/** The edge Throne's WARP registration hands out; it serves both HTTP/3 and HTTP/2. */
private const val MASQUE_WARP_ENDPOINT = "162.159.198.2"

/** WARP gives every device this IPv4 address. */
private const val MASQUE_WARP_ADDRESS = "172.16.0.2/32"

/** mihomo's h3-l4proxy default, an edge that only proxies TCP. */
private const val MASQUE_L4PROXY_SNI = "consumer-masque-proxy.cloudflareclient.com"

private val MASQUE_PEM_ARMOUR = Regex("-----(BEGIN|END)[^-]*-----")
private val MASQUE_SPACE = Regex("\\s+")
private val MASQUE_LIST_SEPARATORS = Regex("[,\\s]+")

/** Without a diagnostics scope (DB loads, clones) a parse keeps every value as it always did. */
private fun masqueKeep(field: String, value: String, rule: Rule): Boolean =
    !ParseDiag.active() || acceptOptional(field, rule(value), value)

/** masqueLinkParams: Hiddify reads link keys in any case and without '_' or '-', so the same key comes in several spellings. */
private fun masqueLinkParams(query: LinkQuery): Map<String, String> {
    val params = HashMap<String, String>()
    for ((key, value) in query.items) {
        val name = LinkCodec.decodeComponent(key).lowercase().replace("_", "").replace("-", "")
        if (!params.containsKey(name)) params[name] = QtStrings.trimmed(LinkCodec.decodeComponent(value))
    }
    return params
}

/** masqueLinkKey: the core takes padded standard base64 of DER; links also carry PEM armour, line breaks, the URL-safe alphabet or no padding. */
private fun masqueLinkKey(raw: String): String {
    var key = raw.replace(MASQUE_PEM_ARMOUR, "").replace(MASQUE_SPACE, "")
    key = key.replace('-', '+').replace('_', '/').trimEnd('=')
    if (key.isNotEmpty()) key += "=".repeat((4 - key.length % 4) % 4)
    return key
}

/** masqueSignIn: a sign-in header without a WARP key; Basic ones already went to [MasqueClient]. */
private fun masqueSignIn(query: LinkQuery): Boolean {
    for (text in query.valueDecodings("headers", true)) {
        if (JsonInput.parseObject(text).keys().any { it.equals("authorization", ignoreCase = true) }) return true
    }
    return false
}

/** The Checks of masque.h. */
object MasqueChecks {
    /** Base64 of DER; the core decodes it with Go's strict StdEncoding, padding included. */
    @JvmStatic
    fun masqueKey(text: String, empty: Empty): String {
        val t = text.trim()
        if (t.isEmpty()) return if (empty == Empty.Required) Validation.required(t) else ""
        if (t.length % 4 == 0 && Validation.base64(t).isEmpty()) return ""
        return vtr(R.string.validation_masque_key)
    }
}

/**
 * masque (include/configs/outbounds/masque.h, src/configs/outbounds/masque.cpp): the fork's Cloudflare WARP endpoint. It
 * exports no share link; masque:// links of other apps' WARP dialects are read.
 */
class Masque : Outbound("masque") {
    @JvmField var private_key: String = ""
    @JvmField var peer_public_key: String = ""
    @JvmField var address: MutableList<String> = ArrayList()
    @JvmField var mtu: Int = 1280
    /** 0 = HTTP/3 falling back to HTTP/2, 2 = HTTP/2, 3 = HTTP/3 (masque.h:14-15). */
    @JvmField var http_version: Int = 0
    @JvmField var disable_version_fallback: Boolean = false
    @JvmField var tls: Tls = Tls()
    @JvmField var quic: QuicFields = QuicFields()

    /** masque.h:21-26. */
    init {
        serverPort = 443
        tls.enabled = true
        tls.server_name = "consumer-masque.cloudflareclient.com"
    }

    override fun hasTls(): Boolean = true
    override fun mustTls(): Boolean = true
    override fun hasQuic(): Boolean = true
    override fun getTls(): Tls = tls
    override fun getQuic(): QuicFields = quic

    /** The core dials 443 when the port is 0. */
    override fun serverPortOptional(): Boolean = true

    /** masque::Validate (masque.cpp). */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Error, "private_key", MasqueChecks.masqueKey(private_key, Empty.Required))
        issues.addIssue(Severity.Error, "peer_public_key", MasqueChecks.masqueKey(peer_public_key, Empty.Allowed))
        if (address.isEmpty()) {
            issues.addIssue(Severity.Error, "address", vtr(R.string.validation_masque_address_required))
        } else {
            issues.addIssue(
                Severity.Error, "address",
                Validation.eachItem(address.joinToString(","), Validation.Split.Comma, Validation.Rules.cidr()),
            )
        }
        val version = http_version.toString()
        issues.addIssue(Severity.Error, "http_version", Validation.oneOf(version, masqueHttpVersions), version)
    }

    /** masque::ParseFromLink (masque.cpp): the WARP dialects of v2rayNG, MahsaNG and Hiddify; Basic sign-in links are [MasqueClient]'s. */
    override fun parseFromLink(link: String): Boolean {
        // Split by hand: a '/' left raw in a base64 key would end QUrl's authority.
        val schemeEnd = link.indexOf("://")
        if (schemeEnd < 0) return false
        val start = schemeEnd + 3
        val hash = link.indexOf('#', start)
        var authorityEnd = link.indexOf('?', start)
        if (authorityEnd < 0 || (hash >= 0 && hash < authorityEnd)) authorityEnd = if (hash < 0) link.length else hash
        val authority = link.substring(start, authorityEnd)
        val at = authority.lastIndexOf('@')
        val hostPort = authority.substring(at + 1).substringBefore('/')
        val clean = link.substring(0, start) + hostPort + link.substring(authorityEnd)

        val url = LinkParser.parse(clean)
        if (!url.isValid) return false
        val q = url.query
        val params = masqueLinkParams(q)
        fun param(vararg names: String): String = names.firstNotNullOfOrNull { name -> params[name]?.takeIf { it.isNotEmpty() } } ?: ""
        val defaultSni = tls.server_name
        super.parseFromLink(url)

        // Hiddify passes the key as a parameter, with its device id in the user info; v2rayNG and MahsaNG put the key there.
        var key = param("privatekey", "key")
        if (key.isEmpty() && at > 0) key = QtStrings.trimmed(LinkCodec.decodeFully(authority.substring(0, at)))
        if (key.isEmpty()) {
            if (masqueSignIn(q)) ParseDiag.error("headers", vtr(R.string.validation_masque_link_sign_in))
            else ParseDiag.error("private_key", vtr(R.string.validation_masque_link_no_key))
            return false
        }
        private_key = masqueLinkKey(key)
        peer_public_key = masqueLinkKey(param("publickey", "peer", "peerpublickey", "endpointpublickey"))

        // Hiddify names a device by a host without a dot and puts the edge in a parameter.
        val endpoint = param("endpoint", "endpoint6")
        if (endpoint.isNotEmpty()) {
            val (host, port) = WarpHop.splitEndpoint(endpoint, 443)
            server = Hosts.toAceHost(host)
            serverPort = port
        } else if (!Hosts.isIpAddress(server) && !server.contains('.')) {
            server = MASQUE_WARP_ENDPOINT
            serverPort = 443
        }
        if (serverPort == 0) serverPort = 443

        val addresses = ArrayList<String>()
        for (name in listOf("address", "addr", "ip", "ipv4", "localaddress", "addr6", "ipv6addr")) {
            addresses.addAll(QtStrings.splitSkipEmpty(params[name].orEmpty(), ","))
        }
        address = hostPrefixed(addresses).distinct().toMutableList()
        if (ParseDiag.active()) address = address.filterTo(ArrayList()) { acceptOptional("address", Validation.cidr(it), it) }
        if (address.isEmpty()) address.add(MASQUE_WARP_ADDRESS)
        param("mtu").let { if (it.isNotEmpty() && masqueKeep("mtu", it, Validation.Rules.int(0, 65535))) mtu = QtStrings.toInt(it) }

        // h2 or h3 alone pins that carrier, as the source apps do; anything else is HTTP/3 falling back to HTTP/2.
        var carrier = param("transport", "vhttp", "alpn").lowercase()
        val h2 = param("h2")
        if (carrier.isEmpty() && (h2 == "1" || h2.lowercase() == "true")) carrier = "h2"
        val carriers = carrier.split(MASQUE_LIST_SEPARATORS).filter { it.isNotEmpty() }
        if ("h2" in carriers && "h3" !in carriers) {
            http_version = 2
            disable_version_fallback = false
        } else if ("h3" in carriers && "h2" !in carriers) {
            http_version = 3
            disable_version_fallback = true
        }

        // TLS would read peer as the server name and alpn as its own; here they are the edge's key and the carrier.
        tls.parseFromLink(url)
        tls.enabled = true
        tls.alpn.clear()
        tls.server_name = param("sni", "masquesni", "servername").ifEmpty { defaultSni }
        param("masqueinsecure").let { if (it.isNotEmpty()) tls.insecure = it == "1" || it.lowercase() == "true" }
        // The peer key already pins the edge, and the core refuses a second pin beside it.
        val pins = param("pin", "pinnedpeerpublickeysha256", "certificatepublickeysha256")
        if (pins.isNotEmpty() && peer_public_key.isEmpty()) tls.certificate_public_key_sha256 = certificatePinsFromHex(QtStrings.splitSkipEmpty(pins, ","))

        var keepalive = param("keepalive", "keepaliveperiod", "udpkeepaliveperiod")
        if (keepalive.isNotEmpty()) {
            // MahsaNG writes seconds.
            if (Validation.toInt(keepalive) != null) keepalive += "s"
            if (masqueKeep("keepalive", keepalive, Validation.Rules.duration())) quic.keep_alive_period = keepalive
        }
        // MahsaNG's Xray noise goes ahead of the QUIC handshake, as the opener's decoy does.
        val noise = param("wnoise").lowercase()
        if (http_version != 2 && noise.isNotEmpty() && noise != "none") dial.quic_opener = true

        val generic = ArrayList<String>()
        if (params["headers"].orEmpty().isNotEmpty()) generic.add("headers")
        params["path"].orEmpty().let { if (it.isNotEmpty() && it != "/") generic.add("path") }
        params["host"].orEmpty().let { if (it.isNotEmpty() && !it.equals("cloudflareaccess.com", ignoreCase = true)) generic.add("host") }
        if (generic.isNotEmpty()) ParseDiag.warn(generic.joinToString(", "), vtr(R.string.validation_masque_link_generic))

        val masksOk = reportXrayOnlyLinkKeys(q, if (http_version == 2) XrayOnlyLinkLayer.Tcp else XrayOnlyLinkLayer.Quic).usable
        return masksOk && private_key.isNotEmpty() && server.isNotEmpty()
    }

    /** masque::ParseFromClash (masque.cpp): mihomo never falls back between carriers, so `h2` pins HTTP/2 and anything else HTTP/3. */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "masque") return false
        val defaultSni = tls.server_name
        baseParseFromClash(proxy)
        if (serverPort == 0) serverPort = 443
        private_key = proxy.string("private-key")
        peer_public_key = proxy.string("public-key")
        address.addAll(hostPrefixed(listOf(proxy.string("ip"), proxy.string("ipv6"))))
        val clashMtu = proxy.int("mtu")
        if (clashMtu > 0) mtu = clashMtu
        val sni = proxy.string("sni")
        if (sni.isNotEmpty()) tls.server_name = sni
        tls.insecure = proxy.bool("skip-cert-verify")
        tls.enabled = true
        val network = proxy.string("network")
        if (network == "h2") {
            http_version = 2
            disable_version_fallback = false
        } else {
            http_version = 3
            disable_version_fallback = true
        }

        // h3-l4proxy sends one TCP CONNECT per connection to a proxy-only edge; the same WARP device also runs the full tunnel.
        if (network == "h3-l4proxy") {
            ParseDiag.warn("network", vtr(R.string.validation_masque_l4proxy), network)
            // The proxy mode needs no tunnel address, so the entry may have none.
            if (address.isEmpty()) address.add(MASQUE_WARP_ADDRESS)
            if (tls.server_name.equals(MASQUE_L4PROXY_SNI, ignoreCase = true)) tls.server_name = defaultSni
        }
        // The core always opens the tunnel at mihomo's default, https://cloudflareaccess.com.
        val uri = QtStrings.trimmed(proxy.string("uri"))
        if (uri.isNotEmpty()) {
            val target = LinkParser.parse(uri)
            val standard = target.host.equals("cloudflareaccess.com", ignoreCase = true) && target.port(443) == 443 &&
                (target.path.isEmpty() || target.path == "/") && !uri.substringBefore('#').contains('?')
            if (!standard) ParseDiag.warn("uri", vtr(R.string.validation_masque_uri), uri)
        }
        return private_key.isNotEmpty()
    }

    /** masque::ParseFromJson (masque.cpp): an import drops local addresses that are not CIDR prefixes. */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "masque") return false
        super.parseFromJson(obj)
        if (obj.contains("private_key")) private_key = obj.string("private_key")
        if (obj.contains("peer_public_key")) peer_public_key = obj.string("peer_public_key")
        // Listable: the core accepts a bare string as well as an array.
        if (obj.contains("address")) address = hostPrefixed(jsonStringList(obj["address"], "address"))
        if (ParseDiag.active()) address = address.filterTo(ArrayList()) { acceptOptional("address", Validation.cidr(it), it) }
        if (obj.contains("mtu")) mtu = obj.int("mtu")
        if (obj.contains("http_version")) {
            val version = obj.int("http_version")
            if (!ParseDiag.active() || acceptOptional("http_version", Validation.oneOf(version.toString(), masqueHttpVersions), version.toString())) {
                http_version = version
            }
        }
        if (obj.contains("disable_version_fallback")) disable_version_fallback = obj.bool("disable_version_fallback")
        if (obj.contains("tls")) {
            val tlsObject = obj.obj("tls")
            tls.parseFromJson(tlsObject)
            // An absent SNI means the server address (as in sing-box), not the constructor's WARP default.
            if (!tlsObject.contains("server_name")) tls.server_name = ""
        }
        tls.enabled = true
        quic.parseFromJson(obj)
        return true
    }

    /** masque.cpp:66-69. */
    override fun exportToLink(): String = ""

    /** masque.cpp:71-85. */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "masque"
        obj.merge(baseExportToJson())
        if (private_key.isNotEmpty()) obj["private_key"] = private_key
        if (peer_public_key.isNotEmpty()) obj["peer_public_key"] = peer_public_key
        if (address.isNotEmpty()) obj["address"] = JsonValues.stringArray(address)
        if (mtu > 0) obj["mtu"] = mtu
        if (http_version != 0) obj["http_version"] = http_version
        if (disable_version_fallback) obj["disable_version_fallback"] = true
        obj["tls"] = tls.exportToJson()
        obj.merge(quic.exportToJson())
        return obj
    }

    /** masque.cpp:87-93: WARP identities share one server address; the key is what tells them apart. */
    override fun exportIdentity(): JsonObject {
        val obj = super.exportIdentity()
        obj["private_key"] = private_key
        return obj
    }

    /** masque.cpp:95-116. */
    override fun build(ctx: BuildContext): BuildResult {
        if (private_key.isEmpty()) return BuildResult(JsonObject(), "${displayTypeAndName()}: the private key is empty")
        if (address.isEmpty()) return BuildResult(JsonObject(), "${displayTypeAndName()}: no address is set")

        tls.enabled = true
        val obj = JsonObject()
        obj["type"] = "masque"
        if (name.isNotEmpty()) obj["tag"] = name
        obj.merge(baseBuild(ctx))
        obj["private_key"] = private_key
        if (peer_public_key.isNotEmpty()) obj["peer_public_key"] = peer_public_key
        obj["address"] = JsonValues.stringArray(address)
        if (mtu > 0) obj["mtu"] = mtu
        if (http_version != 0) obj["http_version"] = http_version
        if (disable_version_fallback) obj["disable_version_fallback"] = true
        // REALITY, the only TLS build error, is dropped here.
        val tlsObject = tls.build(ctx)
        tlsObject.remove("reality")
        obj["tls"] = tlsObject
        obj.merge(quic.build(ctx))
        return BuildResult(obj)
    }

    /** masque.cpp:118-121. */
    override fun displayType(): String = "MASQUE"

    /** masque.cpp:123-128: the peer key pins the server certificate, which the core enforces even when insecure is set. */
    override fun security(): SecurityInfo {
        if (peer_public_key.isNotEmpty()) return SecurityInfo("TLS", "", SecurityLevel.Secure)
        return securityFromTls("")
    }

    /** masque.cpp:130-133. */
    override fun isEndpoint(): Boolean = true

    companion object {
        /** masque::HostPrefixed (masque.cpp): bare addresses get /32 or /128, the core needs a prefix; blanks are dropped. */
        @JvmStatic
        fun hostPrefixed(addresses: List<String>): MutableList<String> {
            val result = ArrayList<String>()
            for (raw in addresses) {
                val address = raw.trim()
                if (address.isEmpty()) continue
                result.add(if (address.contains('/')) address else address + (if (address.contains(':')) "/128" else "/32"))
            }
            return result
        }
    }
}
