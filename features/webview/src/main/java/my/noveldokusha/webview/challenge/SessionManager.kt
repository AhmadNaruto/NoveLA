package my.noveldokusha.webview.challenge

import android.content.Context
import android.os.Looper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import my.noveldokusha.network.GeckoCookieJar
import my.noveldokusha.webview.GeckoCookieBridge
import my.noveldokusha.webview.GeckoRuntimeHolder
import my.noveldokusha.webview.toReadableMessage
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebRequestError
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages the single persistent [GeckoRuntime], single reusable [GeckoSession],
 * and [ChallengeStateMachine] for headless-by-default web loading with human-in-the-loop
 * intervention.
 *
 * Key design invariants:
 * 1. **Single Runtime & Persistent Profile**: One process-wide [GeckoRuntime] and non-private
 *    [GeckoSessionSettings] (`usePrivateMode(false)`) preserve `cf_clearance` and site storage
 *    across sessions without clearing cookies between runs.
 * 2. **Single Session Reuse**: The same [GeckoSession] is used from initial hidden load through
 *    user intervention and post-challenge verification so User-Agent, viewport, locale, timezone,
 *    and cookies remain identical throughout the flow.
 * 3. **No `--headless` flag**: GeckoView on Android has no official headless mode; headless
 *    behavior is achieved by keeping the session attached to a hidden [GeckoView] container
 *    (or unattached during background pre-check) and revealing UI only on
 *    [ChallengeState.USER_INTERVENTION_REQUIRED].
 */
@Singleton
class SessionManager @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val cookieJar: GeckoCookieJar,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val stateMachine: ChallengeStateMachine = ChallengeStateMachine(
        config = ChallengeSessionConfig(),
        dispatcher = Dispatchers.Default,
        onRequestReload = {
            scope.launch {
                val target = stateMachine.snapshot.value.currentUrl
                    .ifBlank { stateMachine.snapshot.value.targetUrl }
                val s = activeSession
                if (s != null && s.isOpen) {
                    s.reload()
                } else if (ChallengeHeuristics.isAllowedWebUrl(target)) {
                    openAndLoadOnMain(target)
                }
            }
        },
    )

    val snapshot: StateFlow<ChallengeSessionSnapshot> = stateMachine.snapshot

    @Volatile
    private var activeSession: GeckoSession? = null

    /**
     * Thread-safe mirror of [GeckoSession.isOpen].
     * GeckoView enforces main-thread access on `GeckoSession.isOpen` (`IllegalThreadStateException`
     * if read from OkHttp/background threads), so non-UI callers must query [isSessionOpen].
     */
    private val sessionOpen = AtomicBoolean(false)

    @Volatile
    private var pendingClearJob: CompletableDeferred<Unit>? = null

    @Volatile
    private var promptDelegate: ChallengePromptDelegate? = null

    @Volatile
    private var attachedView: GeckoView? = null

    @Volatile
    private var customProbeIsClear: (suspend (url: String, cookieHeader: String, userAgent: String) -> Boolean)? = null

    @Volatile
    private var customIpBlockedPredicate: ((String) -> Boolean)? = null

    private var verifyJob: Job? = null
    private var listenersRegistered = false

    private val cookieListener: () -> Unit = {
        val target = stateMachine.snapshot.value.targetUrl
        val httpUrl = target.toHttpUrlOrNull()
        val hasClearance = httpUrl?.let { cookieJar.hasCfClearance(it) } ?: false
        stateMachine.dispatch(ChallengeEvent.CookieUpdated(hasClearance))
    }

    private val domProbeListener: (GeckoCookieBridge.DomProbeEvent) -> Unit = { event ->
        val cur = stateMachine.snapshot.value
        val expectedHost = ChallengeHeuristics.extractHost(cur.currentUrl.ifBlank { cur.targetUrl })
        if (event.host.isBlank() || expectedHost.isBlank() || event.host.equals(expectedHost, ignoreCase = true)) {
            stateMachine.dispatch(
                ChallengeEvent.DomMarkersObserved(
                    detected = event.detected,
                    markers = event.markers,
                ),
            )
        }
    }

    init {
        scope.launch {
            var previousState = ChallengeState.IDLE
            stateMachine.snapshot.collect { snap ->
                if (snap.state != previousState) {
                    Timber.d(
                        "SessionManager.state: %s -> %s (url=%s, visible=%s, retry=%d)",
                        previousState,
                        snap.state,
                        ChallengeHeuristics.redactUrlForLog(snap.currentUrl),
                        snap.isViewVisible,
                        snap.retryCount,
                    )
                    previousState = snap.state
                    if (snap.state == ChallengeState.VERIFYING) {
                        triggerVerificationCheck(snap)
                    } else if (snap.state == ChallengeState.CANCELLED || snap.state == ChallengeState.FAILED) {
                        promptDelegate?.dismissActivePrompt()
                    }
                }
            }
        }
    }

    /**
     * Exact User-Agent string used by all [GeckoSession] instances in this runtime.
     * Callers (e.g. OkHttp) MUST send this identical UA when reusing `cf_clearance`.
     */
    fun defaultUserAgent(): String = GeckoSession.getDefaultUserAgent()

    fun currentSession(): GeckoSession? = activeSession

    /**
     * Safe to call from any thread (including OkHttp dispatcher threads).
     */
    fun isSessionOpen(): Boolean = sessionOpen.get()

    /**
     * Starts or reuses the single [GeckoSession] in headless-by-default mode for [url].
     * Does NOT clear existing persistent cookies so previously obtained `cf_clearance`
     * or login sessions are preserved across invocations.
     */
    suspend fun startSession(
        url: String,
        reuseIfSameHost: Boolean = false,
        ipBlockedPredicate: ((String) -> Boolean)? = null,
        probeIsClear: (suspend (url: String, cookieHeader: String, userAgent: String) -> Boolean)? = null,
    ) {
        if (!ChallengeHeuristics.isAllowedWebUrl(url)) {
            Timber.w("SessionManager.startSession rejected invalid URL: %s", ChallengeHeuristics.redactUrlForLog(url))
            stateMachine.dispatch(ChallengeEvent.Start(url))
            return
        }

        // Wait for any explicit host-storage clear before opening a fresh GeckoSession.
        pendingClearJob?.await()

        customIpBlockedPredicate = ipBlockedPredicate
        customProbeIsClear = probeIsClear

        withContext(Dispatchers.Main) {
            val runtime = ensureRuntimeAndBridge()
            val existing = activeSession
            val sameHost = reuseIfSameHost &&
                existing != null &&
                existing.isOpen &&
                ChallengeHeuristics.extractHost(stateMachine.snapshot.value.targetUrl)
                    .equals(ChallengeHeuristics.extractHost(url), ignoreCase = true)

            stateMachine.dispatch(ChallengeEvent.Start(url))

            if (sameHost && existing != null) {
                Timber.d("SessionManager: reusing open GeckoSession for %s", ChallengeHeuristics.redactUrlForLog(url))
                existing.loadUri(url)
            } else {
                openAndLoadOnMain(url, runtime)
            }
        }
    }

    /**
     * Runs the flow headless first (without showing an Activity).
     *
     * @return `true` if the page or automatic JS challenge succeeded without human intervention.
     * If `USER_INTERVENTION_REQUIRED` is reached and [keepSessionOnIntervention] is `true`,
     * the open [GeckoSession] is kept alive so [HeadlessChallengeActivity] / [HiddenGeckoViewHost]
     * can immediately display the exact same session to the user.
     */
    suspend fun runHeadless(
        url: String,
        timeoutMs: Long = 15_000L,
        keepSessionOnIntervention: Boolean = true,
        ipBlockedPredicate: ((String) -> Boolean)? = null,
        probeIsClear: (suspend (url: String, cookieHeader: String, userAgent: String) -> Boolean)? = null,
    ): Boolean {
        startSession(
            url = url,
            reuseIfSameHost = false,
            ipBlockedPredicate = ipBlockedPredicate,
            probeIsClear = probeIsClear,
        )

        val terminal = withTimeoutOrNull(timeoutMs) {
            stateMachine.snapshot.first { snap ->
                snap.state == ChallengeState.SUCCESS ||
                    snap.state == ChallengeState.USER_INTERVENTION_REQUIRED ||
                    snap.state == ChallengeState.FAILED ||
                    snap.state == ChallengeState.CANCELLED
            }
        }

        val succeeded = terminal?.state == ChallengeState.SUCCESS
        if (!succeeded && !(keepSessionOnIntervention && terminal?.state == ChallengeState.USER_INTERVENTION_REQUIRED)) {
            releaseSession()
        }
        return succeeded
    }

    /**
     * Attaches the single active [GeckoSession] to [geckoView].
     * Reuses the existing session rather than creating a new one, preserving cookies, DOM state,
     * and fingerprint consistency across hidden <-> visible transitions.
     */
    fun attachToView(geckoView: GeckoView) {
        attachedView = geckoView
        val session = activeSession ?: return
        if (!session.isOpen) return
        if (geckoView.session !== session) {
            if (geckoView.session != null) {
                geckoView.releaseSession()
            }
            geckoView.setSession(session)
            Timber.d("SessionManager.attachToView: attached active GeckoSession")
        }
    }

    /**
     * Detaches [geckoView] only when the host view itself is leaving composition / destroyed.
     * Note: hiding vs showing [GeckoView] inside the same Activity does NOT call this method,
     * avoiding risky `GeckoSession` transfers across multiple `GeckoView` widgets.
     */
    fun detachFromView(geckoView: GeckoView) {
        if (attachedView === geckoView) {
            attachedView = null
        }
        if (geckoView.session != null) {
            geckoView.releaseSession()
        }
    }

    fun setSessionActive(active: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            scope.launch(Dispatchers.Main) { setSessionActive(active) }
            return
        }
        val session = activeSession ?: return
        if (session.isOpen) {
            session.setActive(active)
        }
    }

    fun requestManualIntervention(
        reason: ChallengeDetectionReason = ChallengeDetectionReason.MANUAL_TRIGGER,
    ) {
        stateMachine.dispatch(ChallengeEvent.ManualInterventionRequested(reason))
    }

    fun retry() {
        stateMachine.dispatch(ChallengeEvent.UserRetry)
    }

    fun cancel() {
        promptDelegate?.dismissActivePrompt()
        stateMachine.dispatch(ChallengeEvent.UserCancel)
    }

    /**
     * Explicitly clears cookies and network cache for [url]'s host.
     * Never called automatically between normal sessions so `cf_clearance` persists.
     * Safe to call from any thread (e.g. OkHttp interceptors).
     */
    fun clearHostCookiesExplicitly(url: String, onCleared: () -> Unit = {}) {
        val host = ChallengeHeuristics.extractHost(url)
        cookieJar.clear()
        // Mark session non-reusable immediately on caller thread so concurrent launches
        // do not attach to a pre-clear session or touch GeckoSession off the main thread.
        sessionOpen.set(false)
        val clearDeferred = CompletableDeferred<Unit>()
        pendingClearJob = clearDeferred

        scope.launch(Dispatchers.Main) {
            try {
                releaseSessionOnMain()
                val runtime = ensureRuntimeAndBridge()
                val flags = StorageController.ClearFlags.COOKIES or StorageController.ClearFlags.NETWORK_CACHE
                val result = if (host.isNotBlank()) {
                    Timber.d("SessionManager.clearHostCookiesExplicitly: host=%s", host)
                    runtime.storageController.clearDataFromHost(host, flags)
                } else {
                    runtime.storageController.clearData(flags)
                }
                result.accept(
                    {
                        clearDeferred.complete(Unit)
                        if (pendingClearJob === clearDeferred) pendingClearJob = null
                        onCleared()
                    },
                    { err ->
                        Timber.e(err, "SessionManager.clearHostCookiesExplicitly failed host=%s", host)
                        clearDeferred.complete(Unit)
                        if (pendingClearJob === clearDeferred) pendingClearJob = null
                        onCleared()
                    },
                )
            } catch (t: Throwable) {
                Timber.e(t, "SessionManager.clearHostCookiesExplicitly error host=%s", host)
                clearDeferred.complete(Unit)
                if (pendingClearJob === clearDeferred) pendingClearJob = null
                onCleared()
            }
        }
    }

    fun releaseSessionAsync() {
        sessionOpen.set(false)
        scope.launch(Dispatchers.Main) {
            releaseSession()
        }
    }

    suspend fun releaseSession() {
        sessionOpen.set(false)
        verifyJob?.cancel()
        verifyJob = null
        customProbeIsClear = null
        customIpBlockedPredicate = null

        withContext(Dispatchers.Main + NonCancellable) {
            releaseSessionOnMain()
            Timber.d("SessionManager.releaseSession: session closed cleanly")
        }
    }

    private fun releaseSessionOnMain() {
        sessionOpen.set(false)
        promptDelegate?.dismissActivePrompt()
        promptDelegate = null

        attachedView?.let { view ->
            if (view.session != null) {
                view.releaseSession()
            }
        }
        attachedView = null

        activeSession?.let { session ->
            if (session.isOpen) {
                session.stop()
                session.close()
            }
        }
        activeSession = null
        stateMachine.dispatch(ChallengeEvent.Reset)
    }

    private fun ensureRuntimeAndBridge(): GeckoRuntime {
        val runtime = GeckoRuntimeHolder.get(appContext)
        GeckoCookieBridge.install(runtime, cookieJar)
        if (!listenersRegistered) {
            listenersRegistered = true
            GeckoCookieBridge.registerCookieListener(cookieListener)
            GeckoCookieBridge.registerDomProbeListener(domProbeListener)
        }
        return runtime
    }

    private fun openAndLoadOnMain(
        url: String,
        runtime: GeckoRuntime = ensureRuntimeAndBridge(),
    ) {
        // Close any previous session cleanly before creating a fresh one for a new target flow.
        sessionOpen.set(false)
        activeSession?.let { old ->
            attachedView?.let { view ->
                if (view.session === old) {
                    view.releaseSession()
                }
            }
            if (old.isOpen) {
                old.stop()
                old.close()
            }
        }
        promptDelegate?.dismissActivePrompt()

        // Fingerprint consistency: fixed settings for the entire session lifetime.
        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(false)
            .allowJavascript(true)
            .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
            .build()

        val delegate = ChallengePromptDelegate(
            isSessionHidden = { !stateMachine.snapshot.value.isViewVisible },
            onPromptRequested = { req -> stateMachine.dispatch(ChallengeEvent.PromptRequested(req)) },
            onPromptFinished = { id -> stateMachine.dispatch(ChallengeEvent.PromptResolved(id)) },
        )
        promptDelegate = delegate

        val session = GeckoSession(settings).apply {
            promptDelegate = delegate

            navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onLocationChange(
                    session: GeckoSession,
                    url: String?,
                    perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
                    hasUserGesture: Boolean,
                ) {
                    if (url.isNullOrBlank()) return
                    if (customIpBlockedPredicate?.invoke(url) == true) {
                        stateMachine.dispatch(
                            ChallengeEvent.LoadError(
                                message = "Akses diblokir oleh host (IP/rate-limit error).",
                                isFatal = true,
                            ),
                        )
                        return
                    }
                    stateMachine.dispatch(ChallengeEvent.LocationChanged(url))
                }

                override fun onLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest,
                ): GeckoResult<AllowOrDeny> {
                    if (!ChallengeHeuristics.isAllowedWebUrl(request.uri)) {
                        Timber.w(
                            "SessionManager: blocked unsafe navigation scheme uri=%s",
                            ChallengeHeuristics.redactUrlForLog(request.uri),
                        )
                        return GeckoResult.deny()
                    }
                    // Keep target=_blank / popup navigations inside the SAME GeckoSession so
                    // Turnstile/OAuth steps retain identical cookies and fingerprint.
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
                    Timber.e(
                        "SessionManager.onLoadError: uri=%s msg=%s",
                        ChallengeHeuristics.redactUrlForLog(uri),
                        readableError,
                    )
                    stateMachine.dispatch(
                        ChallengeEvent.LoadError(
                            message = readableError,
                            isFatal = true,
                        ),
                    )
                    return null
                }
            }

            progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onPageStart(session: GeckoSession, url: String) {
                    stateMachine.dispatch(ChallengeEvent.PageStarted(url))
                }

                override fun onProgressChange(session: GeckoSession, progress: Int) {
                    stateMachine.dispatch(ChallengeEvent.ProgressChanged(progress))
                }

                override fun onPageStop(session: GeckoSession, success: Boolean) {
                    stateMachine.dispatch(ChallengeEvent.PageStopped(success))
                }
            }

            contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onTitleChange(session: GeckoSession, title: String?) {
                    stateMachine.dispatch(ChallengeEvent.TitleChanged(title.orEmpty()))
                }

                override fun onCrash(session: GeckoSession) {
                    Timber.e("SessionManager: Gecko content process crashed")
                    sessionOpen.set(false)
                    stateMachine.dispatch(ChallengeEvent.ContentProcessLost)
                }

                override fun onKill(session: GeckoSession) {
                    Timber.w("SessionManager: Gecko content process killed by OS")
                    sessionOpen.set(false)
                    stateMachine.dispatch(ChallengeEvent.ContentProcessLost)
                }
            }
        }

        activeSession = session
        session.open(runtime)
        sessionOpen.set(true)
        attachedView?.let { attachToView(it) }
        session.loadUri(url)
    }

    private fun triggerVerificationCheck(snap: ChallengeSessionSnapshot) {
        verifyJob?.cancel()
        verifyJob = scope.launch(Dispatchers.Default) {
            try {
                // Give WebExtension cookie bridge a short debounce window to flush cf_clearance.
                delay(350)

                val targetUrl = snap.targetUrl
                val httpUrl = targetUrl.toHttpUrlOrNull()
                val probe = customProbeIsClear

                val isClear = if (probe != null && httpUrl != null) {
                    val cookieHeader = cookieJar.formatCookieHeader(httpUrl)
                    probe(targetUrl, cookieHeader, defaultUserAgent())
                } else {
                    val hasClearance = httpUrl?.let { cookieJar.hasCfClearance(it) } ?: false
                    val noMarkers = !ChallengeHeuristics.matchesChallengeUrl(snap.currentUrl) &&
                        !ChallengeHeuristics.matchesChallengeTitle(snap.pageTitle) &&
                        !snap.domChallengeDetected
                    if (snap.sawChallengeInFlow) {
                        hasClearance && noMarkers
                    } else {
                        noMarkers
                    }
                }

                stateMachine.dispatch(
                    ChallengeEvent.VerificationProbeResult(
                        isClear = isClear,
                        reason = if (isClear) null else "Cookie cf_clearance belum valid atau challenge berulang.",
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.e(e, "SessionManager.verifyJob error")
                stateMachine.dispatch(
                    ChallengeEvent.VerificationProbeResult(
                        isClear = false,
                        reason = e.message ?: "Verifikasi gagal.",
                    ),
                )
            }
        }
    }
}
