package my.noveldokusha.network.cloudflare

import android.webkit.CookieManager
import okhttp3.HttpUrl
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
 * Normalizes, expires, and persists Cloudflare cookies (especially `cf_clearance`) with `Path=/`
 * and full domain/path/partitioned cleanup so stale clearances cannot linger across retries.
 */
object CloudflareCookieHelper {

    private val CF_COOKIE_NAMES = setOf("cf_clearance", "__cf_bm", "__cfruid", "cf_chl_rc_m")
    private val COOKIE_METADATA_KEYS = setOf("path", "domain", "expires", "max-age", "secure", "httponly", "samesite", "partitioned")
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

    fun safeSiteDomain(url: HttpUrl): String {
        runCatching { url.topPrivateDomain() }.getOrNull()?.let { return it }
        val labels = url.host.split('.').filter { it.isNotEmpty() }
        return if (labels.size >= 2) "${labels[labels.size - 2]}.${labels.last()}" else url.host
    }

    fun normalizeAndStoreCookies(
        targetUrl: String,
        resultCookies: String? = null,
        store: CloudflareCookieStore = WebKitCookieStore,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val httpUrl = targetUrl.toHttpUrlOrNull() ?: return ""
        val rootUrl = "${httpUrl.scheme}://${httpUrl.host}/"
        val cdnCgiUrl = "${httpUrl.scheme}://${httpUrl.host}/cdn-cgi/"
        val bareDomain = safeSiteDomain(httpUrl)

        val mergedPairs = LinkedHashMap<String, String>()
        mergedPairs.putAll(parseCookiePairs(store.getCookie(rootUrl)))
        mergedPairs.putAll(parseCookiePairs(store.getCookie(cdnCgiUrl)))
        mergedPairs.putAll(parseCookiePairs(store.getCookie(targetUrl)))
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
        pairs.putAll(parseCookiePairs(store.getCookie(rootUrl)))
        pairs.putAll(parseCookiePairs(store.getCookie(cdnCgiUrl)))
        pairs.putAll(parseCookiePairs(store.getCookie(targetUrl)))
        return buildCookieHeader(pairs)
    }

    /**
     * Removes all cookies matching [cookieNames] (or all present cookies if null) from [targetUrl],
     * expiring host-only cookies, `Path=/`, `/cdn-cgi/`, all parent domains up to `topPrivateDomain`,
     * and HTTPS `SameSite=None; Partitioned` variants, then flushes.
     */
    fun removeCookies(
        targetUrl: HttpUrl,
        cookieNames: List<String>? = null,
        maxAge: Int = 0,
        store: CloudflareCookieStore = WebKitCookieStore,
    ): Int {
        val urlString = targetUrl.toString()
        val rootUrl = "${targetUrl.scheme}://${targetUrl.host}/"
        val cdnCgiUrl = "${targetUrl.scheme}://${targetUrl.host}/cdn-cgi/"
        val rawNames = linkedSetOf<String>()
        listOf(urlString, rootUrl, cdnCgiUrl).forEach { probeUrl ->
            store.getCookie(probeUrl)
                ?.split(";")
                ?.mapNotNull { it.substringBefore("=").trim().takeIf(String::isNotEmpty) }
                ?.let(rawNames::addAll)
        }
        if (rawNames.isEmpty() && cookieNames == null) return 0

        val matching = if (cookieNames != null) {
            val wanted = cookieNames.toSet()
            // Ensure requested CF cookies are expired even if getCookie didn't list a path-scoped entry
            (rawNames.filter { it in wanted } + wanted).distinct()
        } else {
            rawNames.toList()
        }

        val secureAttr = if (targetUrl.isHttps) "; Secure" else ""
        val siteDomain = safeSiteDomain(targetUrl)

        matching.forEach { name ->
            store.setCookie(urlString, "$name=; Max-Age=$maxAge")
            store.setCookie(cdnCgiUrl, "$name=; Max-Age=$maxAge; Path=/cdn-cgi/")

            if (maxAge <= 0) {
                fun expireAllVariants(domainAttr: String) {
                    val base = "$name=; Max-Age=$maxAge; Path=/$secureAttr$domainAttr"
                    store.setCookie(urlString, base)
                    store.setCookie(rootUrl, base)
                    if (targetUrl.isHttps) {
                        val partitioned = "$base; SameSite=None; Partitioned"
                        store.setCookie(urlString, partitioned)
                        store.setCookie(rootUrl, partitioned)
                    }
                }

                expireAllVariants(domainAttr = "")
                var domain = targetUrl.host
                while (true) {
                    expireAllVariants(domainAttr = "; Domain=$domain")
                    expireAllVariants(domainAttr = "; Domain=.$domain")
                    if (domain == siteDomain || '.' !in domain) break
                    domain = domain.substringAfter('.')
                }
            }
        }
        store.flush()
        return matching.size
    }

    fun clearClearanceCookies(
        targetUrl: String,
        store: CloudflareCookieStore = WebKitCookieStore,
    ) {
        val httpUrl = targetUrl.toHttpUrlOrNull() ?: return
        removeCookies(
            targetUrl = httpUrl,
            cookieNames = listOf("cf_clearance"),
            maxAge = 0,
            store = store,
        )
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
