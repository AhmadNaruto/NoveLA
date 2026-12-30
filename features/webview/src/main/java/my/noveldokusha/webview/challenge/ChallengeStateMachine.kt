package my.noveldokusha.webview.challenge

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Deterministic, pure-Kotlin state machine driving the headless-by-default challenge flow.
 *
 * State transitions:
 * - [ChallengeState.IDLE] -> [ChallengeState.LOADING] via [ChallengeEvent.Start]
 * - [ChallengeState.LOADING] -> [ChallengeState.CHALLENGE_CHECK] on page stop or challenge signal
 * - [ChallengeState.CHALLENGE_CHECK] ->
 *     - [ChallengeState.USER_INTERVENTION_REQUIRED] when URL/title/DOM/stall/prompt requires human interaction
 *     - [ChallengeState.VERIFYING] when clearance cookie or clean transition needs probe confirmation
 *     - [ChallengeState.SUCCESS] when normal page loaded with no challenge markers
 * - [ChallengeState.USER_INTERVENTION_REQUIRED] ->
 *     - [ChallengeState.VERIFYING] when page leaves challenge or `cf_clearance` arrives
 *     - [ChallengeState.CANCELLED] on [ChallengeEvent.UserCancel] (never retries automatically)
 *     - [ChallengeState.LOADING] on [ChallengeEvent.UserRetry]
 * - [ChallengeState.VERIFYING] ->
 *     - [ChallengeState.SUCCESS] when verification probe confirms access (UI hides automatically)
 *     - [ChallengeState.USER_INTERVENTION_REQUIRED] on expired/rejected clearance if retries remain
 *     - [ChallengeState.FAILED] when retries exhausted or fatal error occurs
 */
class ChallengeStateMachine(
    private val config: ChallengeSessionConfig = ChallengeSessionConfig(),
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onRequestReload: () -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val stateLock = Any()

    private val _snapshot = MutableStateFlow(
        ChallengeSessionSnapshot(maxRetries = config.maxRetries),
    )
    val snapshot: StateFlow<ChallengeSessionSnapshot> = _snapshot.asStateFlow()

    private var phaseTimeoutJob: Job? = null
    private var stallWatchdogJob: Job? = null

    fun dispatch(event: ChallengeEvent): ChallengeSessionSnapshot {
        val updated: ChallengeSessionSnapshot
        var shouldTriggerReload = false

        synchronized(stateLock) {
            val cur = _snapshot.value
            updated = reduce(cur, event)
            _snapshot.value = updated

            if (updated.state != cur.state) {
                manageTimersLocked(updated)
            } else if (event is ChallengeEvent.ProgressChanged && updated.state == ChallengeState.LOADING) {
                // Reset stall watchdog whenever load progress advances below 100%.
                restartStallWatchdogLocked(updated)
            }

            if (event is ChallengeEvent.UserRetry &&
                cur.state != ChallengeState.LOADING &&
                updated.state == ChallengeState.LOADING
            ) {
                shouldTriggerReload = true
            }
        }

        if (shouldTriggerReload) {
            onRequestReload()
        }
        return updated
    }

    fun close() {
        synchronized(stateLock) {
            phaseTimeoutJob?.cancel()
            stallWatchdogJob?.cancel()
        }
        scope.cancel()
    }

    private fun reduce(
        cur: ChallengeSessionSnapshot,
        event: ChallengeEvent,
    ): ChallengeSessionSnapshot {
        return when (event) {
            is ChallengeEvent.Reset -> {
                ChallengeSessionSnapshot(maxRetries = config.maxRetries)
            }

            is ChallengeEvent.Start -> {
                if (!ChallengeHeuristics.isAllowedWebUrl(event.url)) {
                    cur.copy(
                        state = ChallengeState.FAILED,
                        targetUrl = event.url,
                        isLoading = false,
                        failureReason = "URL tidak valid atau skema tidak didukung.",
                    )
                } else {
                    ChallengeSessionSnapshot(
                        state = ChallengeState.LOADING,
                        targetUrl = event.url,
                        currentUrl = event.url,
                        isLoading = true,
                        progress = 0,
                        retryCount = 0,
                        maxRetries = config.maxRetries,
                    )
                }
            }

            is ChallengeEvent.UserCancel -> {
                if (cur.state == ChallengeState.IDLE || cur.state == ChallengeState.SUCCESS) {
                    cur
                } else {
                    cur.copy(
                        state = ChallengeState.CANCELLED,
                        isLoading = false,
                        activePrompt = null,
                        failureReason = "Verifikasi dibatalkan oleh pengguna.",
                    )
                }
            }

            is ChallengeEvent.UserRetry -> {
                if (cur.targetUrl.isBlank()) {
                    cur
                } else if (cur.retryCount >= config.maxRetries && cur.state == ChallengeState.FAILED) {
                    cur
                } else {
                    cur.copy(
                        state = ChallengeState.LOADING,
                        isLoading = true,
                        progress = 0,
                        failureReason = null,
                        activePrompt = null,
                        domChallengeDetected = false,
                        domMarkers = emptySet(),
                        retryCount = if (cur.state == ChallengeState.USER_INTERVENTION_REQUIRED ||
                            cur.state == ChallengeState.FAILED
                        ) {
                            (cur.retryCount + 1).coerceAtMost(config.maxRetries)
                        } else {
                            cur.retryCount
                        },
                    )
                }
            }

            is ChallengeEvent.PageStarted -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else {
                    val ipBlocked = ChallengeHeuristics.matchesIpBlockedUrl(event.url)
                    if (ipBlocked) {
                        return cur.copy(
                            state = ChallengeState.FAILED,
                            currentUrl = event.url,
                            isLoading = false,
                            failureReason = "Akses diblokir oleh host (IP/rate-limit error).",
                        )
                    }
                    val urlMarker = ChallengeHeuristics.matchesChallengeUrl(event.url)
                    val nextState = when {
                        cur.state == ChallengeState.USER_INTERVENTION_REQUIRED -> ChallengeState.USER_INTERVENTION_REQUIRED
                        urlMarker -> ChallengeState.CHALLENGE_CHECK
                        else -> cur.state
                    }
                    cur.copy(
                        state = nextState,
                        currentUrl = event.url,
                        isLoading = true,
                        progress = 0,
                        domChallengeDetected = false,
                        domMarkers = emptySet(),
                        sawChallengeInFlow = cur.sawChallengeInFlow || urlMarker,
                        detectionReason = if (urlMarker) ChallengeDetectionReason.URL_PATTERN else cur.detectionReason,
                    )
                }
            }

            is ChallengeEvent.LocationChanged -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else if (ChallengeHeuristics.matchesIpBlockedUrl(event.url)) {
                    cur.copy(
                        state = ChallengeState.FAILED,
                        currentUrl = event.url,
                        isLoading = false,
                        failureReason = "Akses diblokir oleh host (IP/rate-limit error).",
                    )
                } else {
                    val urlMarker = ChallengeHeuristics.matchesChallengeUrl(event.url)
                    val updated = cur.copy(
                        currentUrl = event.url,
                        sawChallengeInFlow = cur.sawChallengeInFlow || urlMarker,
                        detectionReason = if (urlMarker) ChallengeDetectionReason.URL_PATTERN else cur.detectionReason,
                    )
                    evaluateActiveSignals(updated, pageJustStopped = false)
                }
            }

            is ChallengeEvent.ProgressChanged -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else {
                    cur.copy(
                        progress = event.progress.coerceIn(0, 100),
                        currentUrl = event.url?.takeIf { it.isNotBlank() } ?: cur.currentUrl,
                    )
                }
            }

            is ChallengeEvent.TitleChanged -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else {
                    val titleMarker = ChallengeHeuristics.matchesChallengeTitle(event.title)
                    val updated = cur.copy(
                        pageTitle = event.title,
                        sawChallengeInFlow = cur.sawChallengeInFlow || titleMarker,
                        detectionReason = if (titleMarker && cur.detectionReason == null) {
                            ChallengeDetectionReason.TITLE_MARKER
                        } else {
                            cur.detectionReason
                        },
                    )
                    evaluateActiveSignals(updated, pageJustStopped = false)
                }
            }

            is ChallengeEvent.DomMarkersObserved -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else {
                    val updated = cur.copy(
                        domChallengeDetected = event.detected,
                        domMarkers = event.markers,
                        sawChallengeInFlow = cur.sawChallengeInFlow || event.detected,
                        detectionReason = if (event.detected) {
                            ChallengeDetectionReason.DOM_TURNSTILE_MARKER
                        } else {
                            cur.detectionReason
                        },
                    )
                    evaluateActiveSignals(updated, pageJustStopped = false)
                }
            }

            is ChallengeEvent.PageStopped -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else if (!event.success && !hasChallengeIndicators(cur)) {
                    cur.copy(
                        state = ChallengeState.FAILED,
                        isLoading = false,
                        failureReason = "Gagal memuat halaman.",
                    )
                } else {
                    val updated = cur.copy(
                        isLoading = false,
                        progress = if (event.success) 100 else cur.progress,
                    )
                    evaluateActiveSignals(updated, pageJustStopped = true)
                }
            }

            is ChallengeEvent.CookieUpdated -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else {
                    val updated = cur.copy(hasCfClearance = event.hasCfClearance)
                    if (event.hasCfClearance &&
                        (cur.state == ChallengeState.USER_INTERVENTION_REQUIRED ||
                            cur.state == ChallengeState.CHALLENGE_CHECK) &&
                        !hasChallengeIndicators(updated)
                    ) {
                        updated.copy(state = ChallengeState.VERIFYING)
                    } else {
                        updated
                    }
                }
            }

            is ChallengeEvent.VerificationProbeResult -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else if (event.isClear) {
                    cur.copy(
                        state = ChallengeState.SUCCESS,
                        isLoading = false,
                        activePrompt = null,
                        failureReason = null,
                    )
                } else {
                    // Clearance rejected or expired: re-prompt user up to maxRetries instead of silent loop.
                    if (cur.retryCount < config.maxRetries) {
                        cur.copy(
                            state = ChallengeState.USER_INTERVENTION_REQUIRED,
                            isLoading = false,
                            retryCount = cur.retryCount + 1,
                            detectionReason = ChallengeDetectionReason.REPEAT_CHALLENGE,
                            failureReason = event.reason ?: "Verifikasi belum valid atau kedaluwarsa, silakan ulangi.",
                        )
                    } else {
                        cur.copy(
                            state = ChallengeState.FAILED,
                            isLoading = false,
                            activePrompt = null,
                            failureReason = event.reason ?: "Batas percobaan verifikasi terlampaui.",
                        )
                    }
                }
            }

            is ChallengeEvent.PromptRequested -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    event.prompt.dismiss()
                    cur
                } else {
                    cur.copy(
                        state = ChallengeState.USER_INTERVENTION_REQUIRED,
                        detectionReason = cur.detectionReason ?: ChallengeDetectionReason.PROMPT_REQUIRED,
                        activePrompt = event.prompt,
                    )
                }
            }

            is ChallengeEvent.PromptResolved -> {
                if (cur.activePrompt?.id == event.promptId) {
                    cur.copy(activePrompt = null)
                } else {
                    cur
                }
            }

            is ChallengeEvent.ManualInterventionRequested -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else {
                    cur.copy(
                        state = ChallengeState.USER_INTERVENTION_REQUIRED,
                        sawChallengeInFlow = true,
                        detectionReason = event.reason,
                    )
                }
            }

            is ChallengeEvent.LoadError -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else if (hasChallengeIndicators(cur) && !event.isFatal) {
                    cur.copy(
                        state = ChallengeState.USER_INTERVENTION_REQUIRED,
                        isLoading = false,
                        failureReason = event.message,
                    )
                } else {
                    cur.copy(
                        state = ChallengeState.FAILED,
                        isLoading = false,
                        activePrompt = null,
                        failureReason = event.message,
                    )
                }
            }

            is ChallengeEvent.ContentProcessLost -> {
                if (cur.isTerminal || cur.state == ChallengeState.IDLE) {
                    cur
                } else {
                    cur.copy(
                        state = ChallengeState.FAILED,
                        isLoading = false,
                        activePrompt = null,
                        failureReason = "Proses browser terhenti oleh sistem.",
                    )
                }
            }
        }
    }

    private fun hasChallengeIndicators(s: ChallengeSessionSnapshot): Boolean =
        ChallengeHeuristics.matchesChallengeUrl(s.currentUrl) ||
            ChallengeHeuristics.matchesChallengeTitle(s.pageTitle) ||
            s.domChallengeDetected

    private fun evaluateActiveSignals(
        s: ChallengeSessionSnapshot,
        pageJustStopped: Boolean,
    ): ChallengeSessionSnapshot {
        val challengeActive = hasChallengeIndicators(s)

        return when (s.state) {
            ChallengeState.LOADING -> {
                when {
                    // Explicit DOM widget or settled challenge page -> request human intervention.
                    s.domChallengeDetected -> s.copy(
                        state = ChallengeState.USER_INTERVENTION_REQUIRED,
                    )
                    pageJustStopped && challengeActive -> s.copy(
                        state = ChallengeState.USER_INTERVENTION_REQUIRED,
                    )
                    pageJustStopped && !challengeActive -> s.copy(
                        // Normal page finished loading without challenge -> move to CHALLENGE_CHECK/SUCCESS.
                        state = if (s.sawChallengeInFlow || s.hasCfClearance) {
                            ChallengeState.VERIFYING
                        } else {
                            ChallengeState.SUCCESS
                        },
                    )
                    challengeActive -> s.copy(state = ChallengeState.CHALLENGE_CHECK)
                    else -> s
                }
            }

            ChallengeState.CHALLENGE_CHECK -> {
                when {
                    s.domChallengeDetected -> s.copy(state = ChallengeState.USER_INTERVENTION_REQUIRED)
                    pageJustStopped && challengeActive -> s.copy(state = ChallengeState.USER_INTERVENTION_REQUIRED)
                    !challengeActive && (pageJustStopped || s.hasCfClearance) -> s.copy(
                        state = ChallengeState.VERIFYING,
                    )
                    else -> s
                }
            }

            ChallengeState.USER_INTERVENTION_REQUIRED -> {
                // Once user completes Turnstile/challenge, page navigates off challenge markers
                // or title leaves "Just a moment..." and cookie bridge delivers cf_clearance.
                if (!challengeActive && !s.isLoading &&
                    (s.pageTitle.isNotBlank() || s.hasCfClearance || pageJustStopped)
                ) {
                    s.copy(state = ChallengeState.VERIFYING)
                } else {
                    s
                }
            }

            else -> s
        }
    }

    private fun manageTimersLocked(snapshot: ChallengeSessionSnapshot) {
        phaseTimeoutJob?.cancel()
        stallWatchdogJob?.cancel()

        when (snapshot.state) {
            ChallengeState.LOADING -> {
                phaseTimeoutJob = scope.launch {
                    delay(config.loadTimeoutMs)
                    onPhaseTimeout(ChallengeState.LOADING)
                }
                restartStallWatchdogLocked(snapshot)
            }

            ChallengeState.CHALLENGE_CHECK -> {
                // Give JS-only automatic Turnstile/interstitial a short window before revealing UI.
                phaseTimeoutJob = scope.launch {
                    delay(config.stalledProgressThresholdMs)
                    onPhaseTimeout(ChallengeState.CHALLENGE_CHECK)
                }
            }

            ChallengeState.USER_INTERVENTION_REQUIRED -> {
                phaseTimeoutJob = scope.launch {
                    delay(config.userInterventionTimeoutMs)
                    onPhaseTimeout(ChallengeState.USER_INTERVENTION_REQUIRED)
                }
            }

            ChallengeState.VERIFYING -> {
                phaseTimeoutJob = scope.launch {
                    delay(config.verifyingTimeoutMs)
                    onPhaseTimeout(ChallengeState.VERIFYING)
                }
            }

            else -> Unit
        }
    }

    private fun restartStallWatchdogLocked(snapshot: ChallengeSessionSnapshot) {
        stallWatchdogJob?.cancel()
        if (snapshot.state != ChallengeState.LOADING) return
        stallWatchdogJob = scope.launch {
            delay(config.stalledProgressThresholdMs)
            synchronized(stateLock) {
                val cur = _snapshot.value
                if (cur.state == ChallengeState.LOADING && cur.isLoading && cur.progress < 100) {
                    val hasMarkers = hasChallengeIndicators(cur)
                    _snapshot.value = if (hasMarkers) {
                        cur.copy(
                            state = ChallengeState.USER_INTERVENTION_REQUIRED,
                            detectionReason = cur.detectionReason ?: ChallengeDetectionReason.STALLED_PROGRESS,
                        )
                    } else {
                        cur.copy(
                            state = ChallengeState.CHALLENGE_CHECK,
                            detectionReason = cur.detectionReason ?: ChallengeDetectionReason.STALLED_PROGRESS,
                        )
                    }
                    manageTimersLocked(_snapshot.value)
                }
            }
        }
    }

    private fun onPhaseTimeout(expectedState: ChallengeState) {
        synchronized(stateLock) {
            val cur = _snapshot.value
            if (cur.state != expectedState) return

            val next = when (expectedState) {
                ChallengeState.LOADING -> {
                    if (hasChallengeIndicators(cur)) {
                        cur.copy(
                            state = ChallengeState.USER_INTERVENTION_REQUIRED,
                            isLoading = false,
                            detectionReason = cur.detectionReason ?: ChallengeDetectionReason.STALLED_PROGRESS,
                        )
                    } else {
                        cur.copy(
                            state = ChallengeState.FAILED,
                            isLoading = false,
                            failureReason = "Waktu muat halaman habis.",
                        )
                    }
                }

                ChallengeState.CHALLENGE_CHECK -> {
                    cur.copy(
                        state = ChallengeState.USER_INTERVENTION_REQUIRED,
                        detectionReason = cur.detectionReason ?: ChallengeDetectionReason.STALLED_PROGRESS,
                    )
                }

                ChallengeState.USER_INTERVENTION_REQUIRED -> {
                    cur.copy(
                        state = ChallengeState.FAILED,
                        isLoading = false,
                        activePrompt = null,
                        failureReason = "Waktu verifikasi pengguna habis.",
                    )
                }

                ChallengeState.VERIFYING -> {
                    if (cur.retryCount < config.maxRetries) {
                        cur.copy(
                            state = ChallengeState.USER_INTERVENTION_REQUIRED,
                            retryCount = cur.retryCount + 1,
                            detectionReason = ChallengeDetectionReason.REPEAT_CHALLENGE,
                            failureReason = "Verifikasi waktu habis, silakan coba lagi.",
                        )
                    } else {
                        cur.copy(
                            state = ChallengeState.FAILED,
                            isLoading = false,
                            failureReason = "Waktu verifikasi habis.",
                        )
                    }
                }

                else -> cur
            }

            _snapshot.value = next
            if (next.state != cur.state) {
                manageTimersLocked(next)
            }
        }
    }
}
