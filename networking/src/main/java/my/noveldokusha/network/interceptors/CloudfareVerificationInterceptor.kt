package my.noveldokusha.network.interceptors

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.selects.select
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.domain.CloudfareVerificationBypassFailedException
import my.noveldokusha.core.domain.WebViewCookieManagerInitializationFailedException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import timber.log.Timber
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.withLock
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds

private val ERROR_CODES = listOf(HttpsURLConnection.HTTP_FORBIDDEN, HttpsURLConnection.HTTP_UNAVAILABLE, 429)
private const val TAG = "CloudflareInterceptor"
private const val MAX_MANUAL_ATTEMPTS = 1
private const val COOLDOWN_MS = 120_000L
// Кросс-вызовый cooldown после терминального отказа обхода: без него каждый
// независимый запрос (обновление библиотеки на 10 новелл) открывал бы свой
// WebView. Пока cooldown активен — запросы падают быстро, без popup.
private const val TERMINAL_COOLDOWN_MS = 60_000L
private const val AUTO_POLL_INTERVAL_MS = 500L
private const val MANUAL_POLL_INTERVAL_MS = 1_500L
private const val RESOLVED_DOMAIN_TTL_MS = 15 * 60_000L
private val AUTO_TIMEOUT = 20.seconds
private val MANUAL_TIMEOUT = 35.seconds

private val CLOUDFLARE_WHITELIST = listOf(
    "github.com",
    "raw.githubusercontent.com",
    // Картинки, загружаемые через weserv-прокси: если исходный CDN отвечает
    // челленджем 403/503/429, прокси пробрасывает тело ответа как есть.
    // WebView-обход здесь бессмысленен (cf_clearance выпекается не для
    // images.weserv.nl), а flow «челлендж → WebView → cooldown» вешал бы
    // загрузку картинок на 35с таймаут и 120с кулдаун хоста.
    "images.weserv.nl",
    "wsrv.nl",
)

data class CfDomainOptions(
    val whitelist: Boolean = false,
    val ignoreMarkers: Set<String> = emptySet(),
    /** Кастомные маркеры, триггерящие обход для нестандартных WAF (не Cloudflare). */
    val triggerMarkers: Set<String> = emptySet()
)

object LuaCfOptionsRegistry {
    private val options = ConcurrentHashMap<String, CfDomainOptions>()
    private val sourceOptions = ConcurrentHashMap<String, Pair<String, CfDomainOptions>>()

    private fun normalizeDomain(domain: String): String =
        domain.removePrefix("https://").removePrefix("http://")
            .removePrefix("www.").trimEnd('/')

    fun register(domain: String, cfOptions: CfDomainOptions, sourceId: String? = null) {
        val key = normalizeDomain(domain)
        options[key] = cfOptions
        if (sourceId != null) {
            sourceOptions[sourceId] = key to cfOptions
        }
        Timber.d("CF options registered for $key: $cfOptions")
    }

    fun getForHost(host: String): CfDomainOptions? {
        val key = host.removePrefix("www.")
        return options[key]
    }

    fun unregisterSource(sourceId: String) {
        val removed = sourceOptions.remove(sourceId) ?: return
        val domain = removed.first
        val fallback = sourceOptions.values.firstOrNull { it.first == domain }?.second
        if (fallback != null) {
            options[domain] = fallback
        } else {
            options.remove(domain)
        }
    }

    fun retainOnlySources(activeSourceIds: Set<String>) {
        sourceOptions.keys.toList().forEach { id ->
            if (id !in activeSourceIds) unregisterSource(id)
        }
    }

    fun clear(domain: String) {
        val key = normalizeDomain(domain)
        options.remove(key)
        sourceOptions.entries.removeAll { it.value.first == key }
    }

    fun clearAll() {
        options.clear()
        sourceOptions.clear()
    }
}

object CloudflareBypassSignal {
    val channel = Channel<Unit>(Channel.CONFLATED)

    // Хосты, где WebView-обход аварийно прерван фатальной ошибкой челленджа.
    // Интерцептор извлекает запись (remove) после мануального флоу и фейлит запрос
    // без бесполезного finalRetry.
    private val abortedHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun abort(host: String) {
        abortedHosts.add(host)
        channel.trySend(Unit)
    }

    fun clearAbort(host: String) {
        abortedHosts.remove(host)
    }

    // Извлекает запись об abort: true — хост был аварийно прерван.
    fun consumeAbort(host: String): Boolean = abortedHosts.remove(host)

    private val _bypassCompleted = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val bypassCompleted: SharedFlow<String> = _bypassCompleted

    fun notifyBypassCompleted(host: String) {
        _bypassCompleted.tryEmit(host)
    }

    // Эмитится на любом терминальном исходе попытки обхода (успех, give-up, таймаут)
    // и служит только для авто-закрытия WebViewActivity. replay=0 специально:
    // реплей-кэш отравил бы будущую сессию обхода того же хоста устаревшей эмиссией,
    // а Activity в мануальном флоу всегда подписана раньше терминального события.
    private val _bypassFinished = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val bypassFinished: SharedFlow<String> = _bypassFinished

    fun notifyBypassFinished(host: String) {
        _bypassFinished.tryEmit(host)
    }
}

internal class CloudFareVerificationInterceptor(
    @ApplicationContext private val appContext: Context,
    private val appPreferences: AppPreferences,
    private val connectionPool: ConnectionPool,
    private val dns: Dns = Dns.SYSTEM,
    private val dispatcher: Dispatcher? = null,
    private val proxyManager: WebViewSolveProxyManager = WebViewSolveProxyManager.default,
    private val autoTimeoutMs: Long = AUTO_TIMEOUT.inWholeMilliseconds,
    private val manualTimeoutMs: Long? = null,
) : Interceptor {

    private val hostLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val resolvedDomains = ConcurrentHashMap<String, Long>()
    private val manualAttempts = ConcurrentHashMap<String, Int>()
    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    // Сериализует видимые ручные обходы: один WebViewActivity за раз.
    // Общий channel CONFLATED будит только один receive(), поэтому при параллельных
    // флоу разных хостов (GlobalSourceSearch) сигнал Done/abort хоста A мог
    // разбудить флоу B. Очередь оставляет в канале единственного вейтера.
    private val manualBypassLock = ReentrantLock()

    private fun isOnCooldown(host: String): Boolean =
        cooldownUntil[host]?.let { System.currentTimeMillis() < it } ?: false

    private fun isDomainResolved(host: String): Boolean {
        val resolvedAt = resolvedDomains[host] ?: return false
        if (System.currentTimeMillis() - resolvedAt < RESOLVED_DOMAIN_TTL_MS) {
            return true
        }
        resolvedDomains.remove(host, resolvedAt)
        return false
    }

    fun clearResolvedCache() {
        resolvedDomains.clear()
        manualAttempts.clear()
        cooldownUntil.clear()
    }

    private val ALL_CF_MARKERS = listOf(
        "cf-challenge",
        "requireTurnstile",
        "action=\"/cdn-cgi/challenge-platform/",
        "onloadTurnstileCallback",
        "__cf_chl_",
        "but-captcha",
        "recaptcha-accessible-status",
        "cf-browser-verification",
        "cf-challenge-running",
        "cf-please-wait",
        "id=\"challenge-running\"",
        "id=\"cf-challenge-running\"",
        "ddos-guard.net",
        ".ddos-guard.net",
        "cf-error-details",
        "cf-subheadline",
        "cf-wrapper",
        "Attention Required! | Cloudflare",
    )

    /**
     * URL-маркеры жёсткой блокировки IP Cloudflare (ошибки 1020/1015).
     * Когда авто-WebView уходит на такой URL, дальнейшая выпечка
     * cf_clearance бессмысленна — прерываем опрос сразу, не дожидаясь
     * полного таймаута в 15 с.
     */
    private val IP_BLOCKED_URL_MARKERS = listOf(
        "/cdn-cgi/error/",
        "error=1020",
        "error=1015",
    )

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        if (!appPreferences.CLOUDFLARE_BYPASS_ENABLED.value) {
            return chain.proceed(originalRequest)
        }

        val bufferedRequest = if (originalRequest.body != null) {
            val buffer = Buffer()
            originalRequest.body!!.writeTo(buffer)
            val bodyBytes = buffer.readByteArray()
            val replayableBody = object : RequestBody() {
                override fun contentType() = originalRequest.body!!.contentType()
                override fun contentLength() = bodyBytes.size.toLong()
                override fun writeTo(sink: BufferedSink) { sink.write(bodyBytes) }
            }
            originalRequest.newBuilder()
                .method(originalRequest.method, replayableBody)
                .build()
        } else {
            originalRequest
        }

        val response = chain.proceed(bufferedRequest)
        val bodyPreview = peekBodySafe(response)

        if (isNotCloudflare(response, bodyPreview)) {
            return response
        }

        Timber.d( "CF: Challenge detected. URL: ${bufferedRequest.url}")
        Timber.e(
            "CF: challenge resp code=${response.code} cf-mitigated=${response.header("cf-mitigated")} " +
                "server=${response.header("Server")} bodyHead=${bodyPreview.take(160).replace("\n", " ")}"
        )

        response.close()

        val siteUrl = bufferedRequest.url.toString()
        val host = bufferedRequest.url.host

        val hostLock = hostLocks.getOrPut(host) { ReentrantLock() }
        // Счётчик живёт в рамках одной операции; терминальный отказ или отмена
        // не должны засчитываться будущему запросу.
        return try {
            hostLock.withLock {
                val cookieManager = CookieManager.getInstance()
                    ?: throw WebViewCookieManagerInitializationFailedException()
                val userAgent = resolveEffectiveUserAgent(originalRequest, host, appPreferences, appContext)

                val existingCookie = cookieManager.getCookie(siteUrl) ?: ""
                val hasClearance = ClearanceSnapshot.extractCfClearance(existingCookie).isNotEmpty()
                if (isDomainResolved(host) || hasClearance) {
                    Timber.d("CF: cf_clearance cached for $host, trying direct retry")
                    val retryRequest = bufferedRequest.newBuilder()
                        .header("Cookie", formatCookies(existingCookie))
                        .header("User-Agent", userAgent)
                        .header("Cache-Control", "no-store")
                        .build()
                    // HTTP/2-соединение, отдавшее челлендж, CF помечает отравленным и вешает
                    // на нём потоки (Http2Stream$StreamTimeout на readTimeout). evictAll закрывает
                    // idle-соединения пула, чтобы ретрай ушёл на свежем соединении.
                    connectionPool.evictAll()
                    val retryResponse = chain.proceed(retryRequest)
                    if (isNotCloudflare(retryResponse, peekBodySafe(retryResponse))) {
                        if (hasClearance) resolvedDomains[host] = System.currentTimeMillis()
                        return@withLock retryResponse
                    }
                    retryResponse.close()
                    resolvedDomains.remove(host)
                    clearCookiesForDomain(siteUrl, cookieManager)
                }

                proceedWithBypass(chain, bufferedRequest, siteUrl, host, cookieManager, userAgent)
            }
        } catch (e: Exception) {
            // Отмена (OkHttp "Canceled") или терминальный отказ обхода завершают
            // текущую операцию — сброс счётчика, чтобы утечка не давала
            // give-up следующему независимому запросу. Остальные IOException
            // (например SocketTimeoutException) — операция продолжается через
            // верхний retry-цикл NetworkClient, счётчик сохраняем.
            val isCanceled = e is IOException && e.message?.contains("Canceled", ignoreCase = true) == true
            if (e is CloudfareVerificationBypassFailedException || isCanceled) {
                manualAttempts.remove(host)
            }
            // Терминальный отказ обхода (закрытый popup, abort, give-up) ставит
            // кросс-вызовый cooldown: следующие независимые запросы к хосту
            // падают быстро, без нового WebView. Отмена кулдаун не ставит.
            // Уже активный cooldown не продлеваем и не укорачиваем.
            if (e is CloudfareVerificationBypassFailedException && !isOnCooldown(host)) {
                cooldownUntil[host] = System.currentTimeMillis() + TERMINAL_COOLDOWN_MS
                Timber.d("CF: $host terminal cooldown ${TERMINAL_COOLDOWN_MS / 1000}s (bypass failed)")
            }
            throw e
        }
    }

    private fun proceedWithBypass(
        chain: Interceptor.Chain,
        originalRequest: okhttp3.Request,
        siteUrl: String,
        host: String,
        cookieManager: CookieManager,
        userAgent: String
    ): Response {
        val referer = originalRequest.header("Referer")
        val webViewUrl = when {
            siteUrl.contains("/api/") && !referer.isNullOrEmpty() -> referer
            else -> siteUrl
        }

        // Cooldown (Level 3): повторный WebView в ближайшее время бесполезен — фейлимся быстро.
        if (isOnCooldown(host)) {
            Timber.d("CF: $host stage=${BypassStage.COOLDOWN}, failing fast without WebView")
            throw CloudfareVerificationBypassFailedException()
        }

        val targetPort = originalRequest.url.port
        val preferredFamily = if (appPreferences.NETWORK_IPV4_ONLY.value) AddressFamily.IPV4_ONLY else null
        proxyManager.acquire(
            targetHost = host,
            dns = dns,
            port = targetPort,
            preferredFamily = preferredFamily,
        ).use { solveSession ->
            // Level 1: headless WebView offscreen solve with explicit ~20s timeout
            Timber.d(
                "CF: stage=${BypassStage.HEADLESS} for $host (proxyActive=${solveSession.proxyActive}, family=${solveSession.pinnedFamily})"
            )
            val autoConfirmed = runBlocking {
                withTimeoutOrNull(autoTimeoutMs) {
                    resolveWithWebViewAutomatic(
                        webViewUrl = webViewUrl,
                        cm = cookieManager,
                        userAgent = userAgent,
                        effectiveDns = solveSession.effectiveDns,
                        solveSession = solveSession,
                    )
                } ?: false
            }

            // Ретрай после скрытого авто-флоу оправдан, только если он подтвердил куку
            // probe-ом: иначе это гарантированный челлендж ещё на 30с readTimeout вхолостую.
            if (autoConfirmed) {
                val firstCookies = cookieManager.getCookie(siteUrl) ?: ""
                val firstRetryRequest = originalRequest.newBuilder()
                    .header("Cookie", formatCookies(firstCookies))
                    .header("User-Agent", userAgent)
                    .header("Cache-Control", "no-store")
                    .build()

                connectionPool.evictAll()
                val firstRetryResponse = chain.proceed(firstRetryRequest)

                if (isNotCloudflare(firstRetryResponse, peekBodySafe(firstRetryResponse))) {
                    resolvedDomains[host] = System.currentTimeMillis()
                    manualAttempts.remove(host)
                    cooldownUntil.remove(host)
                    CloudflareBypassSignal.notifyBypassCompleted(host)
                    CloudflareBypassSignal.notifyBypassFinished(host)
                    return firstRetryResponse
                }

                firstRetryResponse.close()
                clearCookiesForDomain(siteUrl, cookieManager)
            }

            // Level 2: single manual escalation per challenge
            val attempts = manualAttempts.getOrDefault(host, 0)
            if (attempts >= MAX_MANUAL_ATTEMPTS) {
                Timber.e("CF: stage=${BypassStage.COOLDOWN} — manual escalation already used ($MAX_MANUAL_ATTEMPTS) for $host")
                manualAttempts.remove(host)
                CloudflareBypassSignal.notifyBypassFinished(host)
                throw CloudfareVerificationBypassFailedException()
            }
            manualAttempts[host] = attempts + 1
            Timber.d("CF: stage=${BypassStage.MANUAL} (${attempts + 1}/$MAX_MANUAL_ATTEMPTS) for $host, webViewUrl=$webViewUrl")

            var snapshotBeforeManual = ""
            var manualSolvedOrDismissed = false
            manualBypassLock.withLock {
                clearCookiesForDomain(siteUrl, cookieManager)
                snapshotBeforeManual = ClearanceSnapshot.extractCfClearance(cookieManager.getCookie(siteUrl))

                val effectiveManualTimeoutMs = manualTimeoutMs
                    ?: (appPreferences.CLOUDFLARE_CHALLENGE_TIMEOUT_SECONDS.value.coerceIn(15, 180) * 1000L)
                manualSolvedOrDismissed = runBlocking(Dispatchers.IO) {
                    resolveWithWebViewManual(
                        webViewUrl = webViewUrl,
                        siteUrl = siteUrl,
                        cm = cookieManager,
                        userAgent = userAgent,
                        oldCfClearance = snapshotBeforeManual,
                        effectiveDns = solveSession.effectiveDns,
                        effectiveManualTimeoutMs = effectiveManualTimeoutMs,
                    )
                }

                val manualHost = webViewUrl.toHttpUrlOrNull()?.host ?: host
                if (CloudflareBypassSignal.consumeAbort(manualHost)) {
                    Timber.e("CF: Bypass aborted by WebView fatal error for $manualHost")
                    throw CloudfareVerificationBypassFailedException()
                }
            }

            cookieManager.flush()
            val finalCookies = cookieManager.getCookie(siteUrl) ?: ""
            val hasChangedClearance =
                ClearanceSnapshot.detectChangedClearance(finalCookies, snapshotBeforeManual) != null

            if (!hasChangedClearance && !manualSolvedOrDismissed) {
                Timber.d("CF: stage=${BypassStage.COOLDOWN} for $host (manual timeout without cf_clearance change)")
                CloudflareBypassSignal.notifyBypassFinished(host)
                throw CloudfareVerificationBypassFailedException()
            }

            val finalRetryRequest = originalRequest.newBuilder()
                .header("Cookie", formatCookies(finalCookies))
                .header("User-Agent", userAgent)
                .header("Cache-Control", "no-store")
                .build()

            connectionPool.evictAll()
            val finalResponse = chain.proceed(finalRetryRequest)

            if (!isNotCloudflare(finalResponse, peekBodySafe(finalResponse))) {
                finalResponse.close()
                // Кука есть (WebView решил челлендж), но приложению не помогла:
                // ставим cooldown (Level 3), чтобы не открывать бесполезный WebView повторно.
                if (finalCookies.contains("cf_clearance")) {
                    cooldownUntil[host] = System.currentTimeMillis() + COOLDOWN_MS
                    Timber.d("CF: stage=${BypassStage.COOLDOWN} $host ${COOLDOWN_MS / 1000}s (cookie present but retry still challenged)")
                }
                CloudflareBypassSignal.notifyBypassFinished(host)
                throw CloudfareVerificationBypassFailedException()
            }

            resolvedDomains[host] = System.currentTimeMillis()
            manualAttempts.remove(host)
            cooldownUntil.remove(host)
            CloudflareBypassSignal.notifyBypassCompleted(host)
            CloudflareBypassSignal.notifyBypassFinished(host)
            return finalResponse
        }
    }

    private val STATIC_EXTENSIONS = setOf("js", "css", "png", "jpg", "svg", "woff", "woff2", "ttf", "ico", "webp", "json", "txt", "lua")

    private fun isNotCloudflare(response: Response, body: String, skipStatic: Boolean = true): Boolean {
        val host = response.request.url.host

        // Статический shortcut честен только для обычных вызовов. В probe-режиме
        // (skipStatic=false) челлендж может выдаваться и на пути с расширением
        // (.json/.txt/.lua) — там решение принимаем только по маркерам.
        val pathExt = response.request.url.pathSegments.lastOrNull()
            ?.substringAfterLast('.', "")?.lowercase()
        if (skipStatic && pathExt != null && pathExt in STATIC_EXTENSIONS) return true

        if (CLOUDFLARE_WHITELIST.any { w ->
                host.equals(w, ignoreCase = true) || host.endsWith(".$w", ignoreCase = true)
            }
        ) return true

        val domainOptions = LuaCfOptionsRegistry.getForHost(host)
        if (domainOptions?.whitelist == true) return true

        if (response.header("cf-mitigated") == "challenge") return false

        val ignoredMarkers = domainOptions?.ignoreMarkers ?: emptySet()
        val activeMarkers = ALL_CF_MARKERS.filter { it !in ignoredMarkers }

        val hasMarkers = activeMarkers.any { body.contains(it, ignoreCase = true) }
        val isCfServer = response.header("Server")?.let {
            it.contains("cloudflare", true) || it.contains("ddos-guard", true)
        } == true

        val isCf = when {
            response.code == 200 -> hasMarkers && isCfServer
            response.code in ERROR_CODES -> hasMarkers && isCfServer
            else -> false
        }
        if (isCf) {
            val foundMarkers = activeMarkers.filter { body.contains(it, ignoreCase = true) }
            Timber.e( "CF triggered: code=${response.code} isCfServer=$isCfServer foundMarkers=$foundMarkers")
        }
        if (isCf) return false

        // Кастомные маркеры плагина: триггерят обход для нестандартных WAF
        // (не Cloudflare/DDoS-Guard), когда сервер не опознан, но тело содержит
        // маркер из trigger_markers. Работает на любом коде ответа (200 включительно),
        // т.к. некоторые WAF отдают капчу как обычную страницу.
        val triggerMarkers = domainOptions?.triggerMarkers ?: emptySet()
        if (triggerMarkers.isNotEmpty()) {
            val foundTriggers = triggerMarkers.filter { body.contains(it, ignoreCase = true) }
            if (foundTriggers.isNotEmpty()) {
                Timber.e("CF triggered (custom markers): code=${response.code} foundTriggers=$foundTriggers")
                return false
            }
        }

        return true
    }

    private fun clearCookiesForDomain(url: String, cm: CookieManager) {
        val httpUrl = url.toHttpUrlOrNull() ?: return
        val host = httpUrl.host

        cm.setCookie(url, "cf_clearance=; Max-Age=0; Path=/")

        val parts = host.split('.')
        for (i in 0 until parts.size - 1) {
            val domain = parts.subList(i, parts.size).joinToString(".")
            if (domain.contains('.')) {
                cm.setCookie("${httpUrl.scheme}://$domain", "cf_clearance=; Max-Age=0; Domain=.$domain; Path=/")
                cm.setCookie("${httpUrl.scheme}://$domain", "cf_clearance=; Max-Age=0; Domain=$domain; Path=/")
            }
        }
        cm.flush()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun resolveWithWebViewAutomatic(
        webViewUrl: String,
        cm: CookieManager,
        userAgent: String,
        effectiveDns: Dns,
        solveSession: WebViewSolveProxyManager.SolveSession? = null,
    ): Boolean = withContext(Dispatchers.Main) {
        val initialCfClearance = ClearanceSnapshot.extractCfClearance(cm.getCookie(webViewUrl))
        val webView = WebView(appContext)
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = userAgent
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        webView.layout(0, 0, 1080, 1920)
        webView.onResume()
        var probeConfirmed = false
        var fatalMainFrameError = false
        var proxyFallbackTriggered = false
        try {
            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    // Explicit short-circuit: never let subresource/AdBlock filters touch main-frame
                    // navigations or Cloudflare / Turnstile / DDoS-Guard /cdn-cgi/ endpoints.
                    if (ChallengeUrlPolicy.shouldBypassAdBlock(request)) {
                        return null
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onReceivedSslError(
                    view: WebView?, handler: SslErrorHandler?, error: SslError?
                ) {
                    Timber.e("CF WebView SSL error: ${error?.primaryError}")
                    handler?.cancel()
                    fatalMainFrameError = true
                }

                override fun onReceivedError(
                    view: WebView?, request: WebResourceRequest?, error: WebResourceError?
                ) {
                    Timber.e("CF WebView error: code=${error?.errorCode}, desc=${error?.description}, url=${request?.url}")
                    if (request?.isForMainFrame != true) return

                    val isProxyError = error?.errorCode == WebViewClient.ERROR_PROXY_AUTHENTICATION ||
                        error?.description?.toString()?.contains("ERR_PROXY_CONNECTION_FAILED", ignoreCase = true) == true
                    if (isProxyError) {
                        if (solveSession?.proxyActive == true && !proxyFallbackTriggered) {
                            proxyFallbackTriggered = true
                            Timber.e(
                                "CF Proxy: headless WebView hit proxy failure (accepted=${solveSession.acceptedConnectionsCount()}), falling back to direct load",
                            )
                            solveSession.fallbackToDirect()
                            view?.post { view.loadUrl(webViewUrl) }
                        } else {
                            fatalMainFrameError = true
                        }
                        return
                    }

                    if (error?.errorCode in FATAL_MAIN_FRAME_ERROR_CODES) {
                        fatalMainFrameError = true
                    }
                }
            }
            webView.loadUrl(webViewUrl)
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(autoTimeoutMs)
            var iteration = 0
            var lastProbedClearance: String? = null
            var lastProbeAtNs = 0L
            while (currentCoroutineContext().isActive && System.nanoTime() < deadlineNs) {
                delay(AUTO_POLL_INTERVAL_MS)
                iteration++
                if (fatalMainFrameError) {
                    Timber.d("CF: Fatal main-frame error in headless WebView, exiting early")
                    break
                }
                val currentUrl = webView.url
                if (currentUrl != null && IP_BLOCKED_URL_MARKERS.any {
                        currentUrl.contains(it, ignoreCase = true)
                    }
                ) {
                    Timber.d("CF: IP blocked ($currentUrl), aborting auto attempt")
                    break
                }
                val cookies = cm.getCookie(webViewUrl) ?: ""
                val changedClearance =
                    ClearanceSnapshot.detectChangedClearance(cookies, initialCfClearance)
                if (changedClearance != null) {
                    val nowNs = System.nanoTime()
                    val shouldProbe = changedClearance != lastProbedClearance ||
                        (nowNs - lastProbeAtNs) >= TimeUnit.SECONDS.toNanos(1)
                    if (shouldProbe) {
                        lastProbedClearance = changedClearance
                        lastProbeAtNs = nowNs
                        val probeOk = probeIsClear(webViewUrl, cookies, userAgent, effectiveDns)
                        if (probeOk) {
                            Timber.d("CF: Auto WebView success on iteration $iteration")
                            probeConfirmed = true
                            break
                        }
                        Timber.d("CF: cf_clearance changed but probe failed, continuing")
                    }
                }
            }
        } finally {
            // destroy обязателен и при отмене корутины (withTimeoutOrNull), поэтому без
            // delay — suspend в finally не переживёт отмену. flush вызываем один раз на выходе.
            webView.stopLoading()
            webView.onPause()
            webView.webViewClient = WebViewClient()
            webView.removeAllViews()
            cm.flush()
            webView.destroy()
        }
        probeConfirmed
    }

    private suspend fun resolveWithWebViewManual(
        webViewUrl: String,
        siteUrl: String,
        cm: CookieManager,
        userAgent: String,
        oldCfClearance: String,
        effectiveDns: Dns,
        effectiveManualTimeoutMs: Long = MANUAL_TIMEOUT.inWholeMilliseconds,
    ): Boolean {
        while (CloudflareBypassSignal.channel.tryReceive().isSuccess) {}
        webViewUrl.toHttpUrlOrNull()?.host?.let(CloudflareBypassSignal::clearAbort)

        withContext(Dispatchers.Main) {
            val intent = Intent().apply {
                setClassName(appContext, "my.noveldokusha.webview.WebViewActivity")
                putExtra("url", webViewUrl)
                putExtra("isBypassMode", true)
                putExtra("oldCfClearance", oldCfClearance)
                putExtra("userAgent", userAgent)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            appContext.startActivity(intent)
        }

        val confirmed = withTimeoutOrNull(effectiveManualTimeoutMs) {
            coroutineScope {
                val signalJob = launch { CloudflareBypassSignal.channel.receive() }
                val cookieJob = launch {
                    while (isActive) {
                        delay(MANUAL_POLL_INTERVAL_MS)
                        val cookies = cm.getCookie(siteUrl) ?: ""
                        if (ClearanceSnapshot.detectChangedClearance(cookies, oldCfClearance) != null &&
                            probeIsClear(siteUrl, cookies, userAgent, effectiveDns)
                        ) {
                            Timber.d("CF: Manual bypass confirmed by probe (cf_clearance changed)")
                            break
                        }
                    }
                }
                select<Unit> {
                    signalJob.onJoin {}
                    cookieJob.onJoin {}
                }
                signalJob.cancel()
                cookieJob.cancel()
            }
        } != null

        if (!confirmed) {
            Timber.d("CF: Manual bypass timed out after ${effectiveManualTimeoutMs}ms")
            webViewUrl.toHttpUrlOrNull()?.host
                ?.let { CloudflareBypassSignal.notifyBypassFinished(it) }
        }
        return confirmed
    }

    private fun formatCookies(cookies: String?): String {
        if (cookies.isNullOrEmpty()) return ""
        return cookies.split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("; ")
    }

    private fun peekBodySafe(response: Response): String {
        return try { response.peekBody(65536).string() } catch (e: Exception) { "" }
    }

    private val probeBaseClient = OkHttpClient.Builder()
        .apply { if (dispatcher != null) dispatcher(dispatcher) }
        .addNetworkInterceptor(ChromeHeadersInterceptor())
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private companion object {
        val FATAL_MAIN_FRAME_ERROR_CODES = setOf(
            WebViewClient.ERROR_HOST_LOOKUP,
            WebViewClient.ERROR_CONNECT,
            WebViewClient.ERROR_TIMEOUT,
        )
    }

    /**
     * Валидирует cf_clearance: только если прямой запрос с кукой и UA
     * возвращает не-челлендж ответ — обход считается успешным.
     * Наличие куки само по себе не гарантирует прохождение Turnstile.
     */
    private suspend fun probeIsClear(
        url: String,
        cookies: String,
        userAgent: String,
        effectiveDns: Dns = dns,
    ): Boolean {
        val probeClient = probeBaseClient.newBuilder().dns(effectiveDns).build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .apply { if (cookies.isNotBlank()) header("Cookie", cookies) }
            .build()
        return suspendCancellableCoroutine { cont ->
            val call = probeClient.newCall(request)
            // Канселим активный probe при отмене корутины (withTimeoutOrNull/select),
            // иначе blocking-execute затягивал удержание hostLock до ~30с.
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Timber.d( "CF: probe failed for $url: ${e.message}")
                    cont.resume(false)
                }
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        // skipStatic=false: probe обязан проверять маркеры и на .json/.txt
                        cont.resume(isNotCloudflare(response, peekBodySafe(response), skipStatic = false))
                    }
                }
            })
        }
    }
}