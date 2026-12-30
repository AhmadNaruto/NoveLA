package my.noveldokusha.webview.challenge

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.util.Locale

/**
 * Pure-Kotlin URL validation, challenge heuristics, and log-redaction helpers.
 *
 * Security note:
 * - Only `http` and `https` schemes with a non-blank host are permitted.
 * - [redactUrlForLog] strips query strings and fragments so session tokens, OAuth codes,
 *   or challenge tickets are never written to logcat.
 */
object ChallengeHeuristics {

    private val ALLOWED_SCHEMES = setOf("http", "https")

    private val CHALLENGE_URL_MARKERS = listOf(
        "/cdn-cgi/challenge-platform",
        "/cdn-cgi/l/chk_",
        "__cf_chl_",
        "challenges.cloudflare.com",
        "cf-challenge",
        "ddos-guard.net",
    )

    private val CHALLENGE_TITLE_MARKERS = listOf(
        "just a moment",
        "attention required",
        "checking your browser",
        "verify you are human",
        "one more step",
        "ddos-guard",
    )

    private val IP_BLOCK_URL_MARKERS = listOf(
        "/cdn-cgi/error/",
        "error=1020",
        "error=1015",
    )

    /**
     * Validates that [url] is an HTTP(S) URL with a non-empty host.
     * Rejects `javascript:`, `file:`, `data:`, `content:`, `intent:`, and malformed URIs.
     */
    fun isAllowedWebUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim()
        val parsed = trimmed.toHttpUrlOrNull()
        if (parsed != null) {
            return parsed.scheme.lowercase(Locale.ROOT) in ALLOWED_SCHEMES &&
                parsed.host.isNotBlank()
        }
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            scheme in ALLOWED_SCHEMES && !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }

    fun extractHost(url: String?): String {
        if (url.isNullOrBlank()) return ""
        url.toHttpUrlOrNull()?.let { return it.host }
        return runCatching { URI(url.trim()).host.orEmpty() }.getOrDefault("")
    }

    /**
     * Returns `scheme://host/path` without query parameters or fragments so tokens/nonces
     * inside URLs are never exposed in logs.
     */
    fun redactUrlForLog(url: String?): String {
        if (url.isNullOrBlank()) return "<empty>"
        val parsed = url.toHttpUrlOrNull()
        if (parsed != null) {
            return "${parsed.scheme}://${parsed.host}${parsed.encodedPath}"
        }
        return runCatching {
            val uri = URI(url.trim())
            val scheme = uri.scheme ?: "unknown"
            val host = uri.host ?: "unknown"
            val path = uri.rawPath.orEmpty()
            "$scheme://$host$path"
        }.getOrDefault("<invalid-url>")
    }

    fun matchesChallengeUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.lowercase(Locale.ROOT)
        return CHALLENGE_URL_MARKERS.any { lower.contains(it) }
    }

    fun matchesChallengeTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        val lower = title.lowercase(Locale.ROOT)
        return CHALLENGE_TITLE_MARKERS.any { lower.contains(it) }
    }

    fun matchesIpBlockedUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.lowercase(Locale.ROOT)
        return IP_BLOCK_URL_MARKERS.any { lower.contains(it) }
    }
}
