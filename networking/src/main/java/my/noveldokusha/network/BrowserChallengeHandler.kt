package my.noveldokusha.network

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
}
