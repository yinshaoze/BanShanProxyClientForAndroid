package com.v2ray.ang.handler

import com.v2ray.ang.dto.entities.SubscriptionUsageInfo
import com.v2ray.ang.util.Utils
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Parses the account information subscription panels put in the response headers of the
 * subscription URL (the de-facto standard shared by 3x-ui, Marzban, Remnawave, Clash, v2rayN,
 * Throne, Hiddify and others):
 *
 * - `Subscription-Userinfo: upload=<bytes>; download=<bytes>; total=<bytes>; expire=<unix seconds>`
 * - `Profile-Title: <text>` or `base64:<base64 text>`
 * - `Support-Url: <link>` (usually a Telegram link)
 * - `Profile-Web-Page-Url: <link>` (the panel's subscription information page)
 * - `Announce: <text>` or `base64:<base64 text>` (the panel's announcement / 公告)
 *
 * A panel that does not use headers puts the same values in the leading `#key: value` (or
 * `//key: value`) comment lines of the subscription body; `#announce:` and `#notice:` are read
 * there as the announcement. This is what Throne's `SubscriptionMetadata.read` does and what the
 * panels that were written against v2rayN/Throne expect.
 *
 * Pure functions only, so the logic is covered by plain JVM tests.
 */
object SubscriptionInfoParser {
    private const val BASE64_PREFIX = "base64:"
    private const val MAX_TITLE_LENGTH = 100
    private const val MAX_URL_LENGTH = 2048
    private const val MAX_ANNOUNCE_LENGTH = 4096

    /** Only the body's head is scanned for metadata comments, however large the subscription is. */
    private const val HEAD_CHARS = 16384

    /** Values at or above this are epoch milliseconds, not seconds (year 5138 in seconds). */
    private const val MILLIS_THRESHOLD = 100_000_000_000L

    private val SAFE_SCHEMES = setOf("http", "https", "tg")
    private val TELEGRAM_HOSTS = setOf("t.me", "telegram.me", "telegram.dog", "telegram.org")

    /**
     * Builds usage info from raw header values and, optionally, the subscription body.
     *
     * @param announce Raw `Announce` header value.
     * @param body Subscription response body; used for the comment-line fallback only.
     * @return null when neither the headers nor the body carried anything supported, so the UI
     *   shows nothing.
     */
    fun parse(
        userInfo: String?,
        profileTitle: String?,
        supportUrl: String?,
        webPageUrl: String?,
        announce: String? = null,
        body: String? = null,
        decodeBase64: (String) -> String = Utils::decode,
    ): SubscriptionUsageInfo? {
        val fields = parseUserInfoFields(userInfo)
        val title = decodeHeaderValue(profileTitle, MAX_TITLE_LENGTH, decodeBase64)
        val support = sanitizeLink(supportUrl)
        val webPage = sanitizeLink(webPageUrl)
        // The header wins; the body's comment lines are only a fallback.
        val message = announceText(announce, decodeBase64) ?: parseAnnounceFromBody(body, decodeBase64)

        if (fields == null && title == null && support == null && webPage == null && message == null) {
            return null
        }

        return SubscriptionUsageInfo(
            upload = fields?.get("upload") ?: 0,
            download = fields?.get("download") ?: 0,
            total = fields?.get("total") ?: 0,
            expire = normalizeExpire(fields?.get("expire") ?: 0),
            title = title,
            supportUrl = support,
            webPageUrl = webPage,
            announce = message,
        )
    }

    /**
     * The subscription URL itself answers with the panel's information page when it is opened in
     * a browser (3x-ui, Marzban), so it is the fallback target of the "info page" button.
     */
    fun withWebPageFallback(info: SubscriptionUsageInfo, subscriptionUrl: String): SubscriptionUsageInfo {
        if (info.webPageUrl != null) return info
        return info.copy(webPageUrl = sanitizeLink(subscriptionUrl))
    }

    /** Returns [raw] when it is an http(s) or tg:// link that is safe to hand to ACTION_VIEW. */
    fun sanitizeLink(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.length > MAX_URL_LENGTH) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme !in SAFE_SCHEMES) return null
        if (scheme != "tg" && uri.host.isNullOrEmpty()) return null
        return value
    }

    /** True for links that open in the Telegram app. */
    fun isTelegramLink(url: String?): Boolean {
        val uri = runCatching { URI(url.orEmpty().trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme == "tg") return true
        return uri.host?.lowercase(Locale.ROOT) in TELEGRAM_HOSTS
    }

    /**
     * Reads the announcement from the head of a subscription body.
     *
     * Panels that do not set the `Announce` header prepend `#announce: <text>` (some write
     * `#notice:`), the same convention v2rayN uses for the other profile headers. Only the
     * leading comment block is read: the first line that is not a comment ends the scan, so a
     * node whose remark happens to contain `announce:` is never mistaken for the panel's text.
     *
     * @return the decoded announcement, or null when the body has none.
     */
    fun parseAnnounceFromBody(
        body: String?,
        decodeBase64: (String) -> String = Utils::decode,
    ): String? {
        if (body.isNullOrEmpty()) return null
        val head = metadataHead(body, decodeBase64)
        var message: String? = null
        for (rawLine in head.lineSequence()) {
            val line = rawLine.trim(*TRIM_CHARS)
            if (line.isEmpty()) continue
            if (!line.startsWith('#') && !line.startsWith("//")) break
            val comment = line.removePrefix("//").removePrefix("#").trim(*TRIM_CHARS)
            val separator = comment.indexOf(':')
            if (separator <= 0) continue
            val key = comment.substring(0, separator).trim(*TRIM_CHARS)
            if (!key.startsWith("announce", ignoreCase = true) &&
                !key.startsWith("notice", ignoreCase = true)
            ) {
                continue
            }
            message = announceText(comment.substring(separator + 1), decodeBase64)
            if (message != null) break
        }
        return message
    }

    private fun parseUserInfoFields(header: String?): Map<String, Long>? {
        if (header.isNullOrBlank()) return null
        val result = HashMap<String, Long>()
        for (part in header.split(';')) {
            val separator = part.indexOf('=')
            if (separator <= 0) continue
            val key = part.substring(0, separator).trim().lowercase(Locale.ROOT)
            val raw = part.substring(separator + 1).trim()
            val number = raw.toLongOrNull() ?: raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.toLong()
            if (number != null) result[key] = number.coerceAtLeast(0)
        }
        return result.takeIf { it.isNotEmpty() }
    }

    private fun normalizeExpire(value: Long): Long =
        if (value >= MILLIS_THRESHOLD) value / 1000 else value

    /**
     * A title or announcement value: `base64:` payloads are decoded, percent-encoded titles are
     * unescaped.
     */
    private fun decodeHeaderValue(
        raw: String?,
        maxLength: Int,
        decodeBase64: (String) -> String,
    ): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val decoded = when {
            value.startsWith(BASE64_PREFIX, ignoreCase = true) ->
                decodeBase64(value.substring(BASE64_PREFIX.length).trim())

            value.contains('%') ->
                runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

            else -> value
        }
        return decoded.trim().take(maxLength).ifEmpty { null }
    }

    /**
     * An announcement value. No percent-decoding: unlike a title, an announcement is free text
     * and a literal `%` in it must stay one. A bare `base64:` (a panel with an empty template)
     * reads as no announcement at all.
     */
    private fun announceText(raw: String?, decodeBase64: (String) -> String): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val decoded = if (value.startsWith(BASE64_PREFIX, ignoreCase = true)) {
            decodeBase64(value.substring(BASE64_PREFIX.length).trim())
        } else {
            value
        }
        return decoded.trim().take(MAX_ANNOUNCE_LENGTH).ifEmpty { null }
    }

    /**
     * The body's head, decoded first when the whole body is one base64 blob: a base64
     * subscription starts with the same `#key: value` comments once decoded.
     */
    private fun metadataHead(body: String, decodeBase64: (String) -> String): String {
        val trimmed = body.trim(*TRIM_CHARS)
        val head = trimmed.take(HEAD_CHARS)
        val compact = head.filterNot { it.isWhitespace() }
        if (compact.isEmpty() || !compact.all(::isBase64Char)) return head
        val decoded = decodeBase64(compact.substring(0, compact.length and 3.inv()))
        return decoded.ifEmpty { head }
    }

    /** The base64 alphabet, padding included. */
    private fun isBase64Char(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' || c == '='

    /** ASCII whitespace plus NBSP and a leading BOM, as the panels emit them. */
    private val TRIM_CHARS = charArrayOf(
        ' ', '\t', '\n', '\r', '\u000B', '\u000C', '\u00A0', '\uFEFF'
    )
}
