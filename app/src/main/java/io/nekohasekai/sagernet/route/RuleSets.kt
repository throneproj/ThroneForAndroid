package io.nekohasekai.sagernet.route

import io.nekohasekai.sagernet.outbound.QtStrings
import java.util.zip.CRC32

object RuleSets {
    const val ADBLOCK_TAG = "throne-adblocksingbox"
    // Upstream publishes to the dist branch; main/rules/ stopped updating on 2026-10-29.
    const val ADBLOCK_URL = "https://raw.githubusercontent.com/217heidai/adblockfilters/dist/adblocksingbox.srs"

    /** ruleset_mirror values (Const.hpp:51-61). */
    const val MIRROR_GITHUB = 0
    const val MIRROR_CLOUDFLARE = 1
    const val MIRROR_GCORE = 2
    const val MIRROR_QUANTIL = 3
    const val MIRROR_FASTLY = 4
    const val MIRROR_CDN = 5

    const val FORMAT_BINARY = "binary"
    const val FORMAT_SOURCE = "source"

    /** The sing-box format of a rule-set URL; "" when it names neither a .srs nor a .json file (rule_set_url_format). */
    fun urlFormat(entry: String): String {
        val name = UrlText.fileName(QtStrings.trimmed(entry))
        return when {
            name.contains(".srs") -> FORMAT_BINARY
            name.endsWith(".json", ignoreCase = true) -> FORMAT_SOURCE
            else -> ""
        }
    }

    /** An http(s) URL naming a .srs or .json file (is_rule_set_url, RouteRule.cpp). */
    fun isUrl(entry: String): Boolean {
        val parts = UrlText.parse(QtStrings.trimmed(entry)) ?: return false
        if (parts.scheme != "http" && parts.scheme != "https") return false
        return urlFormat(entry).isNotEmpty()
    }

    /**
     * The rule-set tag of a rule_set entry (get_rule_set_name, RouteRule.cpp): names unchanged; URLs become
     * `<file with .srs→-srs, .json→-json>-<crc32>`, the same tag on both apps.
     */
    fun tagFor(entry: String): String {
        val e = QtStrings.trimmed(entry)
        if (!isUrl(e)) return e
        val crc = CRC32().apply { update(e.toByteArray(Charsets.UTF_8)) }.value
        val name = UrlText.fileName(e).replace(".srs", "-srs").replace(".json", "-json", ignoreCase = true)
        return name + "-" + java.lang.Long.toHexString(crc).padStart(8, '0')
    }

    /** get_jsdelivr_link (generate.h:65-96): raw.githubusercontent.com URLs through the chosen jsDelivr mirror. */
    fun mirrorLink(url: String, mirror: Int): String {
        if (mirror == MIRROR_GITHUB) return url
        val parts = UrlText.parse(url) ?: return url
        if (parts.host != "raw.githubusercontent.com") return url
        val sb = StringBuilder(
            when (mirror) {
                MIRROR_GCORE -> "https://gcore.jsdelivr.net/gh"
                MIRROR_QUANTIL -> "https://quantil.jsdelivr.net/gh"
                MIRROR_FASTLY -> "https://fastly.jsdelivr.net/gh"
                MIRROR_CDN -> "https://cdn.jsdelivr.net/gh"
                else -> "https://testingcf.jsdelivr.net/gh"
            }
        )
        var index = 0
        for (segment in parts.path.split('/')) {
            if (segment.isEmpty()) continue
            sb.append(if (index == 2) '@' else '/').append(segment)
            index++
        }
        return sb.toString()
    }
}
