package my.noveldokusha.webview

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.filter
import my.noveldokusha.core.LocaleManager
import my.noveldokusha.coreui.AppThemeProvider
import my.noveldokusha.coreui.theme.Theme
import my.noveldokusha.network.GeckoCookieJar
import my.noveldokusha.network.interceptors.CloudflareBypassSignal
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class GeckoBrowserActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context?) {
        val base = newBase ?: return super.attachBaseContext(null)
        super.attachBaseContext(LocaleManager.createAppLocaleContext(base))
    }

    @Inject lateinit var themeProvider: AppThemeProvider
    @Inject lateinit var cookieJar: GeckoCookieJar

    private var targetUrl by mutableStateOf("")
    private var isBypassMode by mutableStateOf(false)
    private var hasNotifiedBypassClose = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readIntent(intent)

        if (targetUrl.isBlank()) {
            Timber.w("GeckoBrowserActivity started without URL; finishing")
            finish()
            return
        }

        setContent {
            val host = targetUrl.toHttpUrlOrNull()?.host ?: Uri.parse(targetUrl).host.orEmpty()

            LaunchedEffect(isBypassMode, host) {
                if (isBypassMode && host.isNotEmpty()) {
                    CloudflareBypassSignal.bypassFinished
                        .filter { it == host }
                        .collect {
                            if (!isFinishing) {
                                hasNotifiedBypassClose = true
                                finish()
                            }
                        }
                }
            }

            Theme(themeProvider = themeProvider) {
                GeckoBrowserScreen(
                    startUrl = targetUrl,
                    cookieJar = cookieJar,
                    isBypassMode = isBypassMode,
                    onChallengeSolved = { cookiesSnapshot ->
                        val hasClearance = targetUrl.toHttpUrlOrNull()?.let { url ->
                            cookieJar.hasCfClearance(url)
                        } ?: cookiesSnapshot.any { it.name == "cf_clearance" }
                        if (hasClearance && host.isNotEmpty()) {
                            CloudflareBypassSignal.markHostVerifiedInBrowser(host)
                        }
                        if (isBypassMode && hasClearance) {
                            Timber.d("GeckoBrowserActivity: cf_clearance solved, closing bypass UI (host=%s)", host)
                            closeWithBypassSignal(host)
                        }
                    },
                    onClose = {
                        if (isBypassMode) {
                            closeWithBypassSignal(host)
                        } else {
                            markVerifiedIfClearancePresent(host)
                            finish()
                        }
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        hasNotifiedBypassClose = false
        readIntent(intent)
    }

    private fun readIntent(intent: Intent) {
        targetUrl = intent.getStringExtra("url") ?: intent.data?.toString().orEmpty()
        isBypassMode = intent.getBooleanExtra("isBypassMode", false)
    }

    private fun closeWithBypassSignal(host: String) {
        if (!hasNotifiedBypassClose) {
            hasNotifiedBypassClose = true
            if (host.isNotEmpty()) {
                CloudflareBypassSignal.notifyBypassFinished(host)
            }
            CloudflareBypassSignal.channel.trySend(Unit)
        }
        if (!isFinishing) {
            finish()
        }
    }

    private fun markVerifiedIfClearancePresent(host: String) {
        if (host.isEmpty()) return
        val httpUrl = targetUrl.toHttpUrlOrNull() ?: return
        if (cookieJar.hasCfClearance(httpUrl)) {
            CloudflareBypassSignal.markHostVerifiedInBrowser(host)
        }
    }

    override fun onDestroy() {
        val host = targetUrl.toHttpUrlOrNull()?.host ?: ""
        if (isBypassMode && !hasNotifiedBypassClose) {
            if (host.isNotEmpty()) {
                CloudflareBypassSignal.notifyBypassFinished(host)
            }
            CloudflareBypassSignal.channel.trySend(Unit)
            hasNotifiedBypassClose = true
        } else if (!isBypassMode && !isChangingConfigurations) {
            markVerifiedIfClearancePresent(host)
        }
        super.onDestroy()
    }
}
