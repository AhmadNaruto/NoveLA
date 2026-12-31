package my.noveldokusha.webview

import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import my.noveldokusha.network.BrowserChallengeHandler
import my.noveldokusha.webview.challenge.ChallengeHeuristics
import my.noveldokusha.webview.challenge.HeadlessChallengeActivity
import my.noveldokusha.webview.challenge.SessionManager
import org.mozilla.geckoview.GeckoSession
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bridges `:networking`'s [BrowserChallengeHandler] to [SessionManager] and [HeadlessChallengeActivity].
 */
@Singleton
class GeckoBrowserChallengeHandler @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val sessionManager: SessionManager,
) : BrowserChallengeHandler {

    /**
     * WAJIB sama persis dengan User-Agent GeckoView (`GeckoSession.getDefaultUserAgent()`).
     * Cloudflare mengikat `cf_clearance` ke User-Agent dan IP address; mengganti UA di OkHttp
     * atau berpindah IP/VPN akan membatalkan `cf_clearance`.
     */
    override fun defaultUserAgent(): String = GeckoSession.getDefaultUserAgent()

    override suspend fun resolveAutomatic(
        url: String,
        timeoutMs: Long,
        isIpBlockedUrl: (String) -> Boolean,
        probeIsClear: suspend (url: String, cookieHeader: String, userAgent: String) -> Boolean,
    ): Boolean {
        if (!ChallengeHeuristics.isAllowedWebUrl(url)) {
            Timber.w("GeckoBrowserChallengeHandler: rejected invalid URL %s", ChallengeHeuristics.redactUrlForLog(url))
            return false
        }
        return sessionManager.runHeadless(
            url = url,
            timeoutMs = timeoutMs,
            keepSessionOnIntervention = true,
            ipBlockedPredicate = isIpBlockedUrl,
            probeIsClear = probeIsClear,
        )
    }

    override fun launchManualChallenge(url: String) {
        if (!ChallengeHeuristics.isAllowedWebUrl(url)) {
            Timber.w("GeckoBrowserChallengeHandler: refused manual launch for invalid URL")
            return
        }
        // Must NOT call GeckoSession.isOpen directly here because launchManualChallenge()
        // is invoked from OkHttp background threads and GeckoSession enforces main-thread access.
        val canReuse = sessionManager.isSessionOpen()
        val intent = HeadlessChallengeActivity.createIntent(
            context = appContext,
            url = url,
            reuseActiveSession = canReuse,
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        appContext.startActivity(intent)
    }

    override fun clearHostStorage(url: String) {
        sessionManager.clearHostCookiesExplicitly(url)
    }
}
