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
import androidx.lifecycle.Lifecycle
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
import my.noveldokusha.network.interceptors.ChallengeUrlPolicy
import my.noveldokusha.network.interceptors.ClearanceSnapshot
import my.noveldokusha.network.interceptors.CloudflareBypassSignal
import my.noveldokusha.network.interceptors.PluginUARegistry
import my.noveldokusha.network.interceptors.WebViewSolveProxyManager
import my.noveldokusha.network.interceptors.resolveUserAgent
import my.noveldokusha.network.interceptors.sanitizeUserAgent
import my.noveldokusha.text_translator.domain.TranslationManager
import org.json.JSONTokener
import timber.log.Timber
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
    private var intentUserAgent: String? = null
    private var hasAutoClosed: Boolean = false  // ponytail: dedup guard for auto-close paths
    private var proxyFallbackRetried: Boolean = false
    private lateinit var webView: WebView
    private var translateBridge: NovelaTranslateBridge? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readIntentExtras(intent)

        val host = Uri.parse(currentTargetUrl).host ?: ""
        val presetUA = PluginUARegistry.getPresetForHost(host)
            ?.let { PluginUARegistry.resolveUAString(it) }
            ?.let(::sanitizeUserAgent)
        webView = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                userAgentString = intentUserAgent ?: presetUA ?: resolveUserAgent(appPreferences, this@WebViewActivity)
                allowFileAccess = false
                allowContentAccess = false
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
        }

        // Cloudflare commonly relies on cookies set during challenge flows, so we must
        // explicitly accept them in this WebView instance.
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        setContent {
            var isReady by remember { mutableStateOf(isBypassMode) }
            var currentUrl by remember { mutableStateOf(currentTargetUrl) }
            var isTranslated by remember { mutableStateOf(false) }
            var loadProgress by remember { mutableIntStateOf(0) }
            var canGoBack by remember { mutableStateOf(false) }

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

            webView.webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    loadProgress = newProgress
                }
            }

            webView.webViewClient = object : WebViewClient() {

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    // Explicit short-circuit: never let subresource/AdBlock filters touch bypass flows,
                    // main-frame navigations, or Cloudflare / Turnstile / DDoS-Guard /cdn-cgi/ URLs.
                    if (isBypassMode || ChallengeUrlPolicy.shouldBypassAdBlock(request)) {
                        return null
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                // ✅ ИСПРАВЛЕНИЕ: обработка SSL-ошибок (handshake failed, net_error -100)
                // Без этого WebView молча отменяет запрос при любой проблеме с сертификатом,
                // что особенно актуально при обходе Cloudflare.
                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?
                ) {
                    Timber.e("SSL error: ${error?.primaryError}, cancelling request")
                    handler?.cancel()
                    toasty.show("Secure connection failed")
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

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    canGoBack = view?.canGoBack() == true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    canGoBack = view?.canGoBack() == true
                    // Инъекция JS-обвязки перевода только вне bypass-режима и только на http(s)-документы.
                    if (!isBypassMode && url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                        webView.evaluateJavascript(PAGE_TRANSLATOR_JS, null)
                        isTranslated = false
                        translateBridge?.setActive(false)
                    }
                    // ponytail: auto-close on cf_clearance in bypass mode — server-set cookies
                    // are already in CookieManager by onPageFinished; Turnstile JS cookies
                    // are caught by the polling fallback below.
                    if (isBypassMode) autoCloseOnClearance()
                    // Извлечение localStorage для плагинов (Bearer Token и т.д.)
                    if (!isBypassMode && url != null) {
                        extractLocalStorage(url)
                    }
                }

                // ✅ ИСПРАВЛЕНИЕ: логируем HTTP ошибки для диагностики
                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    // isForMainFrame различает навигацию от subresource/fetch.
                    Timber.w("HTTP error ${errorResponse?.statusCode} for ${request?.url} isForMainFrame=${request?.isForMainFrame}")
                    abortBypassIfFatal(
                        url = request?.url?.toString(),
                        isMainFrame = request?.isForMainFrame == true,
                        errorCode = null
                    )
                }

                // ✅ ИСПРАВЛЕНИЕ: логируем сетевые ошибки для диагностики
                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    Timber.e("Network error: code=${error?.errorCode}, desc=${error?.description}, url=${request?.url}")
                    val isProxyError = request?.isForMainFrame == true && (
                        error?.errorCode == ERROR_PROXY_AUTHENTICATION ||
                            error?.description?.toString()?.contains("ERR_PROXY_CONNECTION_FAILED", ignoreCase = true) == true
                        )
                    if (isProxyError && WebViewSolveProxyManager.default.isProxyActive() && !proxyFallbackRetried) {
                        proxyFallbackRetried = true
                        Timber.e("CF Proxy: WebViewActivity clearing failed proxy override and reloading directly")
                        WebViewSolveProxyManager.default.clearActiveProxyOnError()
                        view?.post { view.loadUrl(request?.url?.toString() ?: currentTargetUrl) }
                        return
                    }
                    abortBypassIfFatal(
                        url = request?.url?.toString(),
                        isMainFrame = request?.isForMainFrame == true,
                        errorCode = error?.errorCode
                    )
                }
            }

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
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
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
                        webView.url?.let { currentUrl = it }
                        canGoBack = webView.canGoBack()
                    }
                    delay(500)
                }
            }

            // Системная back-кнопка/жест в bypass-режиме: будим интерцептор сразу,
            // не дожидаясь MANUAL_TIMEOUT. В обычном режиме поддерживаем webView.goBack().
            BackHandler(enabled = isBypassMode) {
                closeBypassOnUserDismiss()
            }
            BackHandler(enabled = !isBypassMode && canGoBack) {
                webView.goBack()
            }

            Theme(themeProvider = themeProvider) {
                WebViewScreen(
                    toolbarTitle = currentUrl,
                    isReady = isReady,
                    webViewFactory = { webView },
                    onNavigateToUrl = { url -> webView.loadUrl(url) },
                    onBackClicked = {
                        if (isBypassMode) closeBypassOnUserDismiss()
                        else if (!isFinishing) {
                            // Без flush куки сессии (логин) остаются только в памяти
                            // WebView и теряются при убийстве процесса системой.
                            CookieManager.getInstance().flush()
                            finish()
                        }
                    },
                    onDoneClicked = {
                        if (!isFinishing) {
                            CookieManager.getInstance().flush()
                            CloudflareBypassSignal.channel.trySend(Unit)
                            hasAutoClosed = true
                            finish()
                        }
                    },
                    onReloadClicked = { webView.reload() },
                    onClearCookiesClicked = { hardResetSession() },
                    onCopyUrlClicked = { copyToClipboard(webView.url ?: currentUrl) },
                    loadProgress = loadProgress,
                    translationEnabled = translationEnabled,
                    isTranslated = isTranslated,
                    onTranslateClicked = {
                        if (isTranslated) {
                            // Закрываем гейт моста до restore(): отказ летящего батча
                            // (устаревшей генерации) не должен показывать toast.
                            translateBridge?.setActive(false)
                            webView.evaluateJavascript("window.__novelaPageTranslator.restore()", null)
                        } else {
                            // Целевой язык через каскад: per-novel → per-plugin → global → fallback
                            val target = TargetLanguageResolver.resolve(
                                resolvedTarget,
                                Locale.getDefault().language
                            )
                            translateBridge?.setActive(true)
                            webView.evaluateJavascript("window.__novelaPageTranslator.start('$target')", null)
                        }
                        isTranslated = !isTranslated
                    }
                )
            }
        }

        // Мост JS→Kotlin→JS подключаем только вне bypass-режима.
        if (!isBypassMode) {
            translateBridge = NovelaTranslateBridge(
                webView,
                translationManager,
                lifecycleScope,
                onError = { toasty.show("Translation failed") }
            ).also { bridge ->
                webView.addJavascriptInterface(bridge, "NovelaTranslate")
            }
        }
        webView.loadUrl(currentTargetUrl)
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
        intentUserAgent?.let { ua -> webView.settings.userAgentString = ua }
        webView.loadUrl(url)
    }

    private fun readIntentExtras(intent: Intent) {
        currentTargetUrl = intent.getStringExtra("url") ?: intent.data?.toString().orEmpty()
        bookUrl = intent.getStringExtra("bookUrl").orEmpty()
        isBypassMode = intent.getBooleanExtra("isBypassMode", false)
        oldCfClearance = intent.getStringExtra("oldCfClearance") ?: ""
        intentUserAgent = sanitizeUserAgent(intent.getStringExtra("userAgent"))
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

    // ponytail: safe auto-close — correct order (flush → signal → finish), dedup, guard
    private fun autoCloseOnClearance() {
        if (isFinishing || hasAutoClosed || !isBypassMode) return
        val cookies = CookieManager.getInstance().getCookie(currentTargetUrl) ?: ""
        if (ClearanceSnapshot.detectChangedClearance(cookies, oldCfClearance) == null) return
        hasAutoClosed = true
        val host = Uri.parse(currentTargetUrl).host ?: ""
        Timber.d("CF: cf_clearance detected in bypass WebView, auto-closing (host=$host)")
        CookieManager.getInstance().flush()
        CloudflareBypassSignal.notifyBypassFinished(host)
        CloudflareBypassSignal.channel.trySend(Unit)
        finish()
    }

    // Пользователь закрыл обход, не решив челлендж: будим интерцептор сразу,
    // не дожидаясь MANUAL_TIMEOUT (35с) в CloudFareVerificationInterceptor.
    private fun closeBypassOnUserDismiss() {
        if (isFinishing || hasAutoClosed) return
        val host = Uri.parse(currentTargetUrl).host ?: ""
        CookieManager.getInstance().flush()
        CloudflareBypassSignal.notifyBypassFinished(host)
        CloudflareBypassSignal.channel.trySend(Unit)
        hasAutoClosed = true
        finish()
    }

    // Неустранимые сетевые ошибки главного фрейма: перезагрузка не поможет.
    private companion object {
        val FATAL_MAIN_FRAME_ERROR_CODES = setOf(
            WebViewClient.ERROR_HOST_LOOKUP,
            WebViewClient.ERROR_CONNECT,
            WebViewClient.ERROR_TIMEOUT,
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

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) webView.onResume()
    }

    override fun onPause() {
        // Каждый уход в фон может быть последним перед убийством процесса:
        // сбрасываем куки на диск, иначе залогиненная сессия теряется.
        if (::webView.isInitialized) {
            webView.onPause()
            CookieManager.getInstance().flush()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.webChromeClient = null
            webView.webViewClient = WebViewClient()
            webView.removeAllViews()
            webView.destroy()
        }
        super.onDestroy()
    }
}
