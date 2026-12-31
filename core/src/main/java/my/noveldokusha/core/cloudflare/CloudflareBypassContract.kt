package my.noveldokusha.core.cloudflare

import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebViewClient
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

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
 * Explicit tiered bypass strategy progression:
 * [HEADLESS] (Level 1) -> single [MANUAL] escalation per challenge (Level 2) -> [COOLDOWN] (Level 3).
 */
enum class BypassStage {
    HEADLESS,
    MANUAL,
    COOLDOWN,
}

/**
 * Short-circuit and error classification policies shared between the networking interceptor
 * and the WebView challenge solver.
 */
object ChallengeUrlPolicy {

    val FATAL_MAIN_FRAME_ERROR_CODES = setOf(
        WebViewClient.ERROR_HOST_LOOKUP,
        WebViewClient.ERROR_CONNECT,
        WebViewClient.ERROR_TIMEOUT,
    )

    private val EXEMPT_HOSTS = setOf(
        "challenges.cloudflare.com",
        "cloudflare.com",
        "ddos-guard.net",
    )

    private val EXEMPT_PATH_MARKERS = listOf(
        "/cdn-cgi/",
    )

    fun isProxyConnectionError(error: WebResourceError?): Boolean {
        if (error == null) return false
        return error.errorCode == WebViewClient.ERROR_PROXY_AUTHENTICATION ||
            error.description?.toString()?.contains("ERR_PROXY_CONNECTION_FAILED", ignoreCase = true) == true
    }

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

/**
 * Contract for coordinating Cloudflare bypass lifecycle events across networking,
 * WebView solver, and UI feature modules without coupling features to OkHttp.
 */
interface CloudflareBypassNotifier {
    val channel: Channel<Unit>
    val bypassCompleted: SharedFlow<String>
    val bypassFinished: SharedFlow<String>

    fun abort(host: String)
    fun clearAbort(host: String)
    fun consumeAbort(host: String): Boolean
    fun notifyBypassCompleted(host: String)
    fun notifyBypassFinished(host: String)
}

object CloudflareBypassSignal : CloudflareBypassNotifier {
    override val channel = Channel<Unit>(Channel.CONFLATED)

    // Хосты, где WebView-обход аварийно прерван фатальной ошибкой челленджа.
    // Интерцептор извлекает запись (remove) после мануального флоу и фейлит запрос
    // без бесполезного finalRetry.
    private val abortedHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun abort(host: String) {
        abortedHosts.add(host)
        channel.trySend(Unit)
    }

    override fun clearAbort(host: String) {
        abortedHosts.remove(host)
    }

    // Извлекает запись об abort: true — хост был аварийно прерван.
    override fun consumeAbort(host: String): Boolean = abortedHosts.remove(host)

    private val _bypassCompleted = MutableSharedFlow<String>(extraBufferCapacity = 8)
    override val bypassCompleted: SharedFlow<String> = _bypassCompleted

    override fun notifyBypassCompleted(host: String) {
        _bypassCompleted.tryEmit(host)
    }

    // Эмитится на любом терминальном исходе попытки обхода (успех, give-up, таймаут)
    // и служит только для авто-закрытия WebViewActivity. replay=0 специально.
    private val _bypassFinished = MutableSharedFlow<String>(extraBufferCapacity = 8)
    override val bypassFinished: SharedFlow<String> = _bypassFinished

    override fun notifyBypassFinished(host: String) {
        _bypassFinished.tryEmit(host)
    }
}
