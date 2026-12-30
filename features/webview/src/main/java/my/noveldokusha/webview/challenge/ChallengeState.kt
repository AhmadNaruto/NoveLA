package my.noveldokusha.webview.challenge

/**
 * Finite states for the headless-by-default GeckoSession challenge flow.
 */
enum class ChallengeState {
    /** No active navigation or session flow. GeckoView stays hidden. */
    IDLE,

    /** Page is loading in the hidden GeckoView without showing UI to the user. */
    LOADING,

    /** Page load settled or signalled markers; evaluating whether challenge intervention is needed. */
    CHALLENGE_CHECK,

    /**
     * Human-in-the-loop verification is required (e.g., Cloudflare Turnstile / interactive challenge
     * or required prompt). The single attached GeckoView is revealed in InterventionUi.
     */
    USER_INTERVENTION_REQUIRED,

    /**
     * Challenge appears solved or clearance cookie was observed; verifying with target host/probe
     * before returning to hidden mode.
     */
    VERIFYING,

    /** Target page / clearance verified successfully. GeckoView returns to hidden mode. */
    SUCCESS,

    /** Unrecoverable error, IP block, timeout, or retry limit exhausted. */
    FAILED,

    /** User explicitly cancelled verification. No automatic retries are scheduled. */
    CANCELLED,
}

enum class ChallengeDetectionReason {
    URL_PATTERN,
    TITLE_MARKER,
    STALLED_PROGRESS,
    DOM_TURNSTILE_MARKER,
    PROMPT_REQUIRED,
    REPEAT_CHALLENGE,
    MANUAL_TRIGGER,
}

data class ChallengeSessionConfig(
    val loadTimeoutMs: Long = 20_000L,
    val stalledProgressThresholdMs: Long = 4_500L,
    val userInterventionTimeoutMs: Long = 120_000L,
    val verifyingTimeoutMs: Long = 15_000L,
    val maxRetries: Int = 2,
)

data class ChallengeSessionSnapshot(
    val state: ChallengeState = ChallengeState.IDLE,
    val targetUrl: String = "",
    val currentUrl: String = "",
    val pageTitle: String = "",
    val progress: Int = 0,
    val isLoading: Boolean = false,
    val retryCount: Int = 0,
    val maxRetries: Int = 2,
    val sawChallengeInFlow: Boolean = false,
    val hasCfClearance: Boolean = false,
    val domChallengeDetected: Boolean = false,
    val domMarkers: Set<String> = emptySet(),
    val detectionReason: ChallengeDetectionReason? = null,
    val failureReason: String? = null,
    val activePrompt: ChallengePromptRequest? = null,
) {
    /**
     * GeckoView is ONLY visible to the user during [ChallengeState.USER_INTERVENTION_REQUIRED].
     * In all other states (including [LOADING], [CHALLENGE_CHECK], [VERIFYING], and [SUCCESS]),
     * the session remains headless/hidden.
     */
    val isViewVisible: Boolean
        get() = state == ChallengeState.USER_INTERVENTION_REQUIRED

    val isTerminal: Boolean
        get() = state == ChallengeState.SUCCESS ||
            state == ChallengeState.FAILED ||
            state == ChallengeState.CANCELLED
}

sealed interface ChallengeEvent {
    data class Start(val url: String) : ChallengeEvent
    data class PageStarted(val url: String) : ChallengeEvent
    data class LocationChanged(val url: String) : ChallengeEvent
    data class ProgressChanged(val progress: Int, val url: String? = null) : ChallengeEvent
    data class TitleChanged(val title: String) : ChallengeEvent
    data class PageStopped(val success: Boolean) : ChallengeEvent
    data class DomMarkersObserved(val detected: Boolean, val markers: Set<String>) : ChallengeEvent
    data class CookieUpdated(val hasCfClearance: Boolean) : ChallengeEvent
    data class VerificationProbeResult(val isClear: Boolean, val reason: String? = null) : ChallengeEvent
    data class PromptRequested(val prompt: ChallengePromptRequest) : ChallengeEvent
    data class PromptResolved(val promptId: String) : ChallengeEvent
    data class ManualInterventionRequested(
        val reason: ChallengeDetectionReason = ChallengeDetectionReason.MANUAL_TRIGGER,
    ) : ChallengeEvent
    data object UserCancel : ChallengeEvent
    data object UserRetry : ChallengeEvent
    data class LoadError(val message: String, val isFatal: Boolean = true) : ChallengeEvent
    data object ContentProcessLost : ChallengeEvent
    data object Reset : ChallengeEvent
}
