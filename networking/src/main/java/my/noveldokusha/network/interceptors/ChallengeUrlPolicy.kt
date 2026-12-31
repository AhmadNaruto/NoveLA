package my.noveldokusha.network.interceptors

import android.webkit.WebResourceRequest
import java.net.URI

/**
 * Snapshot and change-detection helpers for Cloudflare `cf_clearance` cookies.
 *
 * Detection is strictly based on a NEW / CHANGED `cf_clearance` value relative to the
 * snapshot taken before starting the solve session, avoiding false positives when a stale
 * pre-existing cookie could not be cleared cleanly across domain/path scopes.
 */
object ClearanceSnapshot {

    /** Extracts the `cf_clearance` cookie value from a semicolon-delimited Cookie header, or "". */
    fun extractCfClearance(cookieHeader: String?): String {
        if (cookieHeader.isNullOrBlank()) return ""
        return cookieHeader.split(";")
            .asSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("cf_clearance=") }
            ?.removePrefix("cf_clearance=")
            ?.trim()
            ?: ""
    }

    /**
     * Returns the new `cf_clearance` value if and only if [cookieHeader] contains a non-empty
     * `cf_clearance` different from [previousClearance]; otherwise returns `null`.
     */
    fun detectChangedClearance(cookieHeader: String?, previousClearance: String): String? {
        val current = extractCfClearance(cookieHeader)
        if (current.isEmpty() || current == previousClearance) return null
        return current
    }
}

/**
 * Explicit tiered bypass strategy progression (Kototoro-style):
 * [HEADLESS] (Level 1) -> single [MANUAL] escalation per challenge (Level 2) -> [COOLDOWN] (Level 3).
 */
enum class BypassStage {
    HEADLESS,
    MANUAL,
    COOLDOWN,
}

/**
 * Short-circuit policy ensuring Cloudflare, Turnstile, DDoS-Guard, and main-frame navigations
 * are never blocked or altered if an AdBlock / resource-filtering hook runs in WebView.
 */
object ChallengeUrlPolicy {

    private val EXEMPT_HOSTS = setOf(
        "challenges.cloudflare.com",
        "cloudflare.com",
        "ddos-guard.net",
    )

    private val EXEMPT_PATH_MARKERS = listOf(
        "/cdn-cgi/",
    )

    fun shouldBypassAdBlock(request: WebResourceRequest?): Boolean {
        if (request == null) return false
        return shouldBypassAdBlock(
            url = request.url?.toString(),
            isForMainFrame = request.isForMainFrame,
        )
    }

    fun shouldBypassAdBlock(url: String?, isForMainFrame: Boolean): Boolean {
        if (isForMainFrame) return true
        if (url.isNullOrBlank()) return false

        val lower = url.lowercase()
        if (lower.startsWith("about:blank") || lower.startsWith("about:srcdoc")) {
            return true
        }
        if (EXEMPT_PATH_MARKERS.any { lower.contains(it) }) {
            return true
        }

        val host = try {
            URI(url).host?.lowercase()
        } catch (_: Exception) {
            null
        } ?: extractHostFallback(lower) ?: return false

        return EXEMPT_HOSTS.any { exempt ->
            host == exempt || host.endsWith(".$exempt")
        }
    }

    private fun extractHostFallback(lowerUrl: String): String? {
        val afterScheme = lowerUrl.substringAfter("://", missingDelimiterValue = "")
        if (afterScheme.isEmpty()) return null
        return afterScheme
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringBefore(':')
            .takeIf { it.isNotEmpty() }
    }
}
