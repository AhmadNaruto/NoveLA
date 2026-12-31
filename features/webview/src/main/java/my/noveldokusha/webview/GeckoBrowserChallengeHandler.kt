package my.noveldokusha.webview

import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import my.noveldokusha.network.BrowserChallengeHandler
import my.noveldokusha.network.GeckoFetchResponse
import my.noveldokusha.webview.challenge.ChallengeHeuristics
import my.noveldokusha.webview.challenge.HeadlessChallengeActivity
import my.noveldokusha.webview.challenge.SessionManager
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebRequest
import org.mozilla.geckoview.WebResponse
import timber.log.Timber
import java.nio.ByteBuffer
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Bridges `:networking`'s [BrowserChallengeHandler] to [SessionManager],
 * [HeadlessChallengeActivity], and [GeckoWebExecutor].
 */
@Singleton
class GeckoBrowserChallengeHandler @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val sessionManager: SessionManager,
) : BrowserChallengeHandler {

    @Volatile
    private var webExecutor: GeckoWebExecutor? = null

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

    override suspend fun fetchViaGecko(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
        followRedirects: Boolean,
        timeoutMs: Long,
    ): GeckoFetchResponse? {
        if (!ChallengeHeuristics.isAllowedWebUrl(url)) {
            Timber.w("GeckoBrowserChallengeHandler.fetchViaGecko: invalid URL %s", ChallengeHeuristics.redactUrlForLog(url))
            return null
        }

        val executor = webExecutor ?: withContext(Dispatchers.Main) {
            webExecutor ?: GeckoWebExecutor(GeckoRuntimeHolder.get(appContext)).also {
                webExecutor = it
            }
        }

        val reqBuilder = WebRequest.Builder(url)
            .method(method)
            .cacheMode(WebRequest.CACHE_MODE_NO_STORE)

        headers.forEach { (key, value) ->
            reqBuilder.addHeader(key, value)
        }

        if (body != null && body.isNotEmpty()) {
            val directBuffer = ByteBuffer.allocateDirect(body.size)
            directBuffer.put(body)
            directBuffer.flip()
            reqBuilder.body(directBuffer)
        }

        val flags = if (followRedirects) {
            GeckoWebExecutor.FETCH_FLAGS_NONE
        } else {
            GeckoWebExecutor.FETCH_FLAGS_NO_REDIRECTS
        }

        val webResponse: WebResponse = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<WebResponse?> { cont ->
                executor.fetch(reqBuilder.build(), flags).accept(
                    { response ->
                        if (cont.isActive) cont.resume(response)
                    },
                    { error ->
                        Timber.w(error, "GeckoBrowserChallengeHandler.fetchViaGecko failed uri=%s", ChallengeHeuristics.redactUrlForLog(url))
                        if (cont.isActive) cont.resume(null)
                    },
                )
            }
        } ?: return null

        val responseBytes = withContext(Dispatchers.IO) {
            try {
                webResponse.body?.use { it.readBytes() } ?: ByteArray(0)
            } catch (e: Exception) {
                Timber.w(e, "GeckoBrowserChallengeHandler.fetchViaGecko body read failed uri=%s", ChallengeHeuristics.redactUrlForLog(url))
                ByteArray(0)
            }
        }

        return GeckoFetchResponse(
            statusCode = webResponse.statusCode,
            uri = webResponse.uri,
            headers = webResponse.headers,
            body = responseBytes,
        )
    }
}
