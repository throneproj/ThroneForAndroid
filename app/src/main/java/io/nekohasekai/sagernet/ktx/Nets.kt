@file:Suppress("SpellCheckingInspection")

package io.nekohasekai.sagernet.ktx

import android.net.Network
import android.net.NetworkCapabilities
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.CoreServiceClient
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SubTlsVersion
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.utils.NGUtil
import okhttp3.ConnectionSpec
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.TlsVersion
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

const val LOCALHOST = "127.0.0.1"

/** user_agent2, or the app's own user agent while it is empty (SettingsRepo::GetUserAgent). */
fun appUserAgent(): String = DataStore.userAgent2.ifBlank { USER_AGENT }

/** How an app request leaves: past the tunnel, through the mixed inbound, or inside a VPN that has no mixed inbound. */
enum class RequestRoute { DIRECT, INBOUND, TUNNEL }

/** Whether a profile is connected. The main process, told only while a screen is bound to the service, asks :bg. Blocking. */
fun serviceConnected(): Boolean =
    if (app.isBgProcess) DataStore.serviceState.connected
    else runBlocking { CoreServiceClient.call { it.serviceConnected() } }

/**
 * RequestUsesMixedInbound (HTTPRequestHelper.cpp); throws the reason when the profile it needs is not connected. The
 * proxy service mode alone goes direct then. Blocking.
 */
fun requestRoute(useProxy: Boolean = false): RequestRoute {
    val needed = useProxy || DataStore.netUseProxy || DataStore.killSwitch
    if (!needed && DataStore.serviceMode != Key.MODE_PROXY) return RequestRoute.DIRECT
    if (serviceConnected()) return if (DataStore.mixedInboundDisabled) RequestRoute.TUNNEL else RequestRoute.INBOUND
    if (!needed) return RequestRoute.DIRECT
    val reason = if (DataStore.killSwitch) R.string.kill_switch_blocks_request else R.string.subs_request_proxy_no_profile
    throw IOException(app.getString(reason))
}

/** InboundConnectHost (LocalNetwork.cpp): an inbound on every address is reached on loopback. */
fun inboundHost(): String = DataStore.inboundAddress.let { if (it == "::" || it == "0.0.0.0") LOCALHOST else it }

/** The VPN while it is this app's default network. */
fun tunnelNetwork(): Network? {
    val network = SagerNet.connectivity.activeNetwork ?: return null
    val capabilities = SagerNet.connectivity.getNetworkCapabilities(network) ?: return null
    return network.takeIf { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
}

/** NoLessSafeRedirectPolicy: a redirect from https to http fails before the plain request goes out. */
private val refuseDowngrade = Interceptor { chain ->
    val response = chain.proceed(chain.request())
    val url = chain.request().url
    if (chain.followRedirects && response.isRedirect && url.isHttps) {
        val target = response.header("Location")?.let(url::resolve)
        if (target?.isHttps == false) throw IOException(app.getString(R.string.subs_insecure_redirect))
    }
    response
}

/** appTLSVersion, for requests without a TLS version of their own. */
private fun appTlsVersion() = if (DataStore.appTLSVersion == "1.3") SubTlsVersion.TLS13 else SubTlsVersion.AUTO

/** The client of every app request, which leaves by [route] ([requestRoute]). Blocking calls. */
fun appHttpClient(
    route: RequestRoute,
    timeoutSeconds: Long = 30,
    insecure: Boolean = DataStore.netInsecure,
    tlsVersion: SubTlsVersion = appTlsVersion(),
    http2: Boolean = true,
): OkHttpClient {
    val builder = OkHttpClient.Builder()
        .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .addNetworkInterceptor(refuseDowngrade)
    when (route) {
        RequestRoute.DIRECT -> Unit
        RequestRoute.INBOUND -> {
            builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(inboundHost(), DataStore.inboundSocksPort)))
            if (DataStore.inboundAuth) {
                val credential = Credentials.basic(DataStore.inboundUser, DataStore.inboundPass)
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null
                    else response.request.newBuilder().header("Proxy-Authorization", credential).build()
                }
                // CONNECT has the login; after a redirect from http or a 407 OkHttp would send it to the web server too.
                builder.addNetworkInterceptor { chain ->
                    val request = chain.request()
                    if (request.isHttps) chain.proceed(request.newBuilder().removeHeader("Proxy-Authorization").build())
                    else chain.proceed(request)
                }
            }
        }

        RequestRoute.TUNNEL -> {
            // VpnService keeps the app inside a VPN without the mixed inbound; until it is there nothing goes around it.
            val network = tunnelNetwork() ?: throw IOException(app.getString(R.string.request_tunnel_unavailable))
            builder.proxy(Proxy.NO_PROXY).socketFactory(network.socketFactory).dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = network.getAllByName(hostname).toList()
            })
        }
    }
    if (tlsVersion != SubTlsVersion.AUTO) {
        val tls = if (tlsVersion == SubTlsVersion.TLS12) {
            ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).tlsVersions(TlsVersion.TLS_1_2)
        } else {
            if (!tls13Supported) throw IOException(app.getString(R.string.subs_tls_unsupported))
            ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS).tlsVersions(TlsVersion.TLS_1_3)
        }
        builder.connectionSpecs(listOf(tls.build(), ConnectionSpec.CLEARTEXT))
    }
    if (!http2) builder.protocols(listOf(Protocol.HTTP_1_1))
    if (insecure) {
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(TrustAllManager), SecureRandom())
        builder.sslSocketFactory(sslContext.socketFactory, TrustAllManager)
        builder.hostnameVerifier { _, _ -> true }
    }
    return builder.build()
}

/** What a subscription, an IP list or routing data may hold at most. */
const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024

/** HttpGetOptions (HTTPRequestHelper.hpp): [maxBytes] 0 = no cap; [headers] are sent raw after the user agent. */
class HttpGetOptions(
    @JvmField val userAgent: String = "",
    @JvmField val headers: List<Pair<String, String>> = emptyList(),
    @JvmField val maxBytes: Long = 0L,
    /** tlsProtocol: null follows appTLSVersion, AUTO offers the platform's versions, TLS12 / TLS13 only that one. */
    @JvmField val tlsVersion: SubTlsVersion? = null,
    /** http2: false speaks HTTP/1.1 only. */
    @JvmField val http2: Boolean = true,
    @JvmField val timeoutSeconds: Long = 10,
)

/** HTTPResponse: [error] is empty on success; [data] also holds the body of an HTTP error status. */
/** [status] is the HTTP status code of the final response, 0 when none arrived. */
class HttpGetResponse(
    @JvmField val data: ByteArray,
    private val headers: Headers?,
    @JvmField val error: String,
    @JvmField val status: Int = 0,
) {
    val ok: Boolean get() = error.isEmpty()

    /** GetHeader: case-insensitive, "" when absent. */
    fun header(name: String): String = headers?.get(name) ?: ""
}

/**
 * NetworkRequestHelper::HttpGet (HTTPRequestHelper.cpp:25-91): the user agent (options or user_agent2 / the app
 * default), a body cap. A URL's `user:pass@` goes out as Basic auth, only while the redirects stay on its origin.
 * Blocking: call it off the main thread.
 */
fun httpGet(url: String, options: HttpGetOptions = HttpGetOptions()): HttpGetResponse {
    try {
        val client = appHttpClient(
            requestRoute(), options.timeoutSeconds,
            tlsVersion = options.tlsVersion ?: appTlsVersion(), http2 = options.http2,
        )
        val headers = Headers.Builder()
            .addUnsafeNonAscii("User-Agent", options.userAgent.ifEmpty { appUserAgent() })
        for ((name, value) in options.headers) headers.addUnsafeNonAscii(name, value)
        var target = url.toHttpUrl()
        // OkHttp keeps a URL's (decoded) userinfo but never sends it.
        if (target.username.isNotEmpty() || target.password.isNotEmpty()) {
            headers["Authorization"] = Credentials.basic(target.username, target.password, Charsets.UTF_8)
            target = target.newBuilder().username("").password("").build()
        }
        client.newCall(Request.Builder().url(target).headers(headers.build()).build()).execute().use {
            val body = readCapped(it, options.maxBytes)
                ?: return HttpGetResponse(
                    ByteArray(0), it.headers,
                    app.getString(R.string.subs_response_too_large, options.maxBytes / (1024 * 1024)),
                    it.code,
                )
            val error = if (it.isSuccessful) "" else app.getString(
                R.string.subs_http_error, it.request.url.toString(), "${it.code} ${it.message}".trim(),
            )
            return HttpGetResponse(body, it.headers, error, it.code)
        }
    } catch (e: Exception) {
        // OkHttp tells a redirect loop from its other protocol errors only by this text.
        val loop = e is ProtocolException && e.message.orEmpty().startsWith("Too many follow-up requests")
        val error = if (loop) app.getString(R.string.subs_too_many_redirects) else e.readableMessage
        return HttpGetResponse(ByteArray(0), null, error)
    }
}

/** The text of routing data at [url], which appTLSVersion is not meant for; a failure throws with [httpGet]'s error. */
fun fetchText(url: String): String {
    val options = HttpGetOptions(maxBytes = MAX_DOWNLOAD_BYTES, tlsVersion = SubTlsVersion.AUTO, timeoutSeconds = 30)
    val response = httpGet(url, options)
    if (!response.ok) throw IOException(response.error)
    return decodeText(response.data)
}

/** The body, or null once it exceeds [maxBytes] (0 = no cap). */
private fun readCapped(response: Response, maxBytes: Long): ByteArray? {
    val body = response.body ?: return ByteArray(0)
    if (maxBytes <= 0) return body.bytes()
    return if (body.contentLength() > maxBytes) null else body.byteStream().readCapped(maxBytes)
}

/** QSslSocket::isProtocolSupported(TlsV1_3): Android 10 and later. */
private val tls13Supported: Boolean by lazy {
    runCatching { "TLSv1.3" in SSLContext.getDefault().supportedSSLParameters.protocols }.getOrDefault(false)
}

@Suppress("CustomX509TrustManager", "TrustAllX509TrustManager")
private object TrustAllManager : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}

fun String.isIpAddress(): Boolean {
    return NGUtil.isIpv4Address(this) || NGUtil.isIpv6Address(this)
}

fun mkPort(): Int {
    val socket = Socket()
    socket.reuseAddress = true
    socket.bind(InetSocketAddress(0))
    val port = socket.localPort
    socket.close()
    return port
}

/** Whether a listener could bind [port] on loopback now; SO_REUSEADDR like the core's, so TIME_WAIT does not count. */
fun isLoopbackPortFree(port: Int): Boolean = try {
    ServerSocket().use {
        it.reuseAddress = true
        it.bind(InetSocketAddress(LOCALHOST, port))
    }
    true
} catch (_: IOException) {
    false
}

const val USER_AGENT = "Throne/Android/" + BuildConfig.VERSION_NAME
