package my.noveldokusha.network.interceptors

import my.noveldokusha.core.appPreferences.AppPreferences
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import timber.log.Timber

// Fallback UA only when GeckoView provider is unavailable (e.g. standalone JVM callers).
const val GLOBAL_USER_AGENT =
    "Mozilla/5.0 (Android 14; Mobile; rv:162.0) Gecko/162.0 Firefox/162.0"

/**
 * Возвращает эффективный User-Agent: кастомный из настроек, если задан и валиден,
 * иначе — [defaultUserAgent] (по умолчанию GeckoView UA / [GLOBAL_USER_AGENT]).
 */
fun resolveUserAgent(
    appPreferences: AppPreferences,
    defaultUserAgent: String = GLOBAL_USER_AGENT,
): String {
    val custom = appPreferences.SCRAPER_USER_AGENT.value
    return if (custom.isNotBlank() && custom.isAscii()) custom else defaultUserAgent
}

private fun String.isAscii(): Boolean = all { it.code in 0..127 }

/**
 * Ensures OkHttp requests carry a User-Agent matching GeckoView (`GeckoSession.getDefaultUserAgent()`).
 *
 * PENTING:
 * `cf_clearance` yang dikeluarkan Cloudflare terikat pada pasangan **User-Agent + IP address**
 * saat challenge diselesaikan di GeckoView. Jika OkHttp mengirim User-Agent berbeda (atau IP
 * perangkat/VPN berubah), Cloudflare akan langsung menganggap `cf_clearance` tidak valid dan
 * mengembalikan 403/challenge lagi. Oleh karena itu, ketika `cf_clearance` aktif untuk host
 * atau saat menggunakan UA default, interceptor ini wajib memakai `GeckoSession.getDefaultUserAgent()`.
 */
class UserAgentInterceptor(
    private val appPreferences: AppPreferences,
    private val defaultUserAgentProvider: () -> String = { GLOBAL_USER_AGENT },
    private val hasCfClearanceForUrl: (HttpUrl) -> Boolean = { false },
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val geckoDefaultUA = defaultUserAgentProvider()

        // If cf_clearance was solved by GeckoView for this URL, force the exact GeckoView
        // User-Agent so plugin presets, request headers, or custom UA overrides never invalidate cf_clearance.
        if (hasCfClearanceForUrl(request.url)) {
            Timber.d("intercept: cf_clearance active for host=%s, enforcing GeckoView UA", request.url.host)
            return chain.proceed(
                request.newBuilder().header("User-Agent", geckoDefaultUA).build()
            )
        }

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

        val userAgent = resolveUserAgent(appPreferences, defaultUserAgent = geckoDefaultUA)
        return chain.proceed(
            request.newBuilder()
                .header("User-Agent", userAgent)
                .build()
        )
    }
}
