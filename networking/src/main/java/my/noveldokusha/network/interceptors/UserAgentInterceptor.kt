package my.noveldokusha.network.interceptors

import android.content.Context
import android.webkit.WebSettings
import my.noveldokusha.core.appPreferences.AppPreferences
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

// Fallback UA when neither custom preference nor device Chromium WebView UA is available.
const val GLOBAL_USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Mobile Safari/537.36"

private val WEBVIEW_WV_MARKER = Regex(""";\s*wv\b""", RegexOption.IGNORE_CASE)
private val WEBVIEW_VERSION_MARKER = Regex("""\bVersion/\S+\s*""")
private val CHROME_VERSION_MARKER = Regex("""\bChrome/\d+""")

@Volatile
private var cachedDeviceChromeUa: String? = null
@Volatile
private var deviceUaResolved = false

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
 * Derives a clean Chrome Mobile User-Agent matching the device's installed System WebView
 * Chromium version (stripping `; wv` and `Version/x.x`), so TLS/JS/UA versions stay aligned.
 */
fun resolveDeviceChromeUserAgent(context: Context?): String? {
    if (context == null) return null
    if (deviceUaResolved) return cachedDeviceChromeUa
    val resolved = runCatching {
        val raw = WebSettings.getDefaultUserAgent(context)
        val cleaned = raw
            .replace(WEBVIEW_WV_MARKER, "")
            .replace(WEBVIEW_VERSION_MARKER, "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        if (CHROME_VERSION_MARKER.containsMatchIn(cleaned)) sanitizeUserAgent(cleaned) else null
    }.getOrNull()
    cachedDeviceChromeUa = resolved
    deviceUaResolved = true
    return resolved
}

/**
 * Возвращает эффективный User-Agent: кастомный из настроек, если задан и валиден,
 * иначе — UA на базе версии WebView устройства или [GLOBAL_USER_AGENT].
 */
fun resolveUserAgent(appPreferences: AppPreferences, context: Context? = null): String =
    sanitizeUserAgent(appPreferences.SCRAPER_USER_AGENT.value)
        ?: resolveDeviceChromeUserAgent(context)
        ?: GLOBAL_USER_AGENT

/**
 * Resolves the single authoritative User-Agent for a request/host end-to-end across OkHttp,
 * headless/manual WebView challenge solvers, and fallback probes.
 */
fun resolveEffectiveUserAgent(
    request: Request?,
    host: String?,
    appPreferences: AppPreferences,
    context: Context? = null,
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

    return resolveUserAgent(appPreferences, context)
}

class UserAgentInterceptor(
    private val appPreferences: AppPreferences,
    private val appContext: Context? = null,
) : Interceptor {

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
        val userAgent = resolveUserAgent(appPreferences, appContext)
        return chain.proceed(
            request.newBuilder()
                .header("User-Agent", userAgent)
                .build()
        )
    }
}
