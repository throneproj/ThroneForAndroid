package io.nekohasekai.sagernet.group

import androidx.core.net.toUri
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.SubHttpVersion
import io.nekohasekai.sagernet.database.SubUserInfo
import io.nekohasekai.sagernet.ktx.HttpGetOptions
import io.nekohasekai.sagernet.ktx.HttpGetResponse
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.httpGet
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date

/** GroupUpdater::fetch (GroupUpdater.cpp:448-463), plus the Android `content://` subscription URLs. */
object SubscriptionFetch {

    /** kMaxSubscriptionBytes (GroupUpdater.cpp:24). */
    const val MAX_BYTES = 64L * 1024 * 1024

    /** The body of an HTTP error status is logged up to this size. */
    private const val MAX_LOGGED_BODY = 4096

    /**
     * [error] is null on success; [subInfo] is what the headers and the body's head said ([SubscriptionMetadata]);
     * [routing] is the trimmed `routing` header (GroupUpdater.cpp fetch), "" when absent; [fileName] the
     * Content-Disposition file name without its extension, "" when absent or generic.
     */
    class Result(
        @JvmField val body: String,
        @JvmField val subInfo: SubUserInfo,
        @JvmField val error: String?,
        @JvmField val routing: String = "",
        @JvmField val fileName: String = "",
        @JvmField val hwid: HwidAnswer = HwidAnswer(),
    )

    /** HwidAnswer (GroupUpdater.hpp): what the panel said about this device's ID. */
    class HwidAnswer(
        @JvmField val active: Boolean = false,
        @JvmField val notSupported: Boolean = false,
        @JvmField val limitReached: Boolean = false,
        @JvmField val blocked: Boolean = false,
        @JvmField val status: Int = 0,
    ) {
        /** The panel serves only clients that send their HWID. */
        fun required(): Boolean = notSupported || (active && status in 400..499)

        /** The body is a placeholder or an error, never the subscription. */
        fun refused(): Boolean = required() || limitReached || blocked
    }

    fun fetch(url: String, rawName: String, identity: RequestIdentity): Result {
        // ImportUrl names the request by its URL, whose userinfo is the Basic auth credential.
        val name = withoutUserInfo(rawName)
        Logs.i(">>>>>>>> " + app.getString(R.string.subs_requesting, name))
        val result = if (url.startsWith("content://", ignoreCase = true)) readContent(url) else request(url, identity)
        if (result.error != null) {
            val reason = withoutUrls(result.error, url)
            Logs.w("<<<<<<<< " + app.getString(R.string.subs_request_error, name, reason + "\n" + withoutUrls(result.body, url)))
            return Result("", SubUserInfo(), reason, hwid = result.hwid)
        }
        Logs.i("<<<<<<<< " + app.getString(R.string.subs_request_finished, name))
        if (result.subInfo.serverInterval > 0) {
            Logs.i(app.getString(R.string.subs_server_interval, result.subInfo.serverInterval))
        }
        if (result.subInfo.refill > 0) {
            val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(result.subInfo.refill * 1000))
            Logs.i(app.getString(R.string.subs_traffic_resets_log, name, date))
        }
        return result
    }

    private val URL = Regex("""[A-Za-z][A-Za-z0-9+.\-]*://[^\s"'<>]+""")

    private val USER_INFO = Regex("""([A-Za-z][A-Za-z0-9+.\-]*://)[^/?#\s]*@""")

    private fun withoutUserInfo(text: String): String = USER_INFO.replace(text, "$1")

    /** withoutUrls (GroupUpdater.cpp): an HTTP error text can embed the request or redirect URL, and with it the subscription token. */
    private fun withoutUrls(text: String, url: String): String {
        fun hostOf(u: String): String = runCatching { u.toUri().host }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "\u2026"
        var redacted = text
        if (url.isNotEmpty()) redacted = redacted.replace(url, hostOf(url))
        return URL.replace(redacted) { hostOf(it.value) }
    }

    private fun request(url: String, identity: RequestIdentity): Result {
        val response = httpGet(
            url,
            HttpGetOptions(
                userAgent = identity.userAgent,
                headers = identity.headers(),
                maxBytes = MAX_BYTES,
                tlsVersion = identity.tlsVersion,
                http2 = identity.httpVersion != SubHttpVersion.HTTP11,
            ),
        )
        val hwid = hwidAnswerOf(response)
        if (!response.ok) {
            val body = String(response.data, 0, minOf(response.data.size, MAX_LOGGED_BODY), Charsets.UTF_8)
            return Result(body, SubUserInfo(), response.error, hwid = hwid)
        }
        val body = String(response.data, Charsets.UTF_8)
        return Result(
            body, SubscriptionMetadata.read(response::header, body), null, response.header(SubscriptionRoute.HEADER).trim(),
            dispositionName(response.header("Content-Disposition")), hwid,
        )
    }

    /** hwidAnswerOf (GroupUpdater.cpp). */
    private fun hwidAnswerOf(response: HttpGetResponse): HwidAnswer {
        fun flag(name: String) = response.header(name).trim().equals("true", ignoreCase = true)
        var notSupported = flag("x-hwid-not-supported")
        var limitReached = flag("x-hwid-max-devices-reached")
        // PasarGuard sends no x-hwid headers, only these 403 texts.
        if (response.status == 403) {
            val text = String(response.data, Charsets.UTF_8)
            notSupported = notSupported || text.contains("HWID header required")
            limitReached = limitReached || text.contains("Device limit reached")
        }
        return HwidAnswer(flag("x-hwid-active"), notSupported, limitReached, flag("x-hwid-blocked"), response.status)
    }

    private val DISPOSITION_EXTENSIONS = listOf(".yaml", ".yml", ".json", ".txt", ".conf")
    private val GENERIC_FILE_NAMES = setOf("subscription", "sub", "config", "clash", "proxies", "profile", "profiles", "singbox", "sing-box")

    /** dispositionName (GroupUpdater.cpp), RFC 6266: filename*=UTF-8''<percent-encoded> wins over filename="..." or a bare token. */
    internal fun dispositionName(header: String): String {
        var plain = ""
        var extended = ""
        // A quoted filename may hold a ';'.
        val parts = arrayListOf(StringBuilder())
        var quoted = false
        for (c in header) {
            if (c == '"') quoted = !quoted
            if (c == ';' && !quoted) parts.add(StringBuilder()) else parts.last().append(c)
        }
        for (builder in parts) {
            val part = builder.toString()
            val eq = part.indexOf('=')
            if (eq < 0) continue
            val key = part.substring(0, eq).trim().lowercase()
            var value = part.substring(eq + 1).trim()
            if (key == "filename*") {
                val quote = value.indexOf("''")
                if (quote >= 0) extended = LinkCodec.decodeFully(value.substring(quote + 2))
            } else if (key == "filename") {
                if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) value = value.substring(1, value.length - 1)
                plain = value
            }
        }
        var name = extended.ifEmpty { plain }
        // filename* must encode a '/', so a decoded one is part of the title (3x-ui path-escapes its profile title there).
        if (extended.isEmpty()) name = name.substring(maxOf(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1)
        name = name.trim()
        DISPOSITION_EXTENSIONS.firstOrNull { name.endsWith(it, ignoreCase = true) }?.let { name = name.dropLast(it.length) }
        name = name.trim()
        if (name.length > 64 || GENERIC_FILE_NAMES.any { it.equals(name, ignoreCase = true) }) return ""
        return name
    }

    private fun readContent(url: String): Result = try {
        val input = app.contentResolver.openInputStream(url.toUri()) ?: error("cannot open $url")
        val out = ByteArrayOutputStream()
        input.use {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_BYTES) error(app.getString(R.string.subs_response_too_large, MAX_BYTES / (1024 * 1024)))
            }
        }
        val body = out.toString(Charsets.UTF_8.name())
        Result(body, SubscriptionMetadata.read({ "" }, body), null)
    } catch (e: Exception) {
        Result("", SubUserInfo(), e.readableMessage)
    }
}
