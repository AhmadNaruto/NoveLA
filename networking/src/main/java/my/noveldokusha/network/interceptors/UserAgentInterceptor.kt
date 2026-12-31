package my.noveldokusha.network.interceptors

import my.noveldokusha.core.appPreferences.AppPreferences
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

// Выносим константу ВНЕ класса.
// Теперь это топовая переменная уровня пакета.
//const val GLOBAL_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
//const val GLOBAL_USER_AGENT = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.6167.164 Mobile Safari/537.36"
const val GLOBAL_USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/154.0.0.0 Mobile Safari/537.36"

private val WEBVIEW_WV_MARKER = Regex(""";\s*wv\b""", RegexOption.IGNORE_CASE)

/**
 * Rejects blank, non-ASCII, or raw Android WebView (`; wv`) User-Agent strings so WebView's
 * default UA never leaks onto OkHttp requests.
 */
fun sanitizeUserAgent(candidate: String?): String? {
    val trimmed = candidate?.trim() ?: return null
    if (trimmed.isEmpty() || !trimmed.all { it.code in 0..127 }) return null
    if (WEBVIEW_WV_MARKER.containsMatchIn(trimmed)) return null
    return trimmed
}

/**
 * Возвращает эффективный User-Agent: кастомный из настроек, если задан и валиден,
 * иначе — [GLOBAL_USER_AGENT] по умолчанию.
 */
fun resolveUserAgent(appPreferences: AppPreferences): String =
    sanitizeUserAgent(appPreferences.SCRAPER_USER_AGENT.value) ?: GLOBAL_USER_AGENT

/**
 * Resolves the single authoritative User-Agent for a request/host end-to-end across OkHttp,
 * headless/manual WebView challenge solvers, and fallback probes.
 */
fun resolveEffectiveUserAgent(
    request: Request?,
    host: String?,
    appPreferences: AppPreferences,
): String {
    sanitizeUserAgent(request?.header("User-Agent"))?.let { return it }

    val tag = request?.tag(String::class.java)
    if (tag != null && tag.startsWith("source:")) {
        val sourceId = tag.removePrefix("source:")
        PluginUARegistry.getPreset(sourceId)
            ?.let { UAPresets.resolve(it) }
            ?.let(::sanitizeUserAgent)
            ?.let { return it }
    }

    if (!host.isNullOrBlank()) {
        PluginUARegistry.getPresetForHost(host)
            ?.let { UAPresets.resolve(it) }
            ?.let(::sanitizeUserAgent)
            ?.let { return it }
    }

    return resolveUserAgent(appPreferences)
}

class UserAgentInterceptor(private val appPreferences: AppPreferences) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val existing = request.header("User-Agent")
        if (existing != null && sanitizeUserAgent(existing) != null) {
            return chain.proceed(request)
        }

        // 1. По тегу source:<id> (Lua http_get, bookChapter, etc.)
        val tag = request.tag(String::class.java)
        if (tag != null && tag.startsWith("source:")) {
            val sourceId = tag.removePrefix("source:")
            val presetName = PluginUARegistry.getPreset(sourceId)
            Timber.d("intercept: tag=$tag sourceId=$sourceId presetName=$presetName")
            if (presetName != null) {
                val presetUA = sanitizeUserAgent(UAPresets.resolve(presetName))
                Timber.d("intercept: resolved presetUA=$presetUA")
                if (presetUA != null) {
                    return chain.proceed(
                        request.newBuilder().header("User-Agent", presetUA).build()
                    )
                }
            }
        }

        // 2. По хосту (Coil-картинки, нетэгированные запросы к picture.readfrom.net и т.п.)
        if (tag == null) {
            val presetName = PluginUARegistry.getPresetForHost(request.url.host)
            if (presetName != null) {
                val presetUA = sanitizeUserAgent(UAPresets.resolve(presetName))
                Timber.d("intercept: host=${request.url.host} presetName=$presetName presetUA=$presetUA")
                if (presetUA != null) {
                    return chain.proceed(
                        request.newBuilder().header("User-Agent", presetUA).build()
                    )
                }
            }
        }

        Timber.d("intercept: no tag or no preset, fallback to default UA")
        val userAgent = resolveUserAgent(appPreferences)
        return chain.proceed(
            request.newBuilder()
                .header("User-Agent", userAgent)
                .build()
        )
    }
}