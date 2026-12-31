package my.noveldokusha.network.interceptors

import com.github.zhkl0228.impersonator.ImpersonatorFactory
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.domain.CloudfareVerificationBypassFailedException
import my.noveldokusha.network.BrowserChallengeHandler
import my.noveldokusha.network.GeckoCookieJar
import my.noveldokusha.network.GeckoFetchResponse
import my.noveldokusha.network.LuaSsrfTag
import my.noveldokusha.network.SsrfGuard
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.OkHttpClientFactory
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSink
import timber.log.Timber
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.withLock
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds

private val ERROR_CODES = listOf(HttpsURLConnection.HTTP_FORBIDDEN, HttpsURLConnection.HTTP_UNAVAILABLE, 429)
private const val MAX_MANUAL_ATTEMPTS = 2
private const val COOLDOWN_MS = 120_000L
private const val TERMINAL_COOLDOWN_MS = 60_000L
private val MANUAL_TIMEOUT = 35.seconds

private val CLOUDFLARE_WHITELIST = listOf(
    "github.com",
    "raw.githubusercontent.com",
    "images.weserv.nl",
    "wsrv.nl",
)

data class CfDomainOptions(
    val whitelist: Boolean = false,
    val ignoreMarkers: Set<String> = emptySet(),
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

    private val abortedHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun abort(host: String) {
        abortedHosts.add(host)
        channel.trySend(Unit)
    }

    fun clearAbort(host: String) {
        abortedHosts.remove(host)
    }

    fun consumeAbort(host: String): Boolean = abortedHosts.remove(host)

    private val _bypassCompleted = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val bypassCompleted: SharedFlow<String> = _bypassCompleted

    fun notifyBypassCompleted(host: String) {
        _bypassCompleted.tryEmit(host)
    }

    private val _bypassFinished = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val bypassFinished: SharedFlow<String> = _bypassFinished

    fun notifyBypassFinished(host: String) {
        _bypassFinished.tryEmit(host)
    }

    private val resetCooldownHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun markHostVerifiedInBrowser(host: String) {
        if (host.isBlank()) return
        val normalized = host.removePrefix("www.")
        resetCooldownHosts.add(host)
        resetCooldownHosts.add(normalized)
        notifyBypassCompleted(host)
    }

    fun consumeCooldownReset(host: String): Boolean {
        val normalized = host.removePrefix("www.")
        val removedExact = resetCooldownHosts.remove(host)
        val removedNorm = resetCooldownHosts.remove(normalized)
        return removedExact || removedNorm
    }
}

internal class CloudFareVerificationInterceptor(
    private val appPreferences: AppPreferences,
    private val connectionPool: ConnectionPool,
    private val cookieJar: GeckoCookieJar,
    private val browserChallengeHandler: BrowserChallengeHandler,
) : Interceptor {

    private val hostLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val resolvedDomains = ConcurrentHashMap<String, Boolean>()
    private val geckoTransportHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val manualAttempts = ConcurrentHashMap<String, Int>()
    private val cooldownUntil = ConcurrentHashMap<String, Long>()
    private val manualBypassLock = ReentrantLock()

    private fun isOnCooldown(host: String): Boolean =
        cooldownUntil[host]?.let { System.currentTimeMillis() < it } ?: false

    private fun isGeckoTransportHost(host: String): Boolean =
        host in geckoTransportHosts || host.removePrefix("www.") in geckoTransportHosts

    private fun markGeckoTransportHost(host: String) {
        if (host.isBlank()) return
        geckoTransportHosts.add(host)
        geckoTransportHosts.add(host.removePrefix("www."))
    }

    private fun clearGeckoTransportHost(host: String) {
        geckoTransportHosts.remove(host)
        geckoTransportHosts.remove(host.removePrefix("www."))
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

        var bufferedBodyBytes: ByteArray? = null
        val bufferedRequest = if (originalRequest.body != null) {
            val buffer = Buffer()
            originalRequest.body!!.writeTo(buffer)
            val bodyBytes = buffer.readByteArray()
            bufferedBodyBytes = bodyBytes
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

        val siteHttpUrl = bufferedRequest.url
        val siteUrl = siteHttpUrl.toString()
        val host = siteHttpUrl.host

        if (CloudflareBypassSignal.consumeCooldownReset(host)) {
            cooldownUntil.remove(host)
            manualAttempts.remove(host)
            resolvedDomains[host] = true
            Timber.d("CF: Cooldown reset after browser verification for $host")
        }

        // Fast-path for hosts whose cf_clearance is TLS/H2-bound to GeckoView's NSS stack.
        if (!isStaticRequest(bufferedRequest) &&
            isGeckoTransportHost(host) &&
            cookieJar.hasCfClearance(siteHttpUrl)
        ) {
            val geckoResponse = tryFetchViaGecko(bufferedRequest, bufferedBodyBytes)
            if (geckoResponse != null) {
                if (isNotCloudflare(geckoResponse, peekBodySafe(geckoResponse))) {
                    return geckoResponse
                }
                geckoResponse.close()
            }
        }

        val response = chain.proceed(bufferedRequest)
        val bodyPreview = peekBodySafe(response)

        if (isNotCloudflare(response, bodyPreview)) {
            return response
        }

        Timber.d("CF: Challenge detected. URL: ${bufferedRequest.url}")
        Timber.e(
            "CF: challenge resp code=${response.code} cf-mitigated=${response.header("cf-mitigated")} " +
                "server=${response.header("Server")} bodyHead=${bodyPreview.take(160).replace("\n", " ")}"
        )

        response.close()

        val hostLock = hostLocks.getOrPut(host) { ReentrantLock() }
        return try {
            hostLock.withLock {
                // Re-check browser cooldown reset inside lock.
                if (CloudflareBypassSignal.consumeCooldownReset(host)) {
                    cooldownUntil.remove(host)
                    manualAttempts.remove(host)
                    resolvedDomains[host] = true
                }

                // PENTING: cf_clearance terikat ke User-Agent + IP address (+ TLS/H2 fingerprint)
                // saat challenge diselesaikan di GeckoView.
                val userAgent = browserChallengeHandler.defaultUserAgent()

                val existingCookieHeader = cookieJar.formatCookieHeader(siteHttpUrl)
                if (resolvedDomains.containsKey(host) || existingCookieHeader.contains("cf_clearance")) {
                    if (!isGeckoTransportHost(host)) {
                        Timber.d("CF: cf_clearance cached for $host, trying direct OkHttp retry")
                        val retryRequest = bufferedRequest.newBuilder()
                            .header("Cookie", existingCookieHeader)
                            .header("User-Agent", userAgent)
                            .header("Cache-Control", "no-store")
                            .build()
                        connectionPool.evictAll()
                        val retryResponse = chain.proceed(retryRequest)
                        if (isNotCloudflare(retryResponse, peekBodySafe(retryResponse))) {
                            return@withLock retryResponse
                        }
                        retryResponse.close()
                    }

                    // OkHttp may be rejected due to TLS/HTTP2 fingerprint mismatch even with a valid
                    // GeckoView cf_clearance. Try GeckoWebExecutor before clearing any cookies!
                    val geckoRetry = tryFetchViaGecko(bufferedRequest, bufferedBodyBytes)
                    if (geckoRetry != null) {
                        if (isNotCloudflare(geckoRetry, peekBodySafe(geckoRetry))) {
                            Timber.d("CF: GeckoWebExecutor succeeded for $host (switching host to Gecko transport)")
                            markGeckoTransportHost(host)
                            resolvedDomains[host] = true
                            manualAttempts.remove(host)
                            cooldownUntil.remove(host)
                            return@withLock geckoRetry
                        }
                        geckoRetry.close()
                    }

                    resolvedDomains.remove(host)
                    clearGeckoTransportHost(host)
                    browserChallengeHandler.clearHostStorage(siteUrl)
                }

                proceedWithBypass(chain, bufferedRequest, bufferedBodyBytes, siteUrl, host, userAgent)
            }
        } catch (e: Exception) {
            val isCanceled = e is IOException && e.message?.contains("Canceled", ignoreCase = true) == true
            if (e is CloudfareVerificationBypassFailedException || isCanceled) {
                manualAttempts.remove(host)
            }
            if (e is CloudfareVerificationBypassFailedException && !isOnCooldown(host)) {
                cooldownUntil[host] = System.currentTimeMillis() + TERMINAL_COOLDOWN_MS
                Timber.d("CF: $host terminal cooldown ${TERMINAL_COOLDOWN_MS / 1000}s (bypass failed)")
            }
            throw e
        }
    }

    private fun proceedWithBypass(
        chain: Interceptor.Chain,
        originalRequest: Request,
        bufferedBodyBytes: ByteArray?,
        siteUrl: String,
        host: String,
        userAgent: String
    ): Response {
        val referer = originalRequest.header("Referer")
        val browserUrl = when {
            siteUrl.contains("/api/") && !referer.isNullOrEmpty() -> referer
            else -> siteUrl
        }
        val siteHttpUrl = originalRequest.url

        if (isOnCooldown(host)) {
            Timber.d("CF: $host on cooldown, failing fast without GeckoView")
            throw CloudfareVerificationBypassFailedException()
        }

        val autoConfirmed = runBlocking {
            browserChallengeHandler.resolveAutomatic(
                url = browserUrl,
                timeoutMs = 15_000L,
                isIpBlockedUrl = { current ->
                    IP_BLOCKED_URL_MARKERS.any { current.contains(it, ignoreCase = true) }
                },
                probeIsClear = { url, cookieHeader, ua ->
                    probeIsClear(url, cookieHeader, ua)
                }
            )
        }

        if (autoConfirmed) {
            if (!isGeckoTransportHost(host)) {
                val firstCookies = cookieJar.formatCookieHeader(siteHttpUrl)
                val firstRetryRequest = originalRequest.newBuilder()
                    .header("Cookie", firstCookies)
                    .header("User-Agent", userAgent)
                    .header("Cache-Control", "no-store")
                    .build()

                connectionPool.evictAll()
                val firstRetryResponse = chain.proceed(firstRetryRequest)

                if (isNotCloudflare(firstRetryResponse, peekBodySafe(firstRetryResponse))) {
                    resolvedDomains[host] = true
                    manualAttempts.remove(host)
                    cooldownUntil.remove(host)
                    CloudflareBypassSignal.notifyBypassCompleted(host)
                    CloudflareBypassSignal.notifyBypassFinished(host)
                    return firstRetryResponse
                }

                firstRetryResponse.close()
            }

            val geckoAutoResponse = tryFetchViaGecko(originalRequest, bufferedBodyBytes)
            if (geckoAutoResponse != null) {
                if (isNotCloudflare(geckoAutoResponse, peekBodySafe(geckoAutoResponse))) {
                    markGeckoTransportHost(host)
                    resolvedDomains[host] = true
                    manualAttempts.remove(host)
                    cooldownUntil.remove(host)
                    CloudflareBypassSignal.notifyBypassCompleted(host)
                    CloudflareBypassSignal.notifyBypassFinished(host)
                    return geckoAutoResponse
                }
                geckoAutoResponse.close()
            }
        }

        val attempts = manualAttempts.getOrDefault(host, 0)
        if (attempts >= MAX_MANUAL_ATTEMPTS) {
            Timber.e("CF: Max manual attempts ($MAX_MANUAL_ATTEMPTS) reached for $host, giving up")
            manualAttempts.remove(host)
            cooldownUntil.remove(host)
            CloudflareBypassSignal.notifyBypassFinished(host)
            throw CloudfareVerificationBypassFailedException()
        }
        manualAttempts[host] = attempts + 1
        Timber.d("CF: Step 2 - manual attempt ${attempts + 1}/$MAX_MANUAL_ATTEMPTS for $host, browserUrl=$browserUrl")

        manualBypassLock.withLock {
            // Only clear host storage on subsequent manual retries so existing session/login
            // cookies are preserved on the first manual attempt.
            if (attempts > 0) {
                browserChallengeHandler.clearHostStorage(siteUrl)
            }

            runBlocking {
                resolveWithGeckoManual(browserUrl, siteUrl, userAgent)
            }

            val manualHost = browserUrl.toHttpUrlOrNull()?.host ?: host
            if (CloudflareBypassSignal.consumeAbort(manualHost)) {
                Timber.e("CF: Bypass aborted by GeckoView fatal error for $manualHost")
                throw CloudfareVerificationBypassFailedException()
            }
        }

        val finalCookies = cookieJar.formatCookieHeader(siteHttpUrl)
        Timber.d("CF: post-manual ${cookieJar.verifyCookies(siteHttpUrl)}")

        if (!isGeckoTransportHost(host)) {
            val finalRetryRequest = originalRequest.newBuilder()
                .header("Cookie", finalCookies)
                .header("User-Agent", userAgent)
                .header("Cache-Control", "no-store")
                .build()

            connectionPool.evictAll()
            val finalResponse = chain.proceed(finalRetryRequest)

            if (isNotCloudflare(finalResponse, peekBodySafe(finalResponse))) {
                resolvedDomains[host] = true
                manualAttempts.remove(host)
                cooldownUntil.remove(host)
                CloudflareBypassSignal.notifyBypassCompleted(host)
                CloudflareBypassSignal.notifyBypassFinished(host)
                return finalResponse
            }
            finalResponse.close()
        }

        // Fallback to GeckoWebExecutor so sites enforcing NSS TLS/H2 fingerprint matching
        // against cf_clearance still succeed in Reader.
        val geckoManualResponse = tryFetchViaGecko(originalRequest, bufferedBodyBytes)
        if (geckoManualResponse != null) {
            if (isNotCloudflare(geckoManualResponse, peekBodySafe(geckoManualResponse))) {
                markGeckoTransportHost(host)
                resolvedDomains[host] = true
                manualAttempts.remove(host)
                cooldownUntil.remove(host)
                CloudflareBypassSignal.notifyBypassCompleted(host)
                CloudflareBypassSignal.notifyBypassFinished(host)
                return geckoManualResponse
            }
            geckoManualResponse.close()
        }

        if (finalCookies.contains("cf_clearance")) {
            cooldownUntil[host] = System.currentTimeMillis() + COOLDOWN_MS
            Timber.d("CF: $host cooldown ${COOLDOWN_MS / 1000}s (cookie present but retry still challenged)")
        }
        CloudflareBypassSignal.notifyBypassFinished(host)
        throw CloudfareVerificationBypassFailedException()
    }

    private val STATIC_EXTENSIONS = setOf("js", "css", "png", "jpg", "svg", "woff", "woff2", "ttf", "ico", "webp", "json", "txt", "lua")

    private fun isStaticRequest(request: Request): Boolean {
        val pathExt = request.url.pathSegments.lastOrNull()
            ?.substringAfterLast('.', "")?.lowercase()
        return pathExt != null && pathExt in STATIC_EXTENSIONS
    }

    private fun isNotCloudflare(response: Response, body: String, skipStatic: Boolean = true): Boolean {
        return isNotCloudflareParts(
            host = response.request.url.host,
            pathExt = response.request.url.pathSegments.lastOrNull()?.substringAfterLast('.', "")?.lowercase(),
            code = response.code,
            cfMitigated = response.header("cf-mitigated"),
            serverHeader = response.header("Server"),
            body = body,
            skipStatic = skipStatic,
        )
    }

    private fun isNotCloudflareParts(
        host: String,
        pathExt: String?,
        code: Int,
        cfMitigated: String?,
        serverHeader: String?,
        body: String,
        skipStatic: Boolean = true,
    ): Boolean {
        if (skipStatic && pathExt != null && pathExt in STATIC_EXTENSIONS) return true

        if (CLOUDFLARE_WHITELIST.any { host.contains(it) }) return true

        val domainOptions = LuaCfOptionsRegistry.getForHost(host)
        if (domainOptions?.whitelist == true) return true

        if (cfMitigated == "challenge") return false

        val ignoredMarkers = domainOptions?.ignoreMarkers ?: emptySet()
        val activeMarkers = ALL_CF_MARKERS.filter { it !in ignoredMarkers }

        val hasMarkers = activeMarkers.any { body.contains(it, ignoreCase = true) }
        val isCfServer = serverHeader?.let {
            it.contains("cloudflare", true) || it.contains("ddos-guard", true)
        } == true

        val isCf = when {
            code == 200 -> hasMarkers && isCfServer
            code in ERROR_CODES -> hasMarkers && isCfServer
            else -> false
        }
        if (isCf) {
            val foundMarkers = activeMarkers.filter { body.contains(it, ignoreCase = true) }
            Timber.e("CF triggered: code=$code isCfServer=$isCfServer foundMarkers=$foundMarkers")
        }
        if (isCf) return false

        val triggerMarkers = domainOptions?.triggerMarkers ?: emptySet()
        if (triggerMarkers.isNotEmpty()) {
            val foundTriggers = triggerMarkers.filter { body.contains(it, ignoreCase = true) }
            if (foundTriggers.isNotEmpty()) {
                Timber.e("CF triggered (custom markers): code=$code foundTriggers=$foundTriggers")
                return false
            }
        }

        return true
    }

    private suspend fun resolveWithGeckoManual(
        browserUrl: String,
        siteUrl: String,
        userAgent: String
    ) {
        while (CloudflareBypassSignal.channel.tryReceive().isSuccess) {}
        browserUrl.toHttpUrlOrNull()?.host?.let(CloudflareBypassSignal::clearAbort)

        browserChallengeHandler.launchManualChallenge(browserUrl)

        val siteHttpUrl = siteUrl.toHttpUrlOrNull()
        val probeConfirmed = withTimeoutOrNull(MANUAL_TIMEOUT) {
            coroutineScope {
                val signalJob = launch { CloudflareBypassSignal.channel.receive() }
                val cookieJob = launch {
                    while (isActive) {
                        delay(1500)
                        if (siteHttpUrl != null && cookieJar.hasCfClearance(siteHttpUrl)) {
                            val cookieHeader = cookieJar.formatCookieHeader(siteHttpUrl)
                            if (probeIsClear(siteUrl, cookieHeader, userAgent)) {
                                Timber.d("CF: Manual GeckoView bypass confirmed by probe")
                                break
                            }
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

        if (!probeConfirmed) {
            Timber.d("CF: Manual bypass timed out after ${MANUAL_TIMEOUT.inWholeSeconds}s")
            browserUrl.toHttpUrlOrNull()?.host
                ?.let { CloudflareBypassSignal.notifyBypassFinished(it) }
        }
    }

    private fun peekBodySafe(response: Response): String {
        return try { response.peekBody(65536).string() } catch (e: Exception) { "" }
    }

    private val probeClient = OkHttpClientFactory
        .create(ImpersonatorFactory.firefoxAndroid())
        .newHttpClient()
        .newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private suspend fun probeIsClear(url: String, cookies: String, userAgent: String): Boolean {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .apply { if (cookies.isNotBlank()) header("Cookie", cookies) }
            .build()
        val okHttpClear = suspendCancellableCoroutine { cont ->
            val call = probeClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Timber.d("CF: probe failed for $url: ${e.message}")
                    cont.resume(false)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        cont.resume(isNotCloudflare(response, peekBodySafe(response), skipStatic = false))
                    }
                }
            })
        }
        if (okHttpClear) return true

        // Fallback probe via GeckoWebExecutor when cf_clearance is present: Cloudflare zones
        // that bind cf_clearance to Gecko's TLS/HTTP2 fingerprint reject probeClient (OkHttp)
        // even though Gecko itself succeeds.
        val httpUrl = url.toHttpUrlOrNull() ?: return false
        if (!cookieJar.hasCfClearance(httpUrl)) return false

        val geckoResp = browserChallengeHandler.fetchViaGecko(
            url = url,
            method = "GET",
            headers = mapOf("User-Agent" to userAgent),
        ) ?: return false

        val bodyPreview = String(
            geckoResp.body,
            0,
            minOf(geckoResp.body.size, 65536),
            StandardCharsets.UTF_8,
        )
        val headerLookup = { name: String ->
            geckoResp.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        }
        val finalHost = geckoResp.uri.toHttpUrlOrNull()?.host ?: httpUrl.host
        val geckoClear = isNotCloudflareParts(
            host = finalHost,
            pathExt = null,
            code = geckoResp.statusCode,
            cfMitigated = headerLookup("cf-mitigated"),
            serverHeader = headerLookup("Server"),
            body = bodyPreview,
            skipStatic = false,
        )
        if (geckoClear) {
            markGeckoTransportHost(httpUrl.host)
        }
        return geckoClear
    }

    private fun tryFetchViaGecko(
        request: Request,
        bufferedBodyBytes: ByteArray?,
    ): Response? {
        val url = request.url.toString()
        val hasSsrfTag = request.tag(LuaSsrfTag::class.java) != null
        if (hasSsrfTag && !SsrfGuard.isSafeUrl(url)) {
            throw IOException("SSRF blocked: private/loopback address not allowed ($url)")
        }

        val skipHeaders = setOf("host", "connection", "content-length", "cookie", "accept-encoding", "user-agent")
        val forwardHeaders = LinkedHashMap<String, String>()
        for (i in 0 until request.headers.size) {
            val name = request.headers.name(i)
            if (name.lowercase() !in skipHeaders) {
                forwardHeaders[name] = request.headers.value(i)
            }
        }

        val geckoResp: GeckoFetchResponse = runBlocking {
            browserChallengeHandler.fetchViaGecko(
                url = url,
                method = request.method,
                headers = forwardHeaders,
                body = bufferedBodyBytes,
                followRedirects = true,
            )
        } ?: return null

        if (geckoResp.statusCode !in 100..599) {
            Timber.w("CF: GeckoWebExecutor returned invalid statusCode=%d for %s", geckoResp.statusCode, url)
            return null
        }

        val finalUri = geckoResp.uri.takeIf { it.isNotBlank() } ?: url
        if (hasSsrfTag && !SsrfGuard.isSafeUrl(finalUri)) {
            throw IOException("SSRF blocked redirect: private/loopback address not allowed ($finalUri)")
        }

        // GeckoWebExecutor returns already-decompressed bytes, so strip Content-Encoding and
        // Content-Length to prevent DecodeResponseInterceptor from decompressing a second time.
        val stripResponseHeaders = setOf("content-encoding", "content-length", "transfer-encoding")
        val headersBuilder = Headers.Builder()
        var contentTypeHeader: String? = null
        geckoResp.headers.forEach { (k, v) ->
            val lower = k.lowercase()
            if (lower == "content-type") contentTypeHeader = v
            if (lower !in stripResponseHeaders) {
                headersBuilder.addUnsafeNonAscii(k, v)
            }
        }

        val mediaType = contentTypeHeader?.toMediaTypeOrNull()
        val finalRequest = finalUri.toHttpUrlOrNull()?.let { parsed ->
            request.newBuilder().url(parsed).build()
        } ?: request

        return Response.Builder()
            .request(finalRequest)
            .protocol(Protocol.HTTP_2)
            .code(geckoResp.statusCode)
            .message(if (geckoResp.statusCode in 200..299) "OK" else "HTTP ${geckoResp.statusCode}")
            .headers(headersBuilder.build())
            .body(geckoResp.body.toResponseBody(mediaType))
            .build()
    }
}
