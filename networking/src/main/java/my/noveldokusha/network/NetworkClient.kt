package my.noveldokusha.network

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import my.noveldokusha.core.AppCacheConfig
import my.noveldokusha.core.AppInternalState
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.network.interceptors.ChromeHeadersInterceptor
import my.noveldokusha.network.interceptors.CloudFareVerificationInterceptor
import my.noveldokusha.network.interceptors.BudgetedCall
import my.noveldokusha.network.interceptors.DecodeResponseInterceptor
import my.noveldokusha.network.interceptors.ServerErrorRetryInterceptor
import my.noveldokusha.network.interceptors.UserAgentInterceptor
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

interface NetworkClient {
    val cookieJar: okhttp3.CookieJar
    suspend fun call(request: Request.Builder, followRedirects: Boolean = true): Response

    /**
     * Запрос с явным бюджетом в миллисекундах: ровно одна попытка (без цикла
     * ретраев, который умножил бы бюджет на своё число), нативные таймауты
     * OkHttp на фазы connect/read/write + общий callTimeout = timeoutMs.
     * Отдельный метод, а не параметр call(): сигнатура call() не меняется
     * для существующих вызывающих.
     * Дефолтная реализация игнорирует бюджет и делегирует в call() —
     * бюджет поддерживает ScraperNetworkClient.
     */
    suspend fun callWithTimeout(request: Request.Builder, timeoutMs: Long, followRedirects: Boolean): Response =
        call(request, followRedirects)
    suspend fun get(url: String): Response
    suspend fun getWithHeaders(url: String, headers: Map<String, String>): Response
    suspend fun get(url: Uri.Builder): Response
}

@Singleton
class ScraperNetworkClient @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val appInternalState: AppInternalState,
    private val appPreferences: AppPreferences,
    override val cookieJar: GeckoCookieJar,
    private val browserChallengeHandler: BrowserChallengeHandler,
) : NetworkClient {

    private val cacheDir = File(appContext.cacheDir, AppCacheConfig.NETWORK_CACHE_DIR)
    private val cacheSize = AppCacheConfig.NETWORK_CACHE_BYTES

    private val okhttpLoggingInterceptor = createLoggingInterceptor()

    // Общий пул: CloudFareVerificationInterceptor эвиктит его (evictAll) перед
    // ретраями, чтобы не переиспользовать соединение, отравленное челленджем.
    // Тот же пул использует и call() для своих ретраев — единая точка очистки.
    private val cfConnectionPool = ConnectionPool(15, 5, TimeUnit.MINUTES)

    // Жёсткий потолок на один вызов call(): запас, чтобы UI-триггеры не
    // зависали при каскаде неудач (п.8). Поднят выше бюджета CF-обхода в
    // CloudFareVerificationInterceptor (auto 15с + manual 35с = до 50с):
    // иначе глобальный withTimeout режет CF-челлендж в WebView ровно на 30с,
    // до того как cf_clearance будет готов. Per-attempt OkHttp-таймауты всё
    // ещё быстро роняют дохлые коннекты на обычных запросах; CF-интерцептор
    // сам не висит дольше ~50с, поэтому 90с — безопасный потолок, не бесконечность.
    private val TOTAL_TIMEOUT_MS = 90_000L

    // Асимметричные таймауты по попыткам: 3 попытки (3с + 5с + 15с) вместо 5,
    // чтобы быстрее отбрасывать зависшие коннекты без лишнего наслоения ретраев.
    private val attemptTimeoutsMs = longArrayOf(3_000, 5_000, 15_000)

    // Jitter перед ретраем (0–400мс): разносит во времени повторы параллельных
    // запросов (каталог + обложки), упавших одновременно на одном CF-edge,
    // чтобы не бить по edge синхронно (thundering herd). Не влияет на шанс
    // успеха одной попытки — только сглаживает нагрузку во времени.
    private val retryJitterMs = 400L

    // DoH-резолвер с фолбэком на системный DNS: если DoH-эндпоинт
    // недоступен (заблокирован сетью/провайдером/файрволом), запросы не
    // падают массово с DNS-ошибкой, а резолвятся системным резолвером.
    private val dnsOverHttps = DnsOverHttps()
    private val fallbackDns = Dns { hostname ->
        try {
            dnsOverHttps.lookup(hostname)
        } catch (e: Exception) {
            Dns.SYSTEM.lookup(hostname)
        }
    }

    // Единый OkHttp-клиент для ВСЕГО (скрапер, переводчики, картинки).
    // Без per-host пулов и без форса HTTP/1.1 — они ломали evictAll CF-интерцептора
    // (evictAll чистил не тот пул) и возвращали Socket is closed на h1.
    private fun baseBuilder(): OkHttpClient.Builder {
        return OkHttpClient.Builder()
            .apply {
                if (appInternalState.isDebugMode) {
                    okhttpLoggingInterceptor?.let { addInterceptor(it) }
                }
                // WAJIB memakai GeckoSession.getDefaultUserAgent() agar sama dengan GeckoView.
                // Cloudflare mengikat cookie cf_clearance ke User-Agent + IP address; jika UA
                // atau IP berubah antara GeckoView dan OkHttp, cf_clearance menjadi tidak valid.
                addInterceptor(
                    UserAgentInterceptor(
                        appPreferences = appPreferences,
                        defaultUserAgentProvider = { browserChallengeHandler.defaultUserAgent() },
                        hasCfClearanceForUrl = { url -> cookieJar.hasCfClearance(url) },
                    )
                )
                addInterceptor(DecodeResponseInterceptor())
                addInterceptor(ServerErrorRetryInterceptor())
                addInterceptor(
                    CloudFareVerificationInterceptor(
                        appPreferences = appPreferences,
                        connectionPool = cfConnectionPool,
                        cookieJar = cookieJar,
                        browserChallengeHandler = browserChallengeHandler,
                    )
                )
                // Chrome-like header set/order on the wire (runs after BridgeInterceptor)
                addNetworkInterceptor(ChromeHeadersInterceptor())
                // Enforce SSRF protection on every redirect hop and post-DNS connection for Lua plugins
                addNetworkInterceptor { chain ->
                    val req = chain.request()
                    if (req.tag(LuaSsrfTag::class.java) != null) {
                        val scheme = req.url.scheme.lowercase(Locale.ROOT)
                        if (scheme != "http" && scheme != "https") {
                            throw IOException("SSRF blocked: unsupported scheme ($scheme)")
                        }
                        val socketAddr = chain.connection()?.route()?.socketAddress?.address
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
                dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
                cookieJar(cookieJar)
                cache(Cache(cacheDir, cacheSize))
                // Таймауты 10с: edge (Cloudflare) интермиттирующе сбрасывает h2-стримы
                // (RST CANCEL) и тихо столлит соединения. Ретрай в call() подхватывает
                // сбой на свежем соединении (evictAll), поэтому короткий таймаут не вредит.
                connectTimeout(10, TimeUnit.SECONDS)
                readTimeout(10, TimeUnit.SECONDS)
                writeTimeout(10, TimeUnit.SECONDS)
                dns(fallbackDns)
            }
    }

    val client: OkHttpClient by lazy {
        baseBuilder().connectionPool(cfConnectionPool).build()
    }

    // Отдельный клиент с follow-redirects — готовый, без newBuilder() на каждый
    // вызов (п.5). Делит тот же cfConnectionPool, так что evictAll работает
    // единообразно с обычным client.
    val clientWithRedirects: OkHttpClient by lazy {
        baseBuilder()
            .connectionPool(cfConnectionPool)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    // Без follow-redirects: вызывающий обязан увидеть raw 3xx и его Location
    // (Lua-плагины, резолвящие хостеров по редиректу). client/clientWithRedirects
    // не трогаем — их поведение зависит от внешних потребителей (переводчики).
    val clientNoRedirects: OkHttpClient by lazy {
        baseBuilder()
            .connectionPool(cfConnectionPool)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    // Предсобранные неизменяемые клиенты на каждый таймаут попытки:
    // избавляемся от newBuilder()...build() на каждый сетевой запрос.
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

    // Ограниченный кэш клиентов для callWithTimeout: ключ положителен для redirects=true, отрицателен иначе.
    private val budgetClients = ConcurrentHashMap<Long, OkHttpClient>()

    override suspend fun call(request: Request.Builder, followRedirects: Boolean): Response {
        val built = request.build()
        val attemptClients = if (followRedirects) redirectAttemptClients else noRedirectAttemptClients
        // Тело отдаём сырым вызывающему — буферизация здесь удваивала бы память
        // на горячем пути загрузки картинок (caller читает body повторно). Ретрай
        // ловит сетевые/таймаут-сбои уровня соединения; сбой дочитки тела
        // (RST CANCEL на h2-edge) всплывёт в caller'е как ошибка — приемлемо.
        // Только идемпотентный GET — не дублируем POST.
        //
        // Таймауты попытки — OkHttp-native (connect/read/write), НЕ корутинный
        // withTimeout. Иначе withTimeout убивал бы всю попытку ровно через 3с —
        // включая обработку интерцепторов. CloudFareVerificationInterceptor
        // решает Turnstile-челлендж в WebView ~8с: это локальная обработка, а не
        // сетевая операция, поэтому OkHttp-таймауты её не трогают и челлендж
        // успевает пройти (п.3 + корректный обход CF).
        var lastException: Exception? = null
        var result: Response? = null
        withTimeout(TOTAL_TIMEOUT_MS) { // жёсткий потолок на весь цикл ретраев (п.8)
            for (attemptClient in attemptClients) {
                var response: Response? = null
                try {
                    response = attemptClient.call(built.newBuilder())
                    result = response
                    return@withTimeout
                } catch (e: CancellationException) {
                    // Внешняя отмена (навигация, уничтожение скоупа) — пробрасываем.
                    response?.close()
                    throw e
                } catch (e: Exception) {
                    response?.close()
                    // Собственный таймаут попытки (SocketTimeout) или сетевой сбой
                    // (RST CANCEL/reset) — ретраим только GET, не сбрасывая чужие соединения в пуле.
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
        // Бюджет задан: одна попытка и нативные таймауты OkHttp = timeoutMs.
        // Без ретраев — их серия умножила бы бюджет и провалила
        // быструю пробу живости ссылки. Ретраи ServerErrorRetryInterceptor тоже
        // выключены: запрос помечается тегом BudgetedCall, интерсептор отдаёт его
        // одним chain.proceed — иначе Thread.sleep-бэкофф (500..4000мс × попытки)
        // шёл уже после отмены вызова и растягивал вызов далеко за бюджет.
        // callTimeout режет весь вызов целиком (DNS+connect+редиректы+чтение
        // тела), а не только отдельные фазы.
        if (timeoutMs <= 0) return call(request, followRedirects)
        // Тег ставим ДО build(): он переживает built.newBuilder() внутри этого
        // метода (OkHttp копирует tags) и доходит до интерсептора в сети.
        request.tag(BudgetedCall::class.java, BudgetedCall)
        val built = request.build()
        val cacheKey = if (followRedirects) timeoutMs else -timeoutMs
        if (budgetClients.size > 16) budgetClients.clear()
        val budgetClient = budgetClients.getOrPut(cacheKey) {
            val baseClient = if (followRedirects) clientWithRedirects else clientNoRedirects
            baseClient.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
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
}


