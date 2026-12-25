package my.noveldokusha.webview

import android.annotation.SuppressLint
import android.content.*
import android.net.Uri
import android.os.Bundle
import android.net.http.SslError
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import my.noveldokusha.core.LocaleManager
import my.noveldokusha.coreui.theme.Theme
import my.noveldokusha.coreui.AppThemeProvider
import my.noveldokusha.core.Toasty
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.appPreferences.TranslationSettingsResolver
import my.noveldokusha.coreui.CustomTabsHelper
import my.noveldokusha.network.cloudflare.CloudflareCookieHelper
import my.noveldokusha.network.cloudflare.WebViewProxy
import my.noveldokusha.network.cloudflare.WebViewUserAgentHelper
import my.noveldokusha.network.interceptors.CloudflareBypassSignal
import my.noveldokusha.network.interceptors.PluginUARegistry
import my.noveldokusha.network.interceptors.resolveUserAgent
import my.noveldokusha.text_translator.domain.TranslationManager
import org.json.JSONTokener
import timber.log.Timber
import java.io.Closeable
import java.util.Locale
import javax.inject.Inject

@AndroidEntryPoint
class WebViewActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context?) {
        val base = newBase ?: return super.attachBaseContext(null)
        super.attachBaseContext(LocaleManager.createAppLocaleContext(base))
    }

    @Inject lateinit var toasty: Toasty
    @Inject lateinit var themeProvider: AppThemeProvider
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var translationManager: TranslationManager
    @Inject lateinit var translationSettingsResolver: TranslationSettingsResolver

    private var currentTargetUrl: String = ""
    private var bookUrl: String = ""
    private var isBypassMode: Boolean = false
    private var oldCfClearance: String = ""
    private var requestedUserAgent: String = ""
    private var lastSignaledClearance: String = ""
    private var hasAutoClosed: Boolean = false  // ponytail: dedup guard for auto-close paths
    private var isTranslatedState by mutableStateOf(false)
    private var bypassStatusTextState by mutableStateOf<String?>(null)
    private var proxyHolder: Closeable? = null
    private var isProxyReady: Boolean = false
    private lateinit var webView: WebView
    private lateinit var translateBridge: NovelaTranslateBridge

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readIntentExtras(intent)

        val host = Uri.parse(currentTargetUrl).host ?: ""
        val presetUA = PluginUARegistry.getPresetForHost(host)
            ?.let { PluginUARegistry.resolveUAString(it) }
        val rawUserAgent = requestedUserAgent.takeIf { it.isNotBlank() }
            ?: presetUA
            ?: resolveUserAgent(appPreferences, this@WebViewActivity)
        webView = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                if (isBypassMode) {
                    allowContentAccess = false
                } else {
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(true)
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }
                // Normalizes UA, aligns UserAgentMetadata, and enables useWideViewPort /
                // loadWithOverviewMode ONLY in desktop mode (disabled in mobile mode).
                WebViewUserAgentHelper.applyToWebView(this, rawUserAgent, isBypassMode = isBypassMode)
                setAllowFileAccess(false)
            }
        }

        // CookieManager.setAcceptCookie is process-wide: keep enabled globally and never
        // toggle it off per tab/mode so challenge cookies always persist across requests.
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        if (!isBypassMode) {
            translateBridge = NovelaTranslateBridge(
                webView,
                translationManager,
                lifecycleScope,
                onError = { toasty.show("Translation failed") }
            )
            webView.addJavascriptInterface(translateBridge, "NovelaTranslate")

            webView.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: android.os.Message?
                ): Boolean {
                    val targetUrl = view?.hitTestResult?.extra
                    if (!targetUrl.isNullOrBlank() && (targetUrl.startsWith("http://") || targetUrl.startsWith("https://"))) {
                        view.loadUrl(targetUrl)
                        return true
                    }
                    val newWebView = WebView(this@WebViewActivity)
                    newWebView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                            val url = req?.url?.toString()
                            if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
                                webView.loadUrl(url)
                            }
                            newWebView.destroy()
                            return true
                        }
                    }
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    transport.webView = newWebView
                    resultMsg.sendToTarget()
                    return true
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (isBypassMode) {
                    bypassStatusTextState = "Loading verification page..."
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                val errorUrl = error?.url
                Timber.e("SSL error: ${error?.primaryError} url=$errorUrl, cancelling request")
                handler?.cancel()
                val mainHost = try { Uri.parse(view?.url ?: currentTargetUrl).host } catch (_: Exception) { null }
                val errorHost = try { errorUrl?.let { Uri.parse(it).host } } catch (_: Exception) { null }
                val isMainOrChallengeHost = errorHost == null || mainHost == null ||
                    errorHost.equals(mainHost, ignoreCase = true) ||
                    errorHost.endsWith(".$mainHost", ignoreCase = true) ||
                    isChallengePlatformUrl(errorUrl)
                if (isMainOrChallengeHost) {
                    toasty.show("Secure connection failed")
                    abortBypassIfFatal(
                        url = errorUrl,
                        isMainFrame = true,
                        errorCode = WebViewClient.ERROR_FAILED_SSL_HANDSHAKE
                    )
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                val scheme = request.url.scheme?.lowercase()
                return when {
                    scheme == "http" || scheme == "https" -> false
                    // Cloudflare Turnstile рендерит свой iframe как about:blank /
                    // about:srcdoc — эти URL обязательны для мобильного обхода.
                    scheme == "about" && (
                        url.startsWith("about:blank", ignoreCase = true) ||
                            url.startsWith("about:srcdoc", ignoreCase = true)
                        ) -> false
                    else -> {
                        Timber.d("Ignoring unsupported scheme: $url")
                        true
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Flush cookies immediately after every page load (especially challenges)
                // so cf_clearance and session cookies persist across requests and restarts.
                CookieManager.getInstance().flush()
                val isChallenge = isChallengePage(view, url)
                // Инъекция JS-обвязки перевода только вне bypass-режима, на http(s)-документы,
                // и не на страницах Cloudflare-челленджа (иначе модификация DOM ломает Turnstile).
                if (!isBypassMode && !isChallenge && url != null &&
                    (url.startsWith("http://") || url.startsWith("https://"))
                ) {
                    webView.evaluateJavascript(PAGE_TRANSLATOR_JS, null)
                    isTranslatedState = false
                    translateBridge.setActive(false)
                }
                // ponytail: auto-close on cf_clearance in bypass mode — server-set cookies
                // are already in CookieManager by onPageFinished; Turnstile JS cookies
                // are caught by the polling fallback below.
                if (isBypassMode) {
                    val activeUrl = url ?: currentTargetUrl
                    val cookies = CloudflareCookieHelper.getNormalizedCookieHeader(activeUrl)
                    bypassStatusTextState = if (CloudflareCookieHelper.hasCfClearance(cookies)) {
                        "Verifying clearance..."
                    } else {
                        "Waiting for Cloudflare verification..."
                    }
                    if (!isChallenge && CloudflareCookieHelper.hasCfClearance(cookies)) {
                        captureSolvedHtmlAndSignal(activeUrl)
                    } else {
                        autoCloseOnClearance()
                    }
                }
                // Извлечение localStorage для плагинов (Bearer Token и т.д.)
                if (!isBypassMode && !isChallenge && url != null) {
                    extractLocalStorage(url)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                Timber.w("HTTP error ${errorResponse?.statusCode} for ${request?.url} isForMainFrame=${request?.isForMainFrame}")
                // HTTP 403/401 on Cloudflare challenge endpoints is expected before Turnstile completes;
                // never abort bypass on HTTP status codes.
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                Timber.e("Network error: code=${error?.errorCode}, desc=${error?.description}, url=${request?.url}")
                if (isBypassMode && request?.isForMainFrame == true) {
                    bypassStatusTextState = "Connection error — tap Reload or Close"
                }
                abortBypassIfFatal(
                    url = request?.url?.toString(),
                    isMainFrame = request?.isForMainFrame == true,
                    errorCode = error?.errorCode
                )
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                Timber.e("WebView renderer gone: url=${view?.url} crashed=${detail?.didCrash()}")
                if (isBypassMode) {
                    val host = Uri.parse(currentTargetUrl).host
                    if (!host.isNullOrBlank()) CloudflareBypassSignal.abort(host)
                }
                if (!isFinishing) {
                    hasAutoClosed = true
                    finish()
                }
                return true
            }
        }

        setContent {
            val isReady by remember { mutableStateOf(isBypassMode) }
            var currentUrl by remember { mutableStateOf(currentTargetUrl) }

            // Резолв target: сначала по bookUrl (если передан), затем по URL WebView.
            // scraper.getCompatibleSource ищет sourceId по baseUrl плагина.
            val resolvedTarget = remember(bookUrl, currentTargetUrl) {
                val fromBook = translationSettingsResolver.translationTargetForBook(bookUrl)
                if (fromBook.isNotBlank()) fromBook
                else {
                    val sourceId = translationSettingsResolver.resolveSourceId(currentTargetUrl)
                    if (sourceId != null) translationSettingsResolver.translationTargetForBook("", sourceId)
                    else ""
                }
            }
            val translationEnabled = !isBypassMode && resolvedTarget.isNotBlank()

            // ponytail: fallback — close on interceptor's terminal signal (success/give-up/timeout).
            // This catches cases where autoCloseOnClearance didn't fire (e.g., signal arrived
            // before cf_clearance was set, or oldCfClearance comparison was stale).
            LaunchedEffect(Unit) {
                if (isBypassMode) {
                    val host = Uri.parse(currentTargetUrl).host ?: ""
                    CloudflareBypassSignal.bypassFinished
                        .filter { it == host }
                        .collect {
                            if (!isFinishing && !hasAutoClosed) {
                                CookieManager.getInstance().flush()
                                hasAutoClosed = true
                                finish()
                            }
                        }
                }
            }

            // ponytail: polling fallback for Turnstile JS cookies (set AFTER onPageFinished)
            // + localStorage extraction (catches async-written tokens)
            // + update currentUrl for toolbar display
            LaunchedEffect(Unit) {
                var localStorageTick = 0
                while (true) {
                    // In bypass mode, auto-close on new clearance (catches JS-set cookies)
                    if (isBypassMode) autoCloseOnClearance()
                    // Re-extract localStorage every 3s to catch async-written tokens
                    if (!isBypassMode) {
                        localStorageTick++
                        if (localStorageTick >= 6) {
                            localStorageTick = 0
                            webView.url?.let { extractLocalStorage(it) }
                        }
                    }
                    webView.url?.let { if (it != currentUrl) currentUrl = it }
                    delay(500)
                }
            }

            // Системная back-кнопка/жест в bypass-режиме: будим интерцептор сразу,
            // не дожидаясь MANUAL_TIMEOUT. В обычном режиме выключен — поведение прежнее.
            BackHandler(enabled = isBypassMode) {
                closeBypassOnUserDismiss()
            }

            Theme(themeProvider = themeProvider) {
                if (isBypassMode && bypassStatusTextState == null) {
                    bypassStatusTextState = "Loading verification page..."
                }
                WebViewScreen(
                    toolbarTitle = currentUrl,
                    isReady = isReady,
                    bypassStatusText = if (isBypassMode) bypassStatusTextState else null,
                    webViewFactory = { webView },
                    onNavigateToUrl = { url -> webView.loadUrl(url) },
                    onBackClicked = {
                        if (isBypassMode) closeBypassOnUserDismiss()
                        else if (!isFinishing) {
                            // Без flush куки сессии (логин) остаются только в памяти
                            // WebView и теряются при убийстве процесса системой.
                            CookieManager.getInstance().flush()
                            notifyManualSolveIfCleared()
                            finish()
                        }
                    },
                    onDoneClicked = {
                        if (!isFinishing) {
                            CookieManager.getInstance().flush()
                            val host = Uri.parse(currentTargetUrl).host ?: ""
                            CloudflareBypassSignal.markDone(host)
                            hasAutoClosed = true
                            finish()
                        }
                    },
                    onReloadClicked = { webView.reload() },
                    onClearCookiesClicked = { hardResetSession() },
                    onCopyUrlClicked = { copyToClipboard(webView.url ?: currentUrl) },
                    onOpenInCustomTabClicked = {
                        val target = (webView.url ?: currentUrl).trim()
                        if (!CustomTabsHelper.openUrl(this@WebViewActivity, target)) {
                            toasty.show("Unable to open browser")
                        }
                    },
                    translationEnabled = translationEnabled,
                    isTranslated = isTranslatedState,
                    onTranslateClicked = {
                        if (isTranslatedState) {
                            // Закрываем гейт моста до restore(): отказ летящего батча
                            // (устаревшей генерации) не должен показывать toast.
                            translateBridge.setActive(false)
                            webView.evaluateJavascript("window.__novelaPageTranslator.restore()", null)
                        } else {
                            // Целевой язык через каскад: per-novel → per-plugin → global → fallback
                            val target = TargetLanguageResolver.resolve(
                                resolvedTarget,
                                Locale.getDefault().language
                            )
                            // Микроокно (мс) между setActive(true) и исполнением start() в JS:
                            // гейт уже открыт, но перевод ещё не начался — вызов translateAsync
                            // в этом окне пропустится (ограничение проектирования, см. NovelaTranslateBridge).
                            translateBridge.setActive(true)
                            webView.evaluateJavascript("window.__novelaPageTranslator.start('$target')", null)
                        }
                        isTranslatedState = !isTranslatedState
                    }
                )
            }
        }

        // Route WebView HTTPS through WebViewProxy so IP family matches OkHttp and QUIC is avoided
        proxyHolder = WebViewProxy.acquire {
            isProxyReady = true
            if (!isFinishing && currentTargetUrl.isNotBlank()) {
                webView.loadUrl(currentTargetUrl)
            }
        }
    }

    override fun onDestroy() {
        proxyHolder?.close()
        proxyHolder = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readIntentExtras(intent)
        val url = intent.data?.toString()
            ?: intent.getStringExtra("url")
            ?: return
        Timber.d("onNewIntent: loading $url")
        currentTargetUrl = url
        if (isProxyReady) {
            webView.loadUrl(url)
        }
    }

    private fun readIntentExtras(intent: Intent) {
        currentTargetUrl = intent.getStringExtra("url") ?: intent.data?.toString().orEmpty()
        bookUrl = intent.getStringExtra("bookUrl").orEmpty()
        isBypassMode = intent.getBooleanExtra("isBypassMode", false)
        oldCfClearance = intent.getStringExtra("oldCfClearance") ?: ""
        requestedUserAgent = intent.getStringExtra("userAgent") ?: ""
    }

    private fun hardResetSession() {
        CookieManager.getInstance().removeAllCookies {
            webView.clearCache(true)
            WebStorage.getInstance().deleteAllData()
            webView.loadUrl(currentTargetUrl)
            toasty.show("Session cleared")
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("URL", text)
        clipboard.setPrimaryClip(clip)
        toasty.show("Link copied")
    }

    // ponytail: extract cf_clearance value from cookie string, return empty if absent
    private fun extractCfClearance(cookies: String): String =
        CloudflareCookieHelper.extractCfClearance(cookies)

    // Notify the interceptor when a new clearance appears or page loads, but do NOT
    // close WebViewActivity here — wait for probeIsClear() to confirm and emit bypassFinished
    // (mirrors MiruTime's CfChallengeActivity + CfChallengeCoordinator).
    private fun autoCloseOnClearance() {
        if (isFinishing || hasAutoClosed || !isBypassMode) return
        val activeUrl = webView.url?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: currentTargetUrl
        val normalized = CloudflareCookieHelper.normalizeAndStoreCookies(activeUrl)
        val newCf = extractCfClearance(normalized)
        if (newCf.isNotEmpty() && newCf != oldCfClearance && newCf != lastSignaledClearance) {
            lastSignaledClearance = newCf
            bypassStatusTextState = "Verifying clearance..."
            val host = Uri.parse(activeUrl).host ?: Uri.parse(currentTargetUrl).host ?: ""
            Timber.d("CF: new cf_clearance observed in bypass WebView, waking probe (host=$host)")
            CloudflareBypassSignal.channel.trySend(Unit)
        }
    }

    private fun captureSolvedHtmlAndSignal(activeUrl: String) {
        if (isFinishing || hasAutoClosed || !isBypassMode) return
        CloudflareCookieHelper.normalizeAndStoreCookies(activeUrl)
        val script = """
            (function(){
                var ct = (document.contentType || 'text/html').toLowerCase();
                return (ct.indexOf('json') !== -1 || ct === 'text/plain')
                    ? (document.body ? document.body.innerText : '')
                    : (document.documentElement ? document.documentElement.outerHTML : '');
            })();
        """.trimIndent()
        webView.evaluateJavascript(script) { raw ->
            val content = runCatching {
                if (raw.isNullOrBlank() || raw == "null") null
                else JSONTokener(raw).nextValue() as? String
            }.getOrNull()
            if (!content.isNullOrBlank() && !isChallengeHtml(content)) {
                CloudflareBypassSignal.storeSolvedHtml(activeUrl, content)
                if (currentTargetUrl.isNotBlank() && currentTargetUrl != activeUrl) {
                    CloudflareBypassSignal.storeSolvedHtml(currentTargetUrl, content)
                }
            }
            autoCloseOnClearance()
            CloudflareBypassSignal.channel.trySend(Unit)
        }
    }

    private fun isChallengePage(view: WebView?, url: String?): Boolean {
        if (isChallengePlatformUrl(url)) return true
        if (url != null && (url.contains("/cdn-cgi/", ignoreCase = true) ||
                url.contains("__cf_chl_", ignoreCase = true))
        ) {
            return true
        }
        val title = view?.title.orEmpty()
        return title.contains("Just a moment", ignoreCase = true) ||
            title.contains("Attention Required", ignoreCase = true)
    }

    private fun isChallengeHtml(html: String): Boolean {
        return html.contains("cf-challenge", ignoreCase = true) ||
            html.contains("/cdn-cgi/challenge-platform/", ignoreCase = true) ||
            html.contains("cf-browser-verification", ignoreCase = true) ||
            html.contains("Attention Required! | Cloudflare", ignoreCase = true)
    }

    private fun notifyManualSolveIfCleared() {
        val activeUrl = webView.url?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: currentTargetUrl
        val host = Uri.parse(activeUrl).host ?: Uri.parse(currentTargetUrl).host ?: return
        val normalized = CloudflareCookieHelper.normalizeAndStoreCookies(activeUrl)
        if (CloudflareCookieHelper.hasCfClearance(normalized)) {
            CloudflareBypassSignal.requestCooldownReset(host)
        }
    }

    // Пользователь закрыл обход, не решив челлендж: будим интерцептор сразу,
    // не дожидаясь MANUAL_TIMEOUT (35с) в CloudFareVerificationInterceptor.
    private fun closeBypassOnUserDismiss() {
        if (isFinishing || hasAutoClosed) return
        val host = Uri.parse(currentTargetUrl).host ?: ""
        CookieManager.getInstance().flush()
        CloudflareBypassSignal.notifyBypassFinished(host)
        CloudflareBypassSignal.dismiss(host)
        hasAutoClosed = true
        finish()
    }

    // Неустранимые сетевые ошибки главного фрейма: перезагрузка не поможет.
    private companion object {
        val FATAL_MAIN_FRAME_ERROR_CODES = setOf(
            WebViewClient.ERROR_HOST_LOOKUP,
            WebViewClient.ERROR_CONNECT,
            WebViewClient.ERROR_TIMEOUT,
            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE,
        )
    }

    private fun isChallengePlatformUrl(url: String?): Boolean {
        val u = url ?: return false
        return u.contains("challenge-platform", ignoreCase = true) ||
            u.contains("challenges.cloudflare.com", ignoreCase = true)
    }

    // В bypass-режиме фатальная ошибка главного фрейма означает, что обход заведомо
    // не решается: аварийно закрываем WebView и фейлим запрос без ожидания таймаута.
    // Ошибки на сабресурсах challenge-platform (DNS, 401/403) — штатная часть Turnstile:
    // они игнорируются, иначе капча закрывалась бы до появления.
    private fun abortBypassIfFatal(url: String?, isMainFrame: Boolean, errorCode: Int?) {
        if (!isBypassMode || isFinishing) return
        val fatal = isMainFrame && (
            isChallengePlatformUrl(url) || errorCode in FATAL_MAIN_FRAME_ERROR_CODES
        )
        if (!fatal) return
        val host = Uri.parse(currentTargetUrl).host ?: return
        Timber.e("CF: Fatal challenge error, aborting bypass for $host (url=$url, code=$errorCode)")
        hasAutoClosed = true
        CloudflareBypassSignal.abort(host)
        finish()
    }

    private fun extractLocalStorage(url: String) {
        val host = try { Uri.parse(url).host } catch (_: Exception) { null } ?: return
        val script = """(function(){var r={};for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);r[k]=localStorage.getItem(k);}return JSON.stringify(r);})()"""
        webView.evaluateJavascript(script) { value ->
            if (value.isNullOrBlank() || value == "null") return@evaluateJavascript
            val json = JSONTokener(value).nextValue() as String
            if (json.isBlank() || json == "{}") return@evaluateJavascript
            val prefs = getSharedPreferences("lua_localStorage", Context.MODE_PRIVATE)
            prefs.edit().putString(host, json).apply()
            Timber.d("localStorage saved: host=$host, keys=${json.length} chars")
        }
    }

    override fun onPause() {
        // Каждый уход в фон может быть последним перед убийством процесса:
        // сбрасываем куки на диск, иначе залогиненная сессия теряется.
        if (::webView.isInitialized) {
            CookieManager.getInstance().flush()
            if (!isBypassMode) notifyManualSolveIfCleared()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }
}
