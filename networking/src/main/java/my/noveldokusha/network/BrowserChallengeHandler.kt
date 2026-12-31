package my.noveldokusha.network

/**
 * Lightweight response returned by [BrowserChallengeHandler.fetchViaGecko] when a request
 * must be executed through GeckoView's native NSS TLS + HTTP/2 + cookie stack.
 */
data class GeckoFetchResponse(
    val statusCode: Int,
    val uri: String,
    val headers: Map<String, String>,
    val body: ByteArray,
)

/**
 * Decouples `:networking` from the GeckoView implementation in `:features:webview`.
 */
interface BrowserChallengeHandler {

    /**
     * Returns GeckoView's exact default User-Agent (`GeckoSession.getDefaultUserAgent()`).
     * OkHttp MUST use this identical User-Agent so `cf_clearance` cookies remain valid.
     */
    fun defaultUserAgent(): String

    /**
     * Attempts headless/background challenge resolution via GeckoSession without UI.
     */
    suspend fun resolveAutomatic(
        url: String,
        timeoutMs: Long,
        isIpBlockedUrl: (String) -> Boolean,
        probeIsClear: suspend (url: String, cookieHeader: String, userAgent: String) -> Boolean,
    ): Boolean

    /**
     * Launches the interactive GeckoBrowserActivity for manual Turnstile/captcha/login solving.
     */
    fun launchManualChallenge(url: String)

    /**
     * Clears cookies and network cache for [url]'s host in GeckoView storage + CookieJar.
     */
    fun clearHostStorage(url: String)

    /**
     * Executes an HTTP(S) request directly via GeckoView's `GeckoWebExecutor` so strict
     * Cloudflare zones that validate TLS/JA3/HTTP2 fingerprints alongside `cf_clearance`
     * receive Gecko's native NSS TLS + HTTP/2 stack and persistent cookie jar.
     */
    suspend fun fetchViaGecko(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        followRedirects: Boolean = true,
        timeoutMs: Long = 20_000L,
    ): GeckoFetchResponse? = null
}
