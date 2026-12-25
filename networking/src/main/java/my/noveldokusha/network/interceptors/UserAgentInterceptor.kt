package my.noveldokusha.network.interceptors

import android.content.Context
import android.webkit.WebSettings
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.network.cloudflare.WebViewUserAgentHelper
import okhttp3.Interceptor
import okhttp3.Response
import timber.log.Timber

// Fallback UA when WebSettings.getDefaultUserAgent is unavailable (e.g. unit tests or broken WebView).
const val GLOBAL_USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Mobile Safari/537.36"

@Volatile
private var cachedDeviceUserAgent: String? = null

private fun resolveDeviceWebViewUserAgent(context: Context): String? {
    cachedDeviceUserAgent?.let { return it }
    return try {
        // Normalize WebView default UA (strip "; wv)" and "Version/4.0 ") while keeping
        // the exact Chromium engine version, platform, and Mobile marker.
        WebViewUserAgentHelper.normalize(WebSettings.getDefaultUserAgent(context))
            .takeIf { it.isNotBlank() && it.isAscii() }
            ?.also { cachedDeviceUserAgent = it }
    } catch (e: Exception) {
        Timber.w(e, "Failed to read default WebView User-Agent")
        null
    }
}

/**
 * Возвращает эффективный User-Agent: кастомный из настроек, если задан и валиден,
 * иначе — реальный User-Agent системного WebView (без `; wv`), или [GLOBAL_USER_AGENT].
 */
fun resolveUserAgent(appPreferences: AppPreferences, context: Context? = null): String {
    val custom = appPreferences.SCRAPER_USER_AGENT.value
    if (custom.isNotBlank() && custom.isAscii()) return custom
    if (context != null) {
        resolveDeviceWebViewUserAgent(context)?.let { return it }
    }
    return cachedDeviceUserAgent ?: GLOBAL_USER_AGENT
}

private fun String.isAscii(): Boolean = all { it.code in 0..127 }

class UserAgentInterceptor(
    private val appPreferences: AppPreferences,
    private val appContext: Context? = null,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header("User-Agent") != null) return chain.proceed(request)

        // 1. По тегу source:<id> (Lua http_get, bookChapter, etc.)
        val tag = request.tag(String::class.java)
        if (tag != null && tag.startsWith("source:")) {
            val sourceId = tag.removePrefix("source:")
            val presetName = PluginUARegistry.getPreset(sourceId)
            Timber.d("intercept: tag=$tag sourceId=$sourceId presetName=$presetName")
            if (presetName != null) {
                val presetUA = UAPresets.resolve(presetName)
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
                val presetUA = UAPresets.resolve(presetName)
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