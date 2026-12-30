package my.noveldokusha.webview

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import my.noveldokusha.network.BrowserChallengeHandler
import my.noveldokusha.network.GeckoCookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebRequestError
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GeckoBrowserChallengeHandler @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val cookieJar: GeckoCookieJar,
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
        val httpUrl = url.toHttpUrlOrNull() ?: return false
        val userAgent = defaultUserAgent()

        var session: GeckoSession? = null
        @Volatile var currentUrl = url

        return try {
            withContext(Dispatchers.Main) {
                val runtime = GeckoRuntimeHolder.get(appContext)
                GeckoCookieBridge.install(runtime, cookieJar)

                val settings = GeckoSessionSettings.Builder()
                    .usePrivateMode(false)
                    .allowJavascript(true)
                    .build()

                session = GeckoSession(settings).apply {
                    navigationDelegate = object : GeckoSession.NavigationDelegate {
                        override fun onLocationChange(
                            session: GeckoSession,
                            url: String?,
                            perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
                            hasUserGesture: Boolean,
                        ) {
                            if (!url.isNullOrBlank()) currentUrl = url
                        }

                        override fun onLoadError(
                            session: GeckoSession,
                            uri: String?,
                            error: WebRequestError,
                        ): org.mozilla.geckoview.GeckoResult<String>? {
                            Timber.e("CF GeckoSession auto load error: uri=%s msg=%s", uri, error.message)
                            return null
                        }
                    }
                    progressDelegate = object : GeckoSession.ProgressDelegate {
                        override fun onPageStart(session: GeckoSession, url: String) {
                            currentUrl = url
                        }
                    }
                    open(runtime)
                    loadUri(url)
                }
            }

            withTimeoutOrNull(timeoutMs) {
                while (true) {
                    delay(500)
                    val observedUrl = currentUrl
                    if (isIpBlockedUrl(observedUrl)) {
                        Timber.d("CF: IP blocked (%s), aborting auto GeckoView attempt", observedUrl)
                        return@withTimeoutOrNull false
                    }
                    if (cookieJar.hasCfClearance(httpUrl)) {
                        val cookieHeader = cookieJar.formatCookieHeader(httpUrl)
                        if (probeIsClear(url, cookieHeader, userAgent)) {
                            Timber.d("CF: Auto GeckoView bypass confirmed for %s", httpUrl.host)
                            return@withTimeoutOrNull true
                        }
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                false
            } ?: false
        } finally {
            withContext(Dispatchers.Main + NonCancellable) {
                session?.let {
                    if (it.isOpen) {
                        it.stop()
                        it.close()
                    }
                }
            }
        }
    }

    override fun launchManualChallenge(url: String) {
        val intent = Intent(appContext, GeckoBrowserActivity::class.java).apply {
            putExtra("url", url)
            putExtra("isBypassMode", true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        appContext.startActivity(intent)
    }

    override fun clearHostStorage(url: String) {
        val host = url.toHttpUrlOrNull()?.host
        cookieJar.clear()
        Handler(Looper.getMainLooper()).post {
            val runtime = GeckoRuntimeHolder.get(appContext)
            val flags = StorageController.ClearFlags.COOKIES or StorageController.ClearFlags.NETWORK_CACHE
            if (!host.isNullOrBlank()) {
                runtime.storageController.clearDataFromHost(host, flags)
            } else {
                runtime.storageController.clearData(flags)
            }
        }
    }
}
