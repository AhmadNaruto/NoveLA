package my.noveldokusha.network

import android.webkit.CookieManager
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

class ScraperCookieJar : CookieJar {

    // Ленивая инициализация: CookieManager.getInstance() тянет за собой WebViewFactory
    // (загрузка webviewchromium ~сотни мс). Если делать это в field-инициализаторе,
    // WebView грузится на main при создании ScraperNetworkClient на старте приложения.
    // Лениво — инициализация уходит на первый куки-запрос (IO-поток, вне критического пути).
    // Best-effort: на устройстве со сломанным/отсутствующим WebView не роняем сетевые
    // запросы (раньше ошибка инициализации глоталась в App.onCreate).
    // Кэшируется только успешный результат: единичный сбой инициализации не должен
    // навсегда отключать куки для всех последующих запросов.
    @Volatile
    private var cachedManager: CookieManager? = null
    private val lastFlushAtMs = AtomicLong(0L)

    private fun manager(): CookieManager? {
        cachedManager?.let { return it }
        return synchronized(this) {
            cachedManager?.let { return@synchronized it }
            try {
                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                }.also { cachedManager = it }
            } catch (e: Exception) {
                Timber.e(e, "CookieManager init failed")
                null
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val cm = manager()
        if (cm == null) {
            // Только хост/путь и факт отсутствия менеджера — значения кук не логируем.
            Timber.d("cookies for %s%s: CookieManager unavailable", url.host, url.encodedPath)
            return emptyList()
        }
        // Полный URL нужен чтобы OkHttp проверил path при парсинге куки
        val cookieString = cm.getCookie(url.toString())
        val cookies = cookieString
            ?.split(";")
            ?.mapNotNull { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                Cookie.parse(url, trimmed)
            }
            ?: emptyList()

        // Диагностика пустых кук: только ИМЕНА и количество, никогда значения.
        val names = cookies.joinToString(", ") { it.name }
        Timber.d("cookies for %s%s: count=%d names=[%s]", url.host, url.encodedPath, cookies.size, names)
        return cookies
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val cm = manager() ?: return
        var hasCriticalCookie = false
        val dateFormat = COOKIE_DATE_FORMAT.get()

        cookies.forEach { cookie ->
            if (cookie.name == "cf_clearance" ||
                (cookie.expiresAt != Long.MIN_VALUE && cookie.expiresAt != Long.MAX_VALUE)
            ) {
                hasCriticalCookie = true
            }
            val expiresFormatted = if (
                cookie.expiresAt != Long.MIN_VALUE &&
                cookie.expiresAt != Long.MAX_VALUE &&
                dateFormat != null
            ) {
                dateFormat.format(Date(cookie.expiresAt))
            } else {
                null
            }
            val setCookieString = formatSetCookieHeader(cookie, expiresFormatted)
            val saveUrl = cookieSaveTargetUrl(url, cookie)
            cm.setCookie(saveUrl, setCookieString)
        }

        // Critical/persistent cookies flush immediately; transient ones throttle disk IPC to at most once per 2s.
        val now = System.currentTimeMillis()
        val prev = lastFlushAtMs.get()
        if (hasCriticalCookie || (now - prev) >= FLUSH_THROTTLE_MS) {
            if (lastFlushAtMs.compareAndSet(prev, now) || hasCriticalCookie) {
                lastFlushAtMs.set(now)
                cm.flush()
            }
        }
    }

    internal companion object {
        private const val FLUSH_THROTTLE_MS = 2_000L
        private val COOKIE_DATE_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }
        }

        /**
         * Preserves cookie attributes without turning host-only cookies into domain cookies
         * (RFC 6265: omitting `Domain=` keeps the cookie scoped strictly to the origin host).
         */
        internal fun formatSetCookieHeader(cookie: Cookie, expiresFormatted: String?): String =
            buildString {
                append("${cookie.name}=${cookie.value}")
                if (!cookie.hostOnly && cookie.domain.isNotEmpty()) {
                    append("; Domain=${cookie.domain}")
                }
                append("; Path=${cookie.path}")
                if (expiresFormatted != null) {
                    append("; Expires=$expiresFormatted")
                }
                if (cookie.secure) append("; Secure")
                if (cookie.httpOnly) append("; HttpOnly")
            }

        internal fun cookieSaveTargetUrl(requestUrl: HttpUrl, cookie: Cookie): String =
            if (cookie.hostOnly) "${requestUrl.scheme}://${requestUrl.host}"
            else "${requestUrl.scheme}://${cookie.domain.trimStart('.')}"
    }
}
