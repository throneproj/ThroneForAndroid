package io.nekohasekai.sagernet.outbound.link

import io.nekohasekai.sagernet.outbound.QtStrings

/** Query items as QUrlQuery(url.query()) holds them: keys and values in PrettyDecoded form, order preserved. */
class LinkQuery(@JvmField val items: List<Pair<String, String>>) {

    fun has(key: String): Boolean = items.any { it.first == key }

    /** QUrlQuery::queryItemValue(key): PrettyDecoded, first match, "" when absent. */
    fun value(key: String): String = items.firstOrNull { it.first == key }?.second ?: ""

    /** QUrlQuery::queryItemValue(key, QUrl::FullyDecoded). */
    fun valueFully(key: String): String = LinkCodec.decodeComponent(value(key))

    /**
     * queryValueDecodings (utils.cpp): readings of a JSON query value, likeliest first; [spaceFirst] breaks the tie for
     * a bare '+' with neither %20 nor %2B.
     */
    fun valueDecodings(key: String, spaceFirst: Boolean): List<String> =
        percentDecodings(LinkCodec.recodeQueryFullyEncoded(value(key)), spaceFirst, 0)

    private fun percentDecodings(raw: String, spaceFirst: Boolean, depth: Int): List<String> {
        val literal = LinkCodec.decodeFully(raw)
        val form = LinkCodec.decodeFully(raw.replace("+", "%20"))
        // Form encoders (Go url.Values, quote_plus, URLEncoder) write a space as '+' and escape a real one; %20 beside a bare '+' means it is literal.
        val hasEscapedPlus = raw.contains("%2B") || raw.contains("%2b")
        val formFirst = raw.contains('+') && (hasEscapedPlus || (spaceFirst && !raw.contains("%20")))
        val result = LinkedHashSet<String>()
        for (text in if (formFirst) listOf(form, literal) else listOf(literal, form)) {
            // Some generators encode the value twice; no JSON text starts with '%'.
            val trimmed = QtStrings.trimmed(text)
            if (depth < 2 && trimmed.startsWith('%')) result.addAll(percentDecodings(trimmed, spaceFirst, depth + 1)) else result.add(text)
        }
        return result.toList()
    }

    /** GetQueryValue (Utils.cpp): the FullyDecoded value, [default] when the item is absent OR empty. */
    fun valueOr(key: String, default: String): String = valueFully(key).ifEmpty { default }

    fun isEmpty(): Boolean = items.isEmpty()

    companion object {
        @JvmField
        val EMPTY = LinkQuery(emptyList())
    }
}

/**
 * The components QUrl(link) exposes: [userName], [password], [path] and [fragment] are FullyDecoded, [host] is
 * the FullyEncoded form (ACE, lower case, IPv6 without brackets), [port] is -1 when absent.
 */
class ParsedLink(
    @JvmField val scheme: String,
    @JvmField val userName: String,
    @JvmField val password: String,
    @JvmField val host: String,
    @JvmField val port: Int,
    @JvmField val invalidPort: Boolean,
    @JvmField val invalidHost: Boolean,
    @JvmField val path: String,
    @JvmField val query: LinkQuery,
    @JvmField val fragment: String?,
    private val rawPath: String,
) {
    /** QUrl::isValid(). */
    val isValid: Boolean get() = !invalidPort && !invalidHost

    /** QUrl::path(QUrl::EncodeDelimiters). */
    fun pathEncodeDelimiters(): String = LinkCodec.encodePathDelimiters(rawPath)

    /** QUrl::port(defaultPort). */
    fun port(default: Int): Int = if (port >= 0) port else default

    /**
     * Configs::UserInfoPair: [userName] and [password] of a scheme whose user-info is always `id:secret` (#91): QUrl
     * splits at a literal ':' before decoding, so an encoded `%3A` leaves the whole pair in [userName] and [password] empty.
     */
    fun userInfoPair(): Pair<String, String> {
        if (password.isNotEmpty() || !userName.contains(':')) return userName to password
        return userName.substringBefore(':') to userName.substringAfter(':')
    }

    /** [userName] and [password], or the pair v2rayN base64s into the user name; a plain name like "user" is valid base64 too. */
    fun base64UserInfoPair(): Pair<String, String> {
        val pair = if (password.isEmpty()) Base64Strict.decodeToString(userName) else ""
        return if (pair.contains(':')) pair.substringBefore(':') to pair.substringAfter(':') else userName to password
    }
}

/** QUrl(link) in TolerantMode, reduced to what the profile parsers read. */
object LinkParser {

    /** Configs::EscapeUserInfoAts: Go's net/url splits the user-info at the last '@', QUrl at the first. */
    @JvmStatic
    fun escapeUserInfoAts(link: String): String {
        val schemeEnd = link.indexOf("://")
        if (schemeEnd < 0) return link
        val from = schemeEnd + 3
        var authEnd = link.length
        for (i in from until link.length) {
            val c = link[i]
            if (c == '/' || c == '?' || c == '#') {
                authEnd = i
                break
            }
        }
        val lastAt = link.lastIndexOf('@', authEnd - 1)
        if (lastAt < from) return link
        val userInfo = link.substring(from, lastAt)
        if (!userInfo.contains('@')) return link
        return link.substring(0, from) + userInfo.replace("@", "%40") + link.substring(lastAt)
    }

    @JvmStatic
    fun parse(link: String): ParsedLink {
        // QUrlPrivate::parse: '#' ends everything, '?' ends the hierarchical part, the first ':' before either may end a scheme
        var hash = -1
        var question = -1
        var colon = -1
        for (i in link.indices) {
            val c = link[i]
            if (c == '#') {
                hash = i
                break
            }
            if (question == -1) {
                if (c == ':' && colon == -1) colon = i else if (c == '?') question = i
            }
        }
        val len = link.length
        var scheme = ""
        var hierStart = 0
        if (colon != -1 && isValidScheme(link, colon)) {
            scheme = link.substring(0, colon).lowercase()
            hierStart = colon + 1
        }
        val hierEnd = minOf(if (question == -1) len else question, if (hash == -1) len else hash)

        var userName = ""
        var password = ""
        var host = ""
        var port = -1
        var invalidPort = false
        var invalidHost = false
        val pathStart: Int
        if (hierEnd - hierStart >= 2 && link[hierStart] == '/' && link[hierStart + 1] == '/') {
            var authorityEnd = hierEnd
            for (i in hierStart + 2 until hierEnd) {
                if (link[i] == '/') {
                    authorityEnd = i
                    break
                }
            }
            val auth = link.substring(hierStart + 2, authorityEnd)
            var from = 0
            val at = auth.indexOf('@')
            if (at >= 0) {
                val userInfo = auth.substring(0, at)
                val delim = userInfo.indexOf(':')
                userName = LinkCodec.decodeComponent(LinkCodec.tolerant(if (delim >= 0) userInfo.substring(0, delim) else userInfo))
                if (delim >= 0) password = LinkCodec.decodeComponent(LinkCodec.tolerant(userInfo.substring(delim + 1)))
                from = at + 1
            }
            val rest = auth.substring(from)
            var colonIndex = rest.lastIndexOf(':')
            if (colonIndex >= 0 && rest.startsWith("[")) {
                val closing = rest.indexOf(']')
                if (closing < 0 || closing > colonIndex) colonIndex = -1
            }
            if (colonIndex >= 0 && colonIndex != rest.length - 1) {
                val digits = rest.substring(colonIndex + 1)
                // Configs::StrictLinkAuthority: more than five digits after the leading zeros is out of range, as in Go
                val significant = digits.trimStart('0')
                val value = if (significant.length <= 5 && digits.all { it in '0'..'9' }) significant.ifEmpty { "0" }.toInt() else -1
                if (value in 0..65535) port = value else invalidPort = true
            }
            val hostRaw = if (colonIndex >= 0) rest.substring(0, colonIndex) else rest
            val normalized = Hosts.normalizeHost(hostRaw, percentDecode = true)
            if (normalized == null) invalidHost = true else host = normalized
            pathStart = authorityEnd
        } else {
            pathStart = hierStart
        }
        val rawPath = link.substring(pathStart, hierEnd)
        val path = LinkCodec.decodeComponent(LinkCodec.tolerant(rawPath))
        val query = if (question != -1) parseQuery(link.substring(question + 1, if (hash == -1) len else hash)) else LinkQuery.EMPTY
        val fragment = if (hash != -1) LinkCodec.decodeComponent(LinkCodec.tolerant(link.substring(hash + 1))) else null
        return ParsedLink(scheme, userName, password, host, port, invalidPort, invalidHost, path, query, fragment, rawPath)
    }

    private fun isValidScheme(link: String, colon: Int): Boolean {
        if (colon <= 0) return false
        val first = link[0]
        if (!(first in 'a'..'z' || first in 'A'..'Z')) return false
        for (i in 1 until colon) {
            val c = link[i]
            if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '+' || c == '-' || c == '.')) return false
        }
        return true
    }

    /** QUrlQuery::setQuery on url.query(): items split on '&', key/value at the first '='. */
    @JvmStatic
    fun parseQuery(rawQuery: String): LinkQuery {
        if (rawQuery.isEmpty()) return LinkQuery.EMPTY
        val text = LinkCodec.tolerant(rawQuery)
        val items = ArrayList<Pair<String, String>>()
        for (segment in text.split('&')) {
            val eq = segment.indexOf('=')
            val key = LinkCodec.decodePretty(if (eq >= 0) segment.substring(0, eq) else segment)
            val value = if (eq >= 0) LinkCodec.decodePretty(segment.substring(eq + 1)) else ""
            items.add(key to value)
        }
        return LinkQuery(items)
    }
}
