package my.noveldokusha.network

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import my.noveldokusha.core.AppCacheConfig
import my.noveldokusha.core.AppInternalState
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.network.interceptors.BudgetedCall
import my.noveldokusha.network.interceptors.ChromeHeadersInterceptor
import my.noveldokusha.network.interceptors.CloudFareVerificationInterceptor
import my.noveldokusha.network.interceptors.DecodeResponseInterceptor
import my.noveldokusha.network.interceptors.FamilyAwareDns
import my.noveldokusha.network.interceptors.HostAddressFamilyTracker
import my.noveldokusha.network.interceptors.ServerErrorRetryInterceptor
import my.noveldokusha.network.interceptors.UserAgentInterceptor
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

interface NetworkClient {
    val cookieJar: okhttp3.CookieJar
    suspend fun call(request: Request.Builder, followRedirects: Boolean = true): Response

    /**
     * Запрос с явным бюджетом в миллисекундах: ровно одна попытка (без цикла
     * ретраев, который умножил бы бюджет на своё число), нативные таймауты
     * OkHttp на фазы connect/read/write + общий callTimeout = timeoutMs.
     */
    suspend fun callWithTimeout(request: Request.Builder, timeoutMs: Long, followRedirects: Boolean): Response =
        call(request, followRedirects)

    suspend fun get(url: String): Response
    suspend fun getWithHeaders(url: String, headers: Map<String, String>): Response
    suspend fun get(url: Uri.Builder): Response
    fun clearNetworkCache() {}
}

@Singleton
class ScraperNetworkClient @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val appInternalState: AppInternalState,
    private val appPreferences: AppPreferences
) : NetworkClient {

    private val cacheDir = File(appContext.cacheDir, AppCacheConfig.NETWORK_CACHE_DIR)
    private val cacheSize = AppCacheConfig.NETWORK_CACHE_BYTES
    private val diskCache by lazy { Cache(cacheDir, cacheSize) }

    override val cookieJar = ScraperCookieJar()

    private val okhttpLoggingInterceptor = createLoggingInterceptor()

    // Единый Dispatcher для всех OkHttp-клиентов приложения — без дублирования пулов потоков.
    private val sharedDispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 16
    }

    // Общий пул скрапера: CloudFareVerificationInterceptor эвиктит его (evictAll) перед
    // ретраями, чтобы не переиспользовать соединение, отравленное челленджем.
    private val cfConnectionPool = ConnectionPool(15, 5, TimeUnit.MINUTES)

    // Отдельный пул для API-клиента (переводчики / обновления), чтобы evictAll CF-интерцептора
    // не обрывал/не сбрасывал idle-соединения к Gemini / OpenAI / Google Translate.
    private val apiConnectionPool = ConnectionPool(8, 5, TimeUnit.MINUTES)

    // Потолок на вызов call(): гарантирует, что ручной CF-обход не будет оборван раньше выбранного таймаута.
    private fun totalTimeoutMs(): Long {
        val manualMs = appPreferences.CLOUDFLARE_CHALLENGE_TIMEOUT_SECONDS.value.coerceIn(15, 180) * 1000L
        return maxOf(90_000L, 25_000L + manualMs)
    }

    // Сбалансированные таймауты по попыткам: 6с на 1-ю попытку (хватает для DoH + cold TLS),
    // затем 12с и 20с при сетевом ретрае.
    private val attemptTimeoutsMs = longArrayOf(6_000, 12_000, 20_000)

    private val retryJitterMs = 400L

    private val dnsOverHttps = DnsOverHttps(
        dohModeProvider = { appPreferences.NETWORK_DOH_MODE.value },
        ipv4OnlyProvider = { appPreferences.NETWORK_IPV4_ONLY.value },
        dispatcher = sharedDispatcher,
    )

    private val fallbackDns = FamilyAwareDns(
        delegate = Dns { hostname ->
            try {
                dnsOverHttps.lookup(hostname)
            } catch (e: Exception) {
                Dns.SYSTEM.lookup(hostname)
            }
        },
        ipv4OnlyProvider = { appPreferences.NETWORK_IPV4_ONLY.value },
    )

    private val cloudflareInterceptor by lazy {
        CloudFareVerificationInterceptor(
            appContext = appContext,
            appPreferences = appPreferences,
            connectionPool = cfConnectionPool,
            dns = fallbackDns,
            dispatcher = sharedDispatcher,
        )
    }

    private fun baseBuilder(): OkHttpClient.Builder {
        return OkHttpClient.Builder()
            .apply {
                if (appInternalState.isDebugMode) {
                    okhttpLoggingInterceptor?.let { addInterceptor(it) }
                }
                addInterceptor(UserAgentInterceptor(appPreferences, appContext))
                addInterceptor(DecodeResponseInterceptor())
                // Внутри цепи ретраим только HTTP 429/502/503/504; IOException ретраит внешний цикл call()
                addInterceptor(
                    ServerErrorRetryInterceptor(
                        maxRetries = 2,
                        initialBackoffMs = 400L,
                        retryIoExceptions = false,
                    )
                )
                addInterceptor(cloudflareInterceptor)
                // Chrome-like header set/order on the wire (runs after BridgeInterceptor)
                addNetworkInterceptor(ChromeHeadersInterceptor())
                // Track active IP family per host & enforce SSRF protection on post-DNS connections
                addNetworkInterceptor { chain ->
                    val req = chain.request()
                    val socketAddr = chain.connection()?.route()?.socketAddress?.address
                    HostAddressFamilyTracker.recordConnected(req.url.host, socketAddr)
                    if (req.tag(LuaSsrfTag::class.java) != null) {
                        val scheme = req.url.scheme.lowercase(Locale.ROOT)
                        if (scheme != "http" && scheme != "https") {
                            throw IOException("SSRF blocked: unsupported scheme ($scheme)")
                        }
                        val safe = if (socketAddr != null) {
                            SsrfGuard.isPublicAddress(socketAddr)
                        } else {
                            SsrfGuard.isSafeUrl(req.url.toString())
                        }
                        if (!safe) {
                            throw IOException("SSRF blocked: private/loopback address not allowed (${req.url})")
                        }
                    }
                    chain.proceed(req)
                }
                dispatcher(sharedDispatcher)
                cookieJar(cookieJar)
                cache(diskCache)
                connectTimeout(10, TimeUnit.SECONDS)
                readTimeout(10, TimeUnit.SECONDS)
                writeTimeout(10, TimeUnit.SECONDS)
                dns(fallbackDns)
            }
    }

    val client: OkHttpClient by lazy {
        baseBuilder().connectionPool(cfConnectionPool).build()
    }

    /**
     * Выделенный клиент для API-вызовов (переводчики Gemini/OpenAI/Google):
     * без WebView CookieJar, без фейковых Chrome sec-ch/sec-fetch заголовков
     * и без Cloudflare WebView-интерцептора.
     */
    val apiClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .apply {
                if (appInternalState.isDebugMode) {
                    okhttpLoggingInterceptor?.let { addInterceptor(it) }
                }
            }
            .addInterceptor(DecodeResponseInterceptor())
            .dispatcher(sharedDispatcher)
            .connectionPool(apiConnectionPool)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .dns(fallbackDns)
            .build()
    }

    val clientWithRedirects: OkHttpClient by lazy {
        baseBuilder()
            .connectionPool(cfConnectionPool)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    val clientNoRedirects: OkHttpClient by lazy {
        baseBuilder()
            .connectionPool(cfConnectionPool)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val redirectAttemptClients: List<OkHttpClient> by lazy {
        attemptTimeoutsMs.map { timeoutMs ->
            clientWithRedirects.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
        }
    }

    private val noRedirectAttemptClients: List<OkHttpClient> by lazy {
        attemptTimeoutsMs.map { timeoutMs ->
            clientNoRedirects.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
        }
    }

    // Ограниченный LRU-кэш клиентов для callWithTimeout: ключ положителен для redirects=true, отрицателен иначе.
    private val budgetClients: MutableMap<Long, OkHttpClient> = Collections.synchronizedMap(
        object : LinkedHashMap<Long, OkHttpClient>(MAX_BUDGET_CLIENTS, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, OkHttpClient>?): Boolean =
                size > MAX_BUDGET_CLIENTS
        }
    )

    override fun clearNetworkCache() {
        runCatching { diskCache.evictAll() }.onFailure { Timber.w(it, "Failed to evict OkHttp cache") }
        dnsOverHttps.clearCache()
        HostAddressFamilyTracker.clear()
        cloudflareInterceptor.clearResolvedCache()
        cfConnectionPool.evictAll()
        apiConnectionPool.evictAll()
    }

    override suspend fun call(request: Request.Builder, followRedirects: Boolean): Response {
        val built = request.build()
        val attemptClients = if (followRedirects) redirectAttemptClients else noRedirectAttemptClients
        var lastException: Exception? = null
        var result: Response? = null
        withTimeout(totalTimeoutMs()) {
            for (attemptClient in attemptClients) {
                var response: Response? = null
                try {
                    response = attemptClient.call(built.newBuilder())
                    result = response
                    return@withTimeout
                } catch (e: CancellationException) {
                    response?.close()
                    throw e
                } catch (e: Exception) {
                    response?.close()
                    if ((e is SocketTimeoutException || isRetryable(e)) &&
                        built.method.equals("GET", ignoreCase = true)
                    ) {
                        lastException = e
                        delay(Random.nextLong(0, retryJitterMs + 1))
                    } else {
                        throw e
                    }
                }
            }
        }
        return result ?: throw lastException ?: IllegalStateException("Unreachable retry loop")
    }

    override suspend fun callWithTimeout(request: Request.Builder, timeoutMs: Long, followRedirects: Boolean): Response {
        if (timeoutMs <= 0) return call(request, followRedirects)
        request.tag(BudgetedCall::class.java, BudgetedCall)
        val built = request.build()
        val cacheKey = if (followRedirects) timeoutMs else -timeoutMs
        val budgetClient = synchronized(budgetClients) {
            budgetClients.getOrPut(cacheKey) {
                val baseClient = if (followRedirects) clientWithRedirects else clientNoRedirects
                baseClient.newBuilder()
                    .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .build()
            }
        }
        return budgetClient.call(built.newBuilder())
    }

    private fun isRetryable(e: Throwable): Boolean {
        if (e !is IOException) return false
        if (e is SocketTimeoutException) return true
        val msg = e.message ?: return false
        return msg.contains("CANCEL", ignoreCase = true) || msg.contains("reset", ignoreCase = true)
    }

    override suspend fun get(url: String): Response = call(getRequest(url))
    override suspend fun getWithHeaders(url: String, headers: Map<String, String>): Response {
        val builder = getRequest(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        return call(builder)
    }

    override suspend fun get(url: Uri.Builder): Response = call(getRequest(url.toString()))

    private fun getRequest(url: String): Request.Builder {
        return Request.Builder().url(url).get()
    }

    private companion object {
        private const val MAX_BUDGET_CLIENTS = 16
    }
}
