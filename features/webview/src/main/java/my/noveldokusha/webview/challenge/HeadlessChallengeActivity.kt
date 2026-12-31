package my.noveldokusha.webview.challenge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import my.noveldokusha.core.LocaleManager
import my.noveldokusha.coreui.AppThemeProvider
import my.noveldokusha.coreui.theme.Theme
import my.noveldokusha.network.GeckoCookieJar
import my.noveldokusha.network.interceptors.CloudflareBypassSignal
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import timber.log.Timber
import javax.inject.Inject

/**
 * Single-Activity host demonstrating and running the headless-by-default GeckoSession flow:
 * 1. Starts in hidden mode (`HiddenGeckoViewHost` hidden while [ChallengeState.LOADING]).
 * 2. If the target page loads cleanly without a challenge, finishes with [RESULT_OK] without ever
 *    revealing the browser UI.
 * 3. If Cloudflare Turnstile / challenge is detected, reveals the exact same attached `GeckoView`
 *    with [InterventionUiChrome] ("Selesaikan verifikasi keamanan", Cancel, Retry).
 * 4. Once solved and verified, returns to hidden mode, preserves `cf_clearance` in the persistent
 *    GeckoProfile + [GeckoCookieJar], and returns [RESULT_OK].
 *
 * Lifecycle notes:
 * - Minimal state (`KEY_TARGET_URL`, `KEY_REUSE_EXISTING_SESSION`, `KEY_WAS_CANCELLED`) is saved
 *   across configuration changes and process death.
 * - `SessionManager.releaseSession()` is only called when finishing permanently (`!isChangingConfigurations`),
 *   so orientation/theme changes keep the active challenge session intact.
 */
@AndroidEntryPoint
class HeadlessChallengeActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context?) {
        val base = newBase ?: return super.attachBaseContext(null)
        super.attachBaseContext(LocaleManager.createAppLocaleContext(base))
    }

    @Inject lateinit var themeProvider: AppThemeProvider
    @Inject lateinit var sessionManager: SessionManager
    @Inject lateinit var cookieJar: GeckoCookieJar

    private var targetUrl: String = ""
    private var reuseExistingSession: Boolean = false
    private var wasCancelled: Boolean = false
    private var resultEmitted: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        targetUrl = savedInstanceState?.getString(KEY_TARGET_URL)
            ?: intent.getStringExtra(EXTRA_URL).orEmpty()
        reuseExistingSession = savedInstanceState?.getBoolean(KEY_REUSE_SESSION)
            ?: intent.getBooleanExtra(EXTRA_REUSE_ACTIVE_SESSION, false)
        wasCancelled = savedInstanceState?.getBoolean(KEY_WAS_CANCELLED) ?: false

        if (!ChallengeHeuristics.isAllowedWebUrl(targetUrl)) {
            Timber.w("HeadlessChallengeActivity: invalid or missing URL, finishing")
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        onBackPressedDispatcher.addCallback(this) {
            wasCancelled = true
            sessionManager.cancel()
        }

        val currentSnap = sessionManager.snapshot.value
        val alreadyRunningForUrl = currentSnap.state != ChallengeState.IDLE &&
            ChallengeHeuristics.extractHost(currentSnap.targetUrl)
                .equals(ChallengeHeuristics.extractHost(targetUrl), ignoreCase = true)

        if (!wasCancelled && savedInstanceState == null && !(reuseExistingSession && alreadyRunningForUrl)) {
            lifecycleScope.launch {
                sessionManager.startSession(url = targetUrl, reuseIfSameHost = true)
            }
        } else if (!wasCancelled && savedInstanceState != null && currentSnap.state == ChallengeState.IDLE) {
            // Process death recovery: restart flow safely from saved minimal targetUrl.
            lifecycleScope.launch {
                sessionManager.startSession(url = targetUrl, reuseIfSameHost = false)
            }
        }

        setContent {
            val snapshot by sessionManager.snapshot.collectAsState()

            LaunchedEffect(snapshot.state) {
                when (snapshot.state) {
                    ChallengeState.SUCCESS -> emitSuccessAndFinish()
                    ChallengeState.CANCELLED -> emitCancelAndFinish()
                    else -> Unit
                }
            }

            Theme(themeProvider = themeProvider) {
                HeadlessChallengeHostContent(
                    sessionManager = sessionManager,
                    snapshot = snapshot,
                    onCancel = {
                        wasCancelled = true
                        sessionManager.cancel()
                    },
                    onRetry = {
                        wasCancelled = false
                        sessionManager.retry()
                    },
                    onManualTrigger = {
                        sessionManager.requestManualIntervention()
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        sessionManager.setSessionActive(true)
    }

    override fun onPause() {
        sessionManager.setSessionActive(false)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TARGET_URL, targetUrl)
        outState.putBoolean(KEY_REUSE_SESSION, reuseExistingSession)
        outState.putBoolean(KEY_WAS_CANCELLED, wasCancelled)
    }

    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) {
            sessionManager.releaseSessionAsync()
        }
        super.onDestroy()
    }

    private fun emitSuccessAndFinish() {
        if (resultEmitted) return
        resultEmitted = true
        val host = targetUrl.toHttpUrlOrNull()?.host.orEmpty()
        if (host.isNotEmpty()) {
            CloudflareBypassSignal.markHostVerifiedInBrowser(host)
            CloudflareBypassSignal.notifyBypassFinished(host)
        }
        CloudflareBypassSignal.channel.trySend(Unit)
        setResult(Activity.RESULT_OK)
        finish()
    }

    private fun emitCancelAndFinish() {
        if (resultEmitted) return
        resultEmitted = true
        val host = targetUrl.toHttpUrlOrNull()?.host.orEmpty()
        if (host.isNotEmpty()) {
            CloudflareBypassSignal.abort(host)
            CloudflareBypassSignal.notifyBypassFinished(host)
        }
        CloudflareBypassSignal.channel.trySend(Unit)
        setResult(Activity.RESULT_CANCELED)
        finish()
    }

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_REUSE_ACTIVE_SESSION = "reuse_active_session"

        private const val KEY_TARGET_URL = "state_target_url"
        private const val KEY_REUSE_SESSION = "state_reuse_session"
        private const val KEY_WAS_CANCELLED = "state_was_cancelled"

        fun createIntent(
            context: Context,
            url: String,
            reuseActiveSession: Boolean = false,
        ): Intent = Intent(context, HeadlessChallengeActivity::class.java).apply {
            putExtra(EXTRA_URL, url)
            putExtra(EXTRA_REUSE_ACTIVE_SESSION, reuseActiveSession)
        }
    }
}
