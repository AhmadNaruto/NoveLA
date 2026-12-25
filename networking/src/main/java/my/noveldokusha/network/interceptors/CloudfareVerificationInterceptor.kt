package my.noveldokusha.network.interceptors

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.domain.CloudfareVerificationBypassFailedException
import my.noveldokusha.core.domain.WebViewCookieManagerInitializationFailedException
import my.noveldokusha.network.cloudflare.CloudflareCookieHelper
import my.noveldokusha.network.cloudflare.WebViewProxy
import my.noveldokusha.network.cloudflare.WebViewUserAgentHelper
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSink
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import timber.log.Timber
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.withLock

private val ERROR_CODES = listOf(HttpsURLConnection.HTTP_FORBIDDEN, HttpsURLConnection.HTTP_UNAVAILABLE, 429)
private const val TAG = "CloudflareInterceptor"
private const val MAX_MANUAL_ATTEMPTS = 2
private const val COOLDOWN_MS = 120_000L
// Кросс-вызовый cooldown после терминального отказа обхода: без него каждый
// независимый запрос (обновление библиотеки на 10 новелл) открывал бы свой
// WebView. Пока cooldown активен — запросы падают быстро, без popup.
private const val TERMINAL_COOLDOWN_MS = 60_000L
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

    // Sent when user manually dismisses/cancels WebViewActivity in bypass mode.
    private val dismissedHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun dismiss(host: String) {
        dismissedHosts.add(host)
        channel.trySend(Unit)
    }

    fun clearDismiss(host: String) {
        dismissedHosts.remove(host)
    }

    fun consumeDismiss(host: String): Boolean = dismissedHosts.remove(host)

    // Sent when WebViewActivity user explicitly taps Done.
    private val manualDoneHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun markDone(host: String) {
        manualDoneHosts.add(host)
        channel.trySend(Unit)
    }

    fun clearDone(host: String) {
        manualDoneHosts.remove(host)
    }

    fun consumeDone(host: String): Boolean = manualDoneHosts.remove(host)

    // Эмитится на любом терминальном исходе попытки обхода (успех, give-up, таймаут)
    // и служит только для авто-закрытия WebViewActivity. replay=0 специально:
    // реплей-кэш отравил бы будущую сессию обхода того же хоста устаревшей эмиссией,
    // а Activity в мануальном флоу всегда подписана раньше терминального события.
    private val _bypassFinished = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val bypassFinished: SharedFlow<String> = _bypassFinished

    fun notifyBypassFinished(host: String) {
        _bypassFinished.tryEmit(host)
    }

    // Requested when user manually opens WebView and obtains/refreshes cookies so
    // the interceptor immediately drops any active cooldown for that host.
    private val cooldownResetHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun requestCooldownReset(host: String) {
        if (host.isNotBlank()) cooldownResetHosts.add(host)
    }

    fun consumeCooldownReset(host: String): Boolean = cooldownResetHosts.remove(host)

    // Stores clean non-challenge HTML captured directly from WebViewActivity after manual solve,
    // so GET requests can fall back to it if OkHttp retry is still blocked by JA4/HTTP3 binding.
    private val solvedHtmlByUrl = ConcurrentHashMap<String, Pair<String, Long>>()

    fun storeSolvedHtml(url: String, html: String) {
        if (url.isBlank() || html.isBlank()) return
        if (solvedHtmlByUrl.size > 16) solvedHtmlByUrl.clear()
        solvedHtmlByUrl[url] = html to System.currentTimeMillis()
    }

    fun hasSolvedHtml(url: String, maxAgeMs: Long = 30_000L): Boolean {
        val entry = solvedHtmlByUrl[url] ?: return false
        return System.currentTimeMillis() - entry.second <= maxAgeMs
    }

    fun consumeSolvedHtml(url: String, maxAgeMs: Long = 30_000L): String? {
        val entry = solvedHtmlByUrl.remove(url) ?: return null
        return entry.first.takeIf { System.currentTimeMillis() - entry.second <= maxAgeMs }
    }
}

internal class CloudFareVerificationInterceptor(
    @ApplicationContext private val appContext: Context,
    private val appPreferences: AppPreferences,
    private val connectionPool: ConnectionPool,
) : Interceptor {

    private val hostLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val resolvedDomains = ConcurrentHashMap<String, Boolean>()
    private val webViewTransportHosts = ConcurrentHashMap<String, Long>()
    private val manualAttempts = ConcurrentHashMap<String, Int>()
    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    // Сериализует видимые ручные обходы: один WebViewActivity за раз.
    // Общий channel CONFLATED будит только один receive(), поэтому при параллельных
    // флоу разных хостов (GlobalSourceSearch) сигнал Done/abort хоста A мог
    // разбудить флоу B. Очередь оставляет в канале единственного вейтера.
    private val manualBypassLock = ReentrantLock()

    private fun isOnCooldown(host: String): Boolean {
        if (CloudflareBypassSignal.consumeCooldownReset(host)) {
            cooldownUntil.remove(host)
            manualAttempts.remove(host)
            webViewTransportHosts.remove(host)
            return false
        }
        return cooldownUntil[host]?.let { System.currentTimeMillis() < it } ?: false
    }

    private fun isWebViewTransportPreferred(host: String): Boolean {
        val expiresAt = webViewTransportHosts[host] ?: return false
        if (System.currentTimeMillis() < expiresAt) return true
        webViewTransportHosts.remove(host)
        return false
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

        val cookieManagerBefore = runCatching { CookieManager.getInstance() }.getOrNull()
        val clearanceBeforeSend = extractCfClearance(cookieManagerBefore?.getCookie(originalRequest.url.toString()))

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

        val challengedRequest = response.request
        val sentClearance = extractCfClearance(response.networkResponse?.request?.header("Cookie"))
            .ifBlank { clearanceBeforeSend }
        response.close()

        val siteUrl = challengedRequest.url.toString()
        val host = challengedRequest.url.host
        val lockKey = CloudflareCookieHelper.safeSiteDomain(challengedRequest.url)

        val hostLock = hostLocks.getOrPut(lockKey) { ReentrantLock() }
        // Счётчик живёт в рамках одной операции; терминальный отказ или отмена
        // не должны засчитываться будущему запросу.
        return try {
            hostLock.withLock {
                if (chain.call().isCanceled()) {
                    throw IOException("Canceled")
                }

                val cookieManager = CookieManager.getInstance()
                    ?: throw WebViewCookieManagerInitializationFailedException()
                val userAgent = originalRequest.header("User-Agent") ?: resolveUserAgent(appPreferences, appContext)

                val existingCookie = CloudflareCookieHelper.getNormalizedCookieHeader(siteUrl)
                    .ifBlank { cookieManager.getCookie(siteUrl).orEmpty() }
                val currentClearance = extractCfClearance(existingCookie)
                val solvedByConcurrentRequest = currentClearance.isNotBlank() && currentClearance != sentClearance

                if (solvedByConcurrentRequest || resolvedDomains.containsKey(host) || currentClearance.isNotBlank()) {
                    if (isOnCooldown(host) && !solvedByConcurrentRequest) {
                        Timber.d("CF: $host on cooldown while queued, failing fast")
                        throw CloudfareVerificationBypassFailedException()
                    }

                    val isGet = bufferedRequest.method.equals("GET", ignoreCase = true)
                    if (isGet && isWebViewTransportPreferred(host)) {
                        Timber.d("CF: reusing WebView transport with cached cf_clearance for $host")
                        val webViewPage = runBlocking { fetchContentViaWebView(siteUrl, userAgent) }
                        if (webViewPage != null) {
                            webViewTransportHosts[host] = System.currentTimeMillis() + WEBVIEW_TRANSPORT_TTL_MS
                            return@withLock buildHtmlResponse(bufferedRequest, webViewPage.content, webViewPage.contentType)
                        }
                        webViewTransportHosts.remove(host)
                    }

                    // Only perform an OkHttp retry right away if another concurrent request solved
                    // the challenge or resolvedDomains didn't just trigger this same failure.
                    if (solvedByConcurrentRequest || resolvedDomains.containsKey(host)) {
                        Timber.d("CF: cf_clearance available for $host (concurrent=$solvedByConcurrentRequest), retrying")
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
                            return@withLock retryResponse
                        }
                        retryResponse.close()
                    }

                    // Before wiping cf_clearance, test whether WebView itself still succeeds with it
                    // (handles Cloudflare JA4 / HTTP/3-bound clearance on endpoints like chapter.php).
                    if (isGet && currentClearance.isNotBlank()) {
                        val webViewPage = runBlocking { fetchContentViaWebView(siteUrl, userAgent) }
                        if (webViewPage != null) {
                            Timber.w("CF: OkHttp retry challenged despite valid cf_clearance; serving WebView fetch for $siteUrl")
                            resolvedDomains[host] = true
                            webViewTransportHosts[host] = System.currentTimeMillis() + WEBVIEW_TRANSPORT_TTL_MS
                            return@withLock buildHtmlResponse(bufferedRequest, webViewPage.content, webViewPage.contentType)
                        }
                    }

                    resolvedDomains.remove(host)
                    webViewTransportHosts.remove(host)
                    clearCookiesForDomain(siteUrl, cookieManager)
                }

                val bypassRequest = if (challengedRequest.url != bufferedRequest.url) {
                    bufferedRequest.newBuilder().url(challengedRequest.url).build()
                } else {
                    bufferedRequest
                }
                proceedWithBypass(chain, bypassRequest, siteUrl, host, cookieManager, userAgent)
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
        val webViewUrl = resolveChallengeUrl(originalRequest)

        // Cooldown после «решено в WebView, но приложению кука не помогла»:
        // повторный WebView в ближайшее время бесполезен — фейлимся быстро.
        if (isOnCooldown(host)) {
            Timber.d( "CF: $host on cooldown, failing fast without WebView")
            throw CloudfareVerificationBypassFailedException()
        }

        val autoResult = runBlocking {
            withTimeoutOrNull(18_000) {
                resolveWithWebViewAutomatic(webViewUrl, cookieManager, userAgent)
            } ?: AutoBypassResult(confirmed = false)
        }

        if (autoResult.interactiveRequired && !isProcessForeground()) {
            Timber.w("CF: Aborting interactive challenge for $host in background without manual wait")
            throw CloudfareVerificationBypassFailedException()
        }

        // Ретрай после скрытого авто-флоу оправдан, только если он подтвердил куку
        // (probe-ом или чистым DOM в WebView): иначе это лишний таймаут вхолостую.
        if (autoResult.confirmed) {
            val firstCookies = CloudflareCookieHelper.normalizeAndStoreCookies(siteUrl)
                .ifBlank { cookieManager.getCookie(siteUrl).orEmpty() }
            val firstRetryRequest = originalRequest.newBuilder()
                .header("Cookie", formatCookies(firstCookies))
                .header("User-Agent", userAgent)
                .header("Cache-Control", "no-store")
                .build()

            connectionPool.evictAll()
            val retryChain = chain
                .withConnectTimeout(15_000, TimeUnit.MILLISECONDS)
                .withReadTimeout(15_000, TimeUnit.MILLISECONDS)
                .withWriteTimeout(15_000, TimeUnit.MILLISECONDS)
            val firstRetryResponse = retryChain.proceed(firstRetryRequest)

            if (isNotCloudflare(firstRetryResponse, peekBodySafe(firstRetryResponse))) {
                resolvedDomains[host] = true
                manualAttempts.remove(host)
                cooldownUntil.remove(host)
                CloudflareBypassSignal.notifyBypassCompleted(host)
                CloudflareBypassSignal.notifyBypassFinished(host)
                return firstRetryResponse
            }

            firstRetryResponse.close()

            if (originalRequest.method.equals("GET", ignoreCase = true)) {
                val fallbackPage = autoResult.capturedPage
                    ?.takeIf { webViewUrl == siteUrl }
                    ?: runBlocking { fetchContentViaWebView(siteUrl, userAgent) }
                if (fallbackPage != null) {
                    Timber.w("CF: OkHttp retry still challenged after auto WebView; serving WebView HTML fallback for $siteUrl")
                    resolvedDomains[host] = true
                    webViewTransportHosts[host] = System.currentTimeMillis() + WEBVIEW_TRANSPORT_TTL_MS
                    manualAttempts.remove(host)
                    cooldownUntil.remove(host)
                    CloudflareBypassSignal.notifyBypassCompleted(host)
                    CloudflareBypassSignal.notifyBypassFinished(host)
                    return buildHtmlResponse(originalRequest, fallbackPage.content, fallbackPage.contentType)
                }
            }
        }

        val attempts = manualAttempts.getOrDefault(host, 0)
        if (attempts >= MAX_MANUAL_ATTEMPTS) {
            Timber.e( "CF: Max manual attempts ($MAX_MANUAL_ATTEMPTS) reached for $host, giving up")
            manualAttempts.remove(host)
            cooldownUntil.remove(host)
            CloudflareBypassSignal.notifyBypassFinished(host)
            throw CloudfareVerificationBypassFailedException()
        }
        manualAttempts[host] = attempts + 1
        Timber.d( "CF: Step 2 - manual attempt ${attempts + 1}/$MAX_MANUAL_ATTEMPTS for $host, webViewUrl=$webViewUrl")

        manualBypassLock.withLock {
            if (!isProcessForeground()) {
                Timber.w("CF: Skipping manual WebView for $host (app not in foreground)")
                throw CloudfareVerificationBypassFailedException()
            }
            // Preserve intermediate CF cookies on the first manual attempt (MiruTime parity);
            // only clear stale cf_clearance when retrying after a failed attempt.
            if (attempts > 0) {
                clearCookiesForDomain(siteUrl, cookieManager)
            }

            runBlocking(Dispatchers.IO) {
                resolveWithWebViewManual(webViewUrl, siteUrl, cookieManager, userAgent)
            }

            val manualHost = webViewUrl.toHttpUrlOrNull()?.host ?: host
            if (CloudflareBypassSignal.consumeAbort(manualHost) ||
                CloudflareBypassSignal.consumeDismiss(manualHost)
            ) {
                Timber.e("CF: Bypass aborted/dismissed by WebView for $manualHost")
                throw CloudfareVerificationBypassFailedException()
            }
        }

        val finalCookies = CloudflareCookieHelper.normalizeAndStoreCookies(siteUrl)
            .ifBlank { cookieManager.getCookie(siteUrl).orEmpty() }

        val finalRetryRequest = originalRequest.newBuilder()
            .header("Cookie", formatCookies(finalCookies))
            .header("User-Agent", userAgent)
            .header("Cache-Control", "no-store")
            .build()

        connectionPool.evictAll()
        val finalChain = chain
            .withConnectTimeout(15_000, TimeUnit.MILLISECONDS)
            .withReadTimeout(15_000, TimeUnit.MILLISECONDS)
            .withWriteTimeout(15_000, TimeUnit.MILLISECONDS)
        val finalResponse = finalChain.proceed(finalRetryRequest)

        if (!isNotCloudflare(finalResponse, peekBodySafe(finalResponse))) {
            finalResponse.close()
            if (originalRequest.method.equals("GET", ignoreCase = true) &&
                CloudflareCookieHelper.hasCfClearance(finalCookies)
            ) {
                val cachedHtml = CloudflareBypassSignal.consumeSolvedHtml(siteUrl)
                    ?: CloudflareBypassSignal.consumeSolvedHtml(webViewUrl)
                val fallbackPage = cachedHtml
                    ?.takeIf { !isChallengeBody(it, host) }
                    ?.let { ExtractedPage(it, "text/html; charset=utf-8") }
                    ?: runBlocking { fetchContentViaWebView(siteUrl, userAgent) }
                if (fallbackPage != null) {
                    Timber.w("CF: OkHttp final retry still challenged; serving WebView HTML fallback for $siteUrl")
                    resolvedDomains[host] = true
                    webViewTransportHosts[host] = System.currentTimeMillis() + WEBVIEW_TRANSPORT_TTL_MS
                    manualAttempts.remove(host)
                    cooldownUntil.remove(host)
                    CloudflareBypassSignal.notifyBypassCompleted(host)
                    CloudflareBypassSignal.notifyBypassFinished(host)
                    return buildHtmlResponse(originalRequest, fallbackPage.content, fallbackPage.contentType)
                }
            }
            // Кука есть (WebView решил челлендж), но приложению не помогла:
            // ставим cooldown, чтобы не открывать бесполезный WebView повторно.
            if (CloudflareCookieHelper.hasCfClearance(finalCookies)) {
                cooldownUntil[host] = System.currentTimeMillis() + COOLDOWN_MS
                Timber.d("CF: $host cooldown ${COOLDOWN_MS / 1000}s (cookie present but retry still challenged)")
            }
            CloudflareBypassSignal.notifyBypassFinished(host)
            throw CloudfareVerificationBypassFailedException()
        }

        resolvedDomains[host] = true
        manualAttempts.remove(host)
        cooldownUntil.remove(host)
        CloudflareBypassSignal.notifyBypassCompleted(host)
        CloudflareBypassSignal.notifyBypassFinished(host)
        return finalResponse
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

        if (CLOUDFLARE_WHITELIST.any { host.contains(it) }) return true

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

    private fun clearCookiesForDomain(url: String, @Suppress("UNUSED_PARAMETER") cm: CookieManager) {
        CloudflareCookieHelper.clearClearanceCookies(url)
    }

    private data class ExtractedPage(
        val content: String,
        val contentType: String,
    )

    private data class AutoBypassResult(
        val confirmed: Boolean,
        val capturedPage: ExtractedPage? = null,
        val interactiveRequired: Boolean = false,
    )

    private fun isChallengeBody(body: String, host: String): Boolean {
        if (body.isBlank()) return true
        val domainOptions = LuaCfOptionsRegistry.getForHost(host)
        if (domainOptions?.whitelist == true) return false
        val ignoredMarkers = domainOptions?.ignoreMarkers ?: emptySet()
        val activeMarkers = ALL_CF_MARKERS.filter { it !in ignoredMarkers }
        if (activeMarkers.any { body.contains(it, ignoreCase = true) }) return true
        val triggerMarkers = domainOptions?.triggerMarkers ?: emptySet()
        return triggerMarkers.any { body.contains(it, ignoreCase = true) }
    }

    private fun isChallengeUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.contains("/cdn-cgi/", ignoreCase = true) ||
            url.contains("__cf_chl_", ignoreCase = true) ||
            url.contains("challenges.cloudflare.com", ignoreCase = true)
    }

    private fun buildHtmlResponse(request: Request, body: String, contentType: String): Response {
        val mediaType = runCatching { contentType.toMediaType() }
            .getOrElse { "text/html; charset=utf-8".toMediaType() }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody(mediaType))
            .build()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractWebViewContent(webView: WebView): ExtractedPage? =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val script = """
                    (function(){
                        var ct = (document.contentType || 'text/html').toLowerCase();
                        var text = (ct.indexOf('json') !== -1 || ct === 'text/plain')
                            ? (document.body ? document.body.innerText : '')
                            : (document.documentElement ? document.documentElement.outerHTML : '');
                        return JSON.stringify({ct: ct, body: text || ''});
                    })();
                """.trimIndent()
                webView.evaluateJavascript(script) { raw ->
                    if (!cont.isActive) return@evaluateJavascript
                    val parsed = runCatching {
                        if (raw.isNullOrBlank() || raw == "null") null
                        else {
                            val jsonStr = JSONTokener(raw).nextValue() as? String ?: return@runCatching null
                            val obj = JSONObject(jsonStr)
                            val body = obj.optString("body", "")
                            val ct = obj.optString("ct", "text/html")
                            if (body.isBlank()) null else ExtractedPage(body, "$ct; charset=utf-8")
                        }
                    }.getOrNull()
                    cont.resume(parsed)
                }
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchContentViaWebView(
        url: String,
        userAgent: String,
        timeoutMs: Long = 10_000L,
    ): ExtractedPage? = withContext(Dispatchers.IO) {
        val targetHost = url.toHttpUrlOrNull()?.host ?: return@withContext null
        val cm = CookieManager.getInstance() ?: return@withContext null
        // Acquire proxy off main thread so WebView uses OkHttp's IP family & disables QUIC
        val proxyHolder = WebViewProxy.acquireBlocking()
        try {
            withContext(Dispatchers.Main) {
                val webView = WebView(appContext)
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(webView, true)
                var effectiveUa = userAgent
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                    allowFileAccess = false
                    allowContentAccess = false
                    javaScriptCanOpenWindowsAutomatically = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    effectiveUa = WebViewUserAgentHelper.applyToWebView(this, userAgent, isBypassMode = true)
                }
                webView.layout(0, 0, 1080, 1920)
                val pageFinished = AtomicBoolean(false)
                val fatalSslError = AtomicBoolean(false)
                val rendererGone = AtomicBoolean(false)
                try {
                    webView.webViewClient = object : WebViewClient() {
                        override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                            val errorHost = error?.url?.toHttpUrlOrNull()?.host
                            handler?.cancel()
                            if (errorHost == null || errorHost.equals(targetHost, ignoreCase = true) ||
                                errorHost.endsWith(".$targetHost", ignoreCase = true)
                            ) {
                                fatalSslError.set(true)
                            }
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            Timber.e("CF WebView fetch renderer gone: url=$url crashed=${detail?.didCrash()}")
                            rendererGone.set(true)
                            return true
                        }

                        override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                            cm.flush()
                            pageFinished.set(true)
                        }
                    }
                    webView.loadUrl(url)
                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (System.currentTimeMillis() < deadline && !fatalSslError.get() && !rendererGone.get()) {
                        delay(350)
                        val currentUrl = webView.url
                        if (currentUrl != null && IP_BLOCKED_URL_MARKERS.any { currentUrl.contains(it, ignoreCase = true) }) {
                            break
                        }
                        if (pageFinished.get() && !isChallengeUrl(currentUrl)) {
                            val extracted = extractWebViewContent(webView)
                            if (extracted != null && !isChallengeBody(extracted.content, targetHost)) {
                                CloudflareCookieHelper.normalizeAndStoreCookies(url)
                                Timber.d("CF: fetchContentViaWebView succeeded for $url (ua=${effectiveUa.take(40)})")
                                return@withContext extracted
                            }
                            pageFinished.set(false)
                        }
                    }
                    null
                } finally {
                    if (!rendererGone.get()) {
                        webView.stopLoading()
                    }
                    cm.flush()
                    webView.destroy()
                }
            }
        } finally {
            proxyHolder.close()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun resolveWithWebViewAutomatic(
        webViewUrl: String, cm: CookieManager, userAgent: String
    ): AutoBypassResult = withContext(Dispatchers.IO) {
        val proxyHolder = WebViewProxy.acquireBlocking()
        try {
            withContext(Dispatchers.Main) {
                val webView = WebView(appContext)
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(webView, true)
                var effectiveUa = userAgent
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                    allowFileAccess = false
                    allowContentAccess = false
                    javaScriptCanOpenWindowsAutomatically = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    effectiveUa = WebViewUserAgentHelper.applyToWebView(this, userAgent, isBypassMode = true)
                }
                // Provide a non-zero viewport so Turnstile JS checks (innerWidth/innerHeight) do not stall
                webView.layout(0, 0, 1080, 1920)
                var result = AutoBypassResult(confirmed = false)
                val mainSslFailed = AtomicBoolean(false)
                val pageFinished = AtomicBoolean(false)
                val rendererGone = AtomicBoolean(false)
                val challengeFound = AtomicBoolean(false)
                val earlyAbortEvent = AtomicReference<String?>(null)
                val earlyAbortSignal = Channel<String>(Channel.CONFLATED)
                val mainHandler = Handler(Looper.getMainLooper())
                val parsedTarget = webViewUrl.toHttpUrlOrNull()
                val targetHost = parsedTarget?.host
                val listenerWorldName = "novelaCf"
                var listenerScriptHandler: ScriptHandler? = null
                val useIsolatedWorld = parsedTarget != null &&
                    WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD) &&
                    WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)

                fun onChallengeEvent(event: String) {
                    if (event == "interactiveBegin" || event == "fail") {
                        if (earlyAbortEvent.compareAndSet(null, event)) {
                            Timber.d("CF: Auto WebView detected challenge event='$event', aborting early")
                            earlyAbortSignal.trySend(event)
                        }
                    }
                }

                if (useIsolatedWorld && parsedTarget != null) {
                    runCatching {
                        val origin = if (parsedTarget.port == okhttp3.HttpUrl.defaultPort(parsedTarget.scheme)) {
                            "${parsedTarget.scheme}://${parsedTarget.host}"
                        } else {
                            "${parsedTarget.scheme}://${parsedTarget.host}:${parsedTarget.port}"
                        }
                        val world = WebViewCompat.getExecutionWorld(webView, listenerWorldName)
                        val origins = setOf(origin)
                        WebViewCompat.addWebMessageListener(webView, listenerWorldName, origins, world) { _, message, _, isMainFrame, _ ->
                            if (isMainFrame) message.data?.let(::onChallengeEvent)
                        }
                        listenerScriptHandler = WebViewCompat.addJavaScriptOnEvent(
                            webView,
                            CHALLENGE_EVENT_LISTENER_ISOLATED_JS,
                            WebViewCompat.INJECTION_EVENT_DOCUMENT_START,
                            origins,
                            world,
                        )
                    }.onFailure {
                        Timber.w(it, "CF: Failed to attach isolated challenge event listener")
                    }
                } else {
                    webView.addJavascriptInterface(
                        object {
                            @Suppress("unused")
                            @JavascriptInterface
                            fun postMessage(event: String) {
                                mainHandler.post { onChallengeEvent(event) }
                            }
                        },
                        listenerWorldName,
                    )
                }

                try {
                    webView.webViewClient = object : WebViewClient() {
                        override fun onReceivedSslError(
                            view: WebView?, handler: SslErrorHandler?, error: SslError?
                        ) {
                            val errorHost = error?.url?.toHttpUrlOrNull()?.host
                            Timber.e("CF WebView SSL error: ${error?.primaryError} url=${error?.url}")
                            handler?.cancel()
                            if (errorHost == null || targetHost == null ||
                                errorHost.equals(targetHost, ignoreCase = true) ||
                                errorHost.endsWith(".$targetHost", ignoreCase = true)
                            ) {
                                mainSslFailed.set(true)
                            }
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: android.webkit.WebResourceResponse?,
                        ) {
                            if (request?.isForMainFrame == true &&
                                errorResponse?.responseHeaders?.get("cf-mitigated") == "challenge"
                            ) {
                                challengeFound.set(true)
                            }
                        }

                        override fun onReceivedError(
                            view: WebView?, request: WebResourceRequest?, error: WebResourceError?
                        ) {
                            Timber.e("CF WebView error: code=${error?.errorCode}, url=${request?.url}")
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            Timber.e("CF Auto WebView renderer gone: url=$webViewUrl crashed=${detail?.didCrash()}")
                            rendererGone.set(true)
                            onChallengeEvent("fail")
                            return true
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            cm.flush()
                            pageFinished.set(true)
                            if (!useIsolatedWorld && (challengeFound.get() || isChallengeUrl(url) || url == webViewUrl)) {
                                view?.evaluateJavascript(CHALLENGE_EVENT_LISTENER_BRIDGE_JS, null)
                            }
                        }
                    }
                    webView.loadUrl(webViewUrl)
                    for (i in 1..30) {
                        val signaled = withTimeoutOrNull(500) { earlyAbortSignal.receive() }
                            ?: earlyAbortEvent.get()
                        if (signaled != null) {
                            result = AutoBypassResult(
                                confirmed = false,
                                interactiveRequired = signaled == "interactiveBegin",
                            )
                            break
                        }
                        if (mainSslFailed.get() || rendererGone.get()) {
                            Timber.w("CF: Aborting auto WebView due to SSL or renderer error")
                            break
                        }
                        val currentUrl = webView.url
                        if (currentUrl != null && IP_BLOCKED_URL_MARKERS.any {
                                currentUrl.contains(it, ignoreCase = true)
                            }) {
                            Timber.d("CF: IP blocked ($currentUrl), aborting auto attempt")
                            break
                        }
                        val cookies = CloudflareCookieHelper.getNormalizedCookieHeader(webViewUrl)
                            .ifBlank { cm.getCookie(webViewUrl).orEmpty() }
                        if (CloudflareCookieHelper.hasCfClearance(cookies)) {
                            val normalizedCookies = CloudflareCookieHelper.normalizeAndStoreCookies(webViewUrl)
                                .ifBlank { cookies }
                            val probeOk = probeIsClear(webViewUrl, normalizedCookies, effectiveUa)
                            if (probeOk) {
                                Timber.d("CF: Auto WebView success (probe) on iteration $i")
                                result = AutoBypassResult(confirmed = true)
                                break
                            }
                            if (pageFinished.get() && !isChallengeUrl(currentUrl) && targetHost != null) {
                                val extracted = extractWebViewContent(webView)
                                if (extracted != null && !isChallengeBody(extracted.content, targetHost)) {
                                    Timber.d("CF: Auto WebView success (DOM) on iteration $i")
                                    result = AutoBypassResult(confirmed = true, capturedPage = extracted)
                                    break
                                }
                            }
                            Timber.d("CF: cf_clearance detected but probe/DOM not clear yet, continuing")
                        }
                    }
                } finally {
                    // destroy обязателен и при отмене корутины (withTimeoutOrNull), поэтому без
                    // delay — suspend в finally не переживёт отмену.
                    if (!rendererGone.get()) {
                        runCatching {
                            if (useIsolatedWorld) {
                                WebViewCompat.removeWebMessageListener(
                                    webView,
                                    WebViewCompat.getExecutionWorld(webView, listenerWorldName),
                                    listenerWorldName,
                                )
                            } else {
                                webView.removeJavascriptInterface(listenerWorldName)
                            }
                        }
                        listenerScriptHandler?.remove()
                        webView.stopLoading()
                    }
                    cm.flush()
                    webView.destroy()
                }
                result
            }
        } finally {
            proxyHolder.close()
        }
    }

    private suspend fun resolveWithWebViewManual(
        webViewUrl: String,
        siteUrl: String,
        cm: CookieManager,
        userAgent: String
    ) {
        val proxyHolder = WebViewProxy.acquireBlocking()
        try {
            while (CloudflareBypassSignal.channel.tryReceive().isSuccess) {}
            val manualHost = webViewUrl.toHttpUrlOrNull()?.host
            manualHost?.let {
                CloudflareBypassSignal.clearAbort(it)
                CloudflareBypassSignal.clearDismiss(it)
                CloudflareBypassSignal.clearDone(it)
            }

            val oldCfClearance = extractCfClearance(cm.getCookie(siteUrl))

            withContext(Dispatchers.Main) {
                val intent = Intent().apply {
                    setClassName(appContext, "my.noveldokusha.webview.WebViewActivity")
                    putExtra("url", webViewUrl)
                    putExtra("isBypassMode", true)
                    putExtra("oldCfClearance", oldCfClearance)
                    putExtra("userAgent", userAgent)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(intent)
            }

            var lastProbedCookies = ""
            val probeConfirmed = withTimeoutOrNull(MANUAL_TIMEOUT) {
                coroutineScope {
                    while (isActive) {
                        // Wait for a wake-up signal from WebViewActivity (page finish / cookie change / user action)
                        // or poll every 1.2s in case Turnstile sets cookies asynchronously.
                        withTimeoutOrNull(1200) {
                            CloudflareBypassSignal.channel.receive()
                        }
                        if (manualHost != null) {
                            if (CloudflareBypassSignal.consumeAbort(manualHost)) {
                                // Re-record abort so outer caller sees it
                                CloudflareBypassSignal.abort(manualHost)
                                break
                            }
                            if (CloudflareBypassSignal.consumeDismiss(manualHost)) {
                                CloudflareBypassSignal.dismiss(manualHost)
                                break
                            }
                            if (CloudflareBypassSignal.consumeDone(manualHost)) {
                                Timber.d("CF: Manual bypass Done tapped by user")
                                break
                            }
                        }

                        cm.flush()
                        val cookies = CloudflareCookieHelper.getNormalizedCookieHeader(webViewUrl)
                            .ifBlank { cm.getCookie(webViewUrl) ?: cm.getCookie(siteUrl) ?: "" }
                        if (cookies.isNotBlank() && cookies != lastProbedCookies) {
                            lastProbedCookies = cookies
                            val normalized = CloudflareCookieHelper.normalizeAndStoreCookies(webViewUrl)
                                .ifBlank { cookies }
                            if (probeIsClear(webViewUrl, normalized, userAgent)) {
                                Timber.d("CF: Manual bypass confirmed by probe")
                                break
                            }
                            if (CloudflareCookieHelper.hasCfClearance(normalized) &&
                                (CloudflareBypassSignal.hasSolvedHtml(webViewUrl) ||
                                    CloudflareBypassSignal.hasSolvedHtml(siteUrl))
                            ) {
                                Timber.d("CF: Manual bypass confirmed by WebView DOM + cf_clearance")
                                break
                            }
                        } else if (CloudflareCookieHelper.hasCfClearance(cookies) &&
                            (CloudflareBypassSignal.hasSolvedHtml(webViewUrl) ||
                                CloudflareBypassSignal.hasSolvedHtml(siteUrl))
                        ) {
                            Timber.d("CF: Manual bypass confirmed by late WebView DOM")
                            break
                        }
                    }
                }
            } != null

            if (!probeConfirmed) {
                Timber.d( "CF: Manual bypass timed out after ${MANUAL_TIMEOUT.inWholeSeconds}s")
            }
            manualHost?.let { CloudflareBypassSignal.notifyBypassFinished(it) }
        } finally {
            proxyHolder.close()
        }
    }

    private fun extractCfClearance(cookies: String?): String =
        CloudflareCookieHelper.extractCfClearance(cookies)

    private fun formatCookies(cookies: String?): String =
        CloudflareCookieHelper.buildCookieHeader(CloudflareCookieHelper.parseCookiePairs(cookies))

    private fun peekBodySafe(response: Response): String {
        return try { response.peekBody(65536).string() } catch (e: Exception) { "" }
    }

    private fun isProcessForeground(): Boolean {
        return try {
            val state = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(state)
            state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (e: Exception) {
            Timber.w(e, "CF: Failed to check foreground state")
            true
        }
    }

    /**
     * Verifies cf_clearance over a clean HttpURLConnection probe (matching MiruTime's
     * UrlConnectionProbeHttp) so synthetic Sec-CH-UA headers or HTTP/2 stream state do
     * not falsely reject a valid clearance cookie.
     */
    private suspend fun probeIsClear(url: String, cookies: String, userAgent: String): Boolean =
        withContext(Dispatchers.IO) {
            var currentUrl = url
            var currentCookies = cookies
            val originalHost = url.toHttpUrlOrNull()?.host
            repeat(MAX_PROBE_REDIRECTS) {
                val parsed = currentUrl.toHttpUrlOrNull() ?: return@withContext false
                if (parsed.scheme != "http" && parsed.scheme != "https") return@withContext false
                val connection = try {
                    (URI(currentUrl).toURL().openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 10_000
                        readTimeout = 10_000
                        requestMethod = "GET"
                        if (currentCookies.isNotBlank()) setRequestProperty("Cookie", currentCookies)
                        if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                        setRequestProperty(
                            "Accept",
                            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                        )
                    }
                } catch (e: Exception) {
                    Timber.d("CF: probe openConnection failed for $currentUrl: ${e.message}")
                    return@withContext false
                }
                try {
                    val status = connection.responseCode
                    val location = connection.getHeaderField("Location")
                    if (status in PROBE_REDIRECT_CODES && !location.isNullOrBlank()) {
                        val nextUrl = try {
                            URI(currentUrl).resolve(location).toString()
                        } catch (_: Exception) {
                            return@withContext false
                        }
                        val nextHost = nextUrl.toHttpUrlOrNull()?.host
                        if (nextHost != null && originalHost != null &&
                            !nextHost.equals(originalHost, ignoreCase = true)
                        ) {
                            currentCookies = ""
                        }
                        currentUrl = nextUrl
                        return@repeat
                    }
                    val stream = if (status >= 400) connection.errorStream else connection.inputStream
                    val body = stream?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        var total = 0
                        while (total < MAX_PROBE_BODY_BYTES) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            out.write(buffer, 0, read)
                        }
                        out.toByteArray().decodeToString()
                    }.orEmpty()
                    val serverHeader = connection.getHeaderField("Server")
                    val cfMitigated = connection.getHeaderField("cf-mitigated")
                    return@withContext !isProbeChallenge(
                        host = parsed.host,
                        status = status,
                        body = body,
                        serverHeader = serverHeader,
                        cfMitigated = cfMitigated,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.d("CF: probe failed for $currentUrl: ${e.message}")
                    return@withContext false
                } finally {
                    connection.disconnect()
                }
            }
            false
        }

    private fun isProbeChallenge(
        host: String,
        status: Int,
        body: String,
        serverHeader: String?,
        cfMitigated: String?,
    ): Boolean {
        if (CLOUDFLARE_WHITELIST.any { host.contains(it) }) return false
        val domainOptions = LuaCfOptionsRegistry.getForHost(host)
        if (domainOptions?.whitelist == true) return false
        if (cfMitigated.equals("challenge", ignoreCase = true)) return true
        val ignoredMarkers = domainOptions?.ignoreMarkers ?: emptySet()
        val activeMarkers = ALL_CF_MARKERS.filter { it !in ignoredMarkers }
        val hasMarkers = activeMarkers.any { body.contains(it, ignoreCase = true) }
        val isCfServer = serverHeader?.let {
            it.contains("cloudflare", true) || it.contains("ddos-guard", true)
        } == true
        if ((status == 200 || status in ERROR_CODES) && hasMarkers && isCfServer) return true
        val triggerMarkers = domainOptions?.triggerMarkers ?: emptySet()
        if (triggerMarkers.any { body.contains(it, ignoreCase = true) }) return true
        return false
    }

    internal companion object {
        const val MAX_PROBE_REDIRECTS = 4
        const val MAX_PROBE_BODY_BYTES = 512 * 1024
        const val WEBVIEW_TRANSPORT_TTL_MS = 10 * 60_000L
        val PROBE_REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        private const val CHALLENGE_EVENT_LISTENER_ISOLATED_JS = """
            addEventListener("message", ({data}) => {
                if (data?.source === "cloudflare-challenge") {
                    novelaCf?.postMessage(data.event);
                }
            });
        """

        private const val CHALLENGE_EVENT_LISTENER_BRIDGE_JS = """
            (function(){
                if (window.__novelaCfListenerAdded) return;
                window.__novelaCfListenerAdded = true;
                window.addEventListener("message", function(evt) {
                    var data = evt && evt.data;
                    if (data && data.source === "cloudflare-challenge" && window.novelaCf) {
                        window.novelaCf.postMessage(data.event);
                    }
                });
            })();
        """

        /**
         * Resolves the URL that WebView should load to solve a Cloudflare challenge.
         * WebView only performs GET requests: non-GET endpoints (POST/PUT/DELETE) often ignore GET
         * or error without serving the challenge, so solve on the site's root `/` where `cf_clearance`
         * applies across the whole domain.
         */
        internal fun resolveChallengeUrl(request: Request): String {
            if (!request.method.equals("GET", ignoreCase = true)) {
                return request.url.newBuilder()
                    .encodedPath("/")
                    .query(null)
                    .fragment(null)
                    .build()
                    .toString()
            }
            val siteUrl = request.url.toString()
            val referer = request.header("Referer")
            return if (siteUrl.contains("/api/") && !referer.isNullOrEmpty()) referer else siteUrl
        }
    }
}