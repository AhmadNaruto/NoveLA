package my.noveldokusha.webview

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import my.noveldokusha.network.GeckoCookieJar
import my.noveldokusha.webview.challenge.ChallengeHeuristics
import my.noveldokusha.webview.challenge.ChallengePromptDelegate
import my.noveldokusha.webview.challenge.ChallengePromptRequest
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebRequestError
import timber.log.Timber

/**
 * Maps GeckoView [WebRequestError] codes to a user-readable error message.
 */
fun WebRequestError.toReadableMessage(): String =
    when (code) {
        WebRequestError.ERROR_UNKNOWN_HOST -> "Host not found (code=$code)"
        WebRequestError.ERROR_NET_TIMEOUT -> "Connection timed out (code=$code)"
        WebRequestError.ERROR_CONNECTION_REFUSED -> "Connection refused (code=$code)"
        WebRequestError.ERROR_OFFLINE -> "No internet connection (code=$code)"
        WebRequestError.ERROR_SECURITY_SSL,
        WebRequestError.ERROR_SECURITY_BAD_CERT,
        WebRequestError.ERROR_BAD_HSTS_CERT -> "SSL/TLS security error (code=$code)"
        WebRequestError.ERROR_REDIRECT_LOOP -> "Too many redirects (code=$code)"
        WebRequestError.ERROR_NET_INTERRUPT,
        WebRequestError.ERROR_NET_RESET -> "Connection interrupted (code=$code)"
        WebRequestError.ERROR_MALFORMED_URI,
        WebRequestError.ERROR_UNKNOWN_PROTOCOL -> "Unsupported or malformed URL (code=$code)"
        WebRequestError.ERROR_PROXY_CONNECTION_REFUSED,
        WebRequestError.ERROR_UNKNOWN_PROXY_HOST -> "Proxy connection failed (code=$code)"
        else -> "Page load failed (code=$code, category=$category)"
    }

/**
 * Compose state holder managing a [GeckoSession] lifecycle, navigation/progress/content delegates,
 * cookie clearing via [StorageController], and Cloudflare challenge detection.
 */
@Stable
class GeckoBrowserState(
    private val runtime: GeckoRuntime,
    val startUrl: String,
    private val cookieJar: GeckoCookieJar? = null,
    private val onChallengeSolved: (List<Cookie>) -> Unit = {},
) {
    var session: GeckoSession by mutableStateOf(createConfiguredSession())
        private set

    var currentUrl: String by mutableStateOf(startUrl)
        private set

    var title: String by mutableStateOf("")
        private set

    var loading: Boolean by mutableStateOf(false)
        private set

    var progress: Int by mutableIntStateOf(0)
        private set

    var canGoBack: Boolean by mutableStateOf(false)
        private set

    var error: String? by mutableStateOf(null)
        private set

    var sessionKey: Int by mutableIntStateOf(0)
        private set

    var isCloudflareChallenge: Boolean by mutableStateOf(false)
        private set

    var activePrompt: ChallengePromptRequest? by mutableStateOf(null)
        private set

    private var sawChallengeInSession: Boolean = false
    private var challengeSolvedNotified: Boolean = false
    private var currentPromptDelegate: ChallengePromptDelegate? = null

    fun open() {
        if (!ChallengeHeuristics.isAllowedWebUrl(startUrl)) {
            error = "Invalid or unsupported URL"
            return
        }
        if (!session.isOpen) {
            session.open(runtime)
        }
        session.loadUri(startUrl)
    }

    fun close() {
        currentPromptDelegate?.dismissActivePrompt()
        activePrompt = null
        if (session.isOpen) {
            session.stop()
            session.close()
        }
    }

    fun reload() {
        error = null
        session.reload()
    }

    fun goBack() {
        session.goBack()
    }

    fun dismissError() {
        error = null
    }

    /**
     * Stops and closes the active [GeckoSession], clears cookies and network cache either for
     * [host] (if non-null/non-blank) or globally via [StorageController], clears [cookieJar],
     * and opens a fresh [GeckoSession] with an incremented [sessionKey] to recreate [GeckoView].
     */
    fun clearCookies(host: String? = null, onCleared: () -> Unit = {}) {
        val urlToReload = currentUrl.ifBlank { startUrl }
        if (session.isOpen) {
            session.stop()
            session.close()
        }

        val flags = StorageController.ClearFlags.COOKIES or StorageController.ClearFlags.NETWORK_CACHE
        val clearResult = if (!host.isNullOrBlank()) {
            Timber.d("GeckoBrowserState.clearCookies: clearing host=%s", host)
            runtime.storageController.clearDataFromHost(host, flags)
        } else {
            Timber.d("GeckoBrowserState.clearCookies: clearing all cookies & network cache")
            runtime.storageController.clearData(flags)
        }

        clearResult.accept(
            {
                cookieJar?.clear()
                recreateAndOpenSession(urlToReload)
                onCleared()
            },
            { throwable ->
                Timber.e(throwable, "GeckoBrowserState.clearCookies failed (host=%s)", host)
                recreateAndOpenSession(urlToReload)
            }
        )
    }

    /**
     * Parses the host from [currentUrl] (falling back to [startUrl]) and clears cookies/cache
     * only for that host.
     */
    fun clearCookiesForCurrentHost(onCleared: () -> Unit = {}) {
        val host = currentUrl.toHttpUrlOrNull()?.host
            ?: startUrl.toHttpUrlOrNull()?.host
        clearCookies(host = host, onCleared = onCleared)
    }

    /**
     * Polls [currentUrl] and [title] until the Cloudflare challenge is no longer active
     * (URL does not contain "challenge" and title is not "Just a moment...") or [timeoutMs] expires.
     */
    suspend fun waitForChallengeComplete(timeoutMs: Long = 30_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        val initialTitle = title
        var observedChallenge = isCloudflareChallenge

        while (System.currentTimeMillis() < deadline) {
            if (isCloudflareChallenge) {
                observedChallenge = true
            }
            val urlNow = currentUrl
            val titleNow = title
            val urlClear = !urlNow.contains("challenge", ignoreCase = true)
            val titleClear = !titleNow.contains("Just a moment", ignoreCase = true)
            val titleChanged = if (observedChallenge) {
                titleNow != initialTitle && titleNow.isNotBlank()
            } else {
                !loading && titleNow.isNotBlank()
            }

            if (urlClear && titleClear && titleChanged) {
                notifyChallengeSolvedIfNeeded()
                return true
            }
            delay(250)
        }
        return false
    }

    private fun recreateAndOpenSession(urlToReload: String) {
        error = null
        loading = true
        progress = 0
        canGoBack = false
        isCloudflareChallenge = false
        sawChallengeInSession = false
        challengeSolvedNotified = false
        session = createConfiguredSession()
        session.open(runtime)
        sessionKey++
        if (urlToReload.isNotBlank()) {
            session.loadUri(urlToReload)
        }
    }

    private fun createConfiguredSession(): GeckoSession {
        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(false)
            .allowJavascript(true)
            .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
            .build()

        currentPromptDelegate?.dismissActivePrompt()
        val promptDelegateImpl = ChallengePromptDelegate(
            isSessionHidden = { false },
            onPromptRequested = { req -> activePrompt = req },
            onPromptFinished = { id ->
                if (activePrompt?.id == id) {
                    activePrompt = null
                }
            },
        ).also { currentPromptDelegate = it }

        return GeckoSession(settings).apply {
            promptDelegate = promptDelegateImpl
            navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onLocationChange(
                    session: GeckoSession,
                    url: String?,
                    perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
                    hasUserGesture: Boolean,
                ) {
                    if (!url.isNullOrBlank()) {
                        currentUrl = url
                    }
                    updateChallengeState()
                }

                override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                    this@GeckoBrowserState.canGoBack = canGoBack
                }

                override fun onLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest,
                ): GeckoResult<AllowOrDeny> {
                    if (!ChallengeHeuristics.isAllowedWebUrl(request.uri)) {
                        Timber.w(
                            "GeckoBrowserState: blocked unsafe URI %s",
                            ChallengeHeuristics.redactUrlForLog(request.uri),
                        )
                        return GeckoResult.deny()
                    }
                    if (request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW) {
                        session.loadUri(request.uri)
                        return GeckoResult.deny()
                    }
                    return GeckoResult.allow()
                }

                override fun onLoadError(
                    session: GeckoSession,
                    uri: String?,
                    error: WebRequestError,
                ): GeckoResult<String>? {
                    val readableError = error.toReadableMessage()
                    Timber.e("GeckoBrowserState.onLoadError: uri=%s msg=%s", uri, readableError)
                    this@GeckoBrowserState.error = readableError
                    this@GeckoBrowserState.loading = false
                    return null
                }
            }

            progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onPageStart(session: GeckoSession, url: String) {
                    currentUrl = url
                    loading = true
                    progress = 0
                    error = null
                    updateChallengeState()
                }

                override fun onPageStop(session: GeckoSession, success: Boolean) {
                    loading = false
                    if (success) {
                        progress = 100
                    }
                    updateChallengeState()
                    if (success && sawChallengeInSession && !isCloudflareChallenge) {
                        notifyChallengeSolvedIfNeeded()
                    }
                }

                override fun onProgressChange(session: GeckoSession, progress: Int) {
                    this@GeckoBrowserState.progress = progress.coerceIn(0, 100)
                }
            }

            contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onTitleChange(session: GeckoSession, title: String?) {
                    this@GeckoBrowserState.title = title.orEmpty()
                    val wasChallenge = isCloudflareChallenge
                    updateChallengeState()
                    if (wasChallenge && !isCloudflareChallenge) {
                        notifyChallengeSolvedIfNeeded()
                    }
                }
            }
        }
    }

    private fun updateChallengeState() {
        val detected = title.contains("Just a moment", ignoreCase = true) ||
            currentUrl.contains("challenge", ignoreCase = true)
        isCloudflareChallenge = detected
        if (detected) {
            sawChallengeInSession = true
            challengeSolvedNotified = false
        }
    }

    private fun notifyChallengeSolvedIfNeeded() {
        if (challengeSolvedNotified) return
        val urlClear = !currentUrl.contains("challenge", ignoreCase = true)
        val titleClear = !title.contains("Just a moment", ignoreCase = true)
        if (urlClear && titleClear) {
            challengeSolvedNotified = true
            val snapshot = cookieJar?.currentSnapshot().orEmpty()
            Timber.d("GeckoBrowserState: challenge solved, snapshotCookies=%d", snapshot.size)
            onChallengeSolved(snapshot)
        }
    }
}
