package my.noveldokusha.network.cloudflare

import android.webkit.CookieManager
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

interface CloudflareCookieStore {
    fun getCookie(url: String): String?
    fun setCookie(url: String, setCookieValue: String)
    fun flush()
}

object WebKitCookieStore : CloudflareCookieStore {
    private fun manager(): CookieManager? = runCatching {
        CookieManager.getInstance().apply { setAcceptCookie(true) }
    }.getOrNull()

    override fun getCookie(url: String): String? = manager()?.getCookie(url)

    override fun setCookie(url: String, setCookieValue: String) {
        manager()?.setCookie(url, setCookieValue)
    }

    override fun flush() {
        manager()?.flush()
    }
}

/**
 * Normalizes and persists Cloudflare cookies (especially `cf_clearance`) with `Path=/`
 * so cookies obtained on `/cdn-cgi/` challenge endpoints are always sent on regular paths.
 */
object CloudflareCookieHelper {

    private val CF_COOKIE_NAMES = setOf("cf_clearance", "__cf_bm", "__cfruid", "cf_chl_rc_m")
    private val COOKIE_METADATA_KEYS = setOf("path", "domain", "expires", "max-age", "secure", "httponly", "samesite")
    private const val DEFAULT_CLEARANCE_TTL_MS = 30 * 60 * 1000L

    fun extractHost(url: String): String? = url.toHttpUrlOrNull()?.host

    fun parseCookiePairs(rawCookieHeader: String?): Map<String, String> {
        if (rawCookieHeader.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        rawCookieHeader.split(";").forEach { segment ->
            val trimmed = segment.trim()
            val eqIndex = trimmed.indexOf('=')
            if (eqIndex > 0) {
                val name = trimmed.substring(0, eqIndex).trim()
                val value = trimmed.substring(eqIndex + 1).trim()
                if (name.isNotEmpty() && name.lowercase(Locale.ROOT) !in COOKIE_METADATA_KEYS) {
                    result[name] = value
                }
            }
        }
        return result
    }

    fun extractCfClearance(rawCookieHeader: String?): String =
        parseCookiePairs(rawCookieHeader)["cf_clearance"].orEmpty()

    fun hasCfClearance(rawCookieHeader: String?): Boolean =
        extractCfClearance(rawCookieHeader).isNotEmpty()

    fun normalizeAndStoreCookies(
        targetUrl: String,
        resultCookies: String? = null,
        store: CloudflareCookieStore = WebKitCookieStore,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val httpUrl = targetUrl.toHttpUrlOrNull() ?: return ""
        val rootUrl = "${httpUrl.scheme}://${httpUrl.host}/"
        val cdnCgiUrl = "${httpUrl.scheme}://${httpUrl.host}/cdn-cgi/"
        val bareDomain = httpUrl.host.removePrefix("www.")

        val mergedPairs = LinkedHashMap<String, String>()
        mergedPairs.putAll(parseCookiePairs(store.getCookie(cdnCgiUrl)))
        mergedPairs.putAll(parseCookiePairs(store.getCookie(targetUrl)))
        mergedPairs.putAll(parseCookiePairs(store.getCookie(rootUrl)))
        mergedPairs.putAll(parseCookiePairs(resultCookies))

        val expiresHeader = formatGmtDate(nowMs + DEFAULT_CLEARANCE_TTL_MS)
        val isHttps = httpUrl.isHttps

        mergedPairs.forEach { (name, value) ->
            if (isCloudflareCookie(name)) {
                val domainCookie = buildSetCookieString(
                    name = name,
                    value = value,
                    domain = ".$bareDomain",
                    path = "/",
                    expires = expiresHeader,
                    secure = isHttps,
                )
                val hostOnlyCookie = buildSetCookieString(
                    name = name,
                    value = value,
                    domain = null,
                    path = "/",
                    expires = expiresHeader,
                    secure = isHttps,
                )
                store.setCookie(rootUrl, domainCookie)
                store.setCookie(rootUrl, hostOnlyCookie)
            }
        }
        store.flush()

        val header = buildCookieHeader(mergedPairs)
        Timber.d(
            "CF-Cookie: normalized %d cookies for %s (hasClearance=%s)",
            mergedPairs.size,
            httpUrl.host,
            mergedPairs.containsKey("cf_clearance"),
        )
        return header
    }

    fun getNormalizedCookieHeader(
        targetUrl: String,
        store: CloudflareCookieStore = WebKitCookieStore,
    ): String {
        val httpUrl = targetUrl.toHttpUrlOrNull() ?: return ""
        val rootUrl = "${httpUrl.scheme}://${httpUrl.host}/"
        val cdnCgiUrl = "${httpUrl.scheme}://${httpUrl.host}/cdn-cgi/"

        val pairs = LinkedHashMap<String, String>()
        pairs.putAll(parseCookiePairs(store.getCookie(cdnCgiUrl)))
        pairs.putAll(parseCookiePairs(store.getCookie(rootUrl)))
        pairs.putAll(parseCookiePairs(store.getCookie(targetUrl)))
        return buildCookieHeader(pairs)
    }

    fun clearClearanceCookies(
        targetUrl: String,
        store: CloudflareCookieStore = WebKitCookieStore,
    ) {
        val httpUrl = targetUrl.toHttpUrlOrNull() ?: return
        val host = httpUrl.host
        val rootUrl = "${httpUrl.scheme}://$host/"

        store.setCookie(rootUrl, "cf_clearance=; Max-Age=0; Path=/")
        store.setCookie("${httpUrl.scheme}://$host/cdn-cgi/", "cf_clearance=; Max-Age=0; Path=/cdn-cgi/")

        val parts = host.split('.')
        for (i in 0 until parts.size - 1) {
            val domain = parts.subList(i, parts.size).joinToString(".")
            if (domain.contains('.')) {
                store.setCookie("${httpUrl.scheme}://$domain/", "cf_clearance=; Max-Age=0; Domain=.$domain; Path=/")
                store.setCookie("${httpUrl.scheme}://$domain/", "cf_clearance=; Max-Age=0; Domain=$domain; Path=/")
            }
        }
        store.flush()
    }

    fun isCloudflareCookie(name: String): Boolean =
        name in CF_COOKIE_NAMES || name.startsWith("cf_") || name.startsWith("__cf")

    fun buildCookieHeader(pairs: Map<String, String>): String =
        pairs.entries
            .filter { it.key.isNotBlank() }
            .joinToString("; ") { "${it.key}=${it.value}" }

    fun buildSetCookieString(
        name: String,
        value: String,
        domain: String?,
        path: String,
        expires: String,
        secure: Boolean,
    ): String = buildString {
        append("$name=$value")
        if (!domain.isNullOrBlank()) append("; Domain=$domain")
        append("; Path=$path")
        append("; Expires=$expires")
        if (secure) append("; Secure")
    }

    private fun formatGmtDate(epochMs: Long): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        return fmt.format(Date(epochMs))
    }
}
