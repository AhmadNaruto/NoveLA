package my.noveldokusha.network

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import org.json.JSONObject
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory [CookieJar] backed by an atomic snapshot synchronized from GeckoView's
 * built-in WebExtension (`gecko-cookie-bridge`).
 *
 * PENTING (Cloudflare `cf_clearance`):
 * Cookie `cf_clearance` yang dihasilkan GeckoView TERIKAT secara kriptografis pada:
 * 1) **User-Agent** persis milik GeckoView (`GeckoSession.getDefaultUserAgent()`)
 * 2) **IP address** client saat challenge diselesaikan
 * Jangan mengganti User-Agent di OkHttp ke nilai lain dan jangan mengganti jaringan/VPN
 * di tengah sesi, karena Cloudflare akan menolak `cf_clearance` dan memicu loop 403/503.
 */
@Singleton
class GeckoCookieJar @Inject constructor() : CookieJar {

    private val snapshot = AtomicReference<List<Cookie>>(emptyList())

    /**
     * Replaces the current OkHttp cookie snapshot from the WebExtension native message payload:
     * `{ "cookies": [ { "name": ..., "value": ..., "domain": ..., "path": ..., "secure": ..., "httpOnly": ..., "hostOnly": ..., "expirationDate": ... } ] }`.
     */
    fun replaceFromExtension(payload: JSONObject) {
        val array = payload.optJSONArray("cookies")
        if (array == null) {
            Timber.d("GeckoCookieJar.replaceFromExtension: missing 'cookies' array, skipped")
            return
        }

        val nowMs = System.currentTimeMillis()
        val parsed = ArrayList<Cookie>(array.length())
        var skipped = 0

        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i)
            if (item == null) {
                skipped++
                continue
            }
            val name = item.optString("name", "").trim()
            val value = item.optString("value", "")
            val rawDomain = item.optString("domain", "").trim()
            val domain = rawDomain.removePrefix(".").lowercase(Locale.ROOT)
            if (name.isEmpty() || domain.isEmpty()) {
                skipped++
                continue
            }

            val path = item.optString("path", "/").ifBlank { "/" }
            val secure = item.optBoolean("secure", false)
            val httpOnly = item.optBoolean("httpOnly", false)
            val hostOnly = if (item.has("hostOnly")) {
                item.optBoolean("hostOnly", false)
            } else {
                !rawDomain.startsWith(".")
            }

            val expiresAtMillis: Long? = if (item.has("expirationDate") && !item.isNull("expirationDate")) {
                val seconds = item.optDouble("expirationDate", Double.NaN)
                if (!seconds.isNaN() && seconds > 0.0) {
                    (seconds * 1000.0).toLong()
                } else {
                    null
                }
            } else {
                null
            }

            if (expiresAtMillis != null && expiresAtMillis <= nowMs) {
                skipped++
                continue
            }

            try {
                val builder = Cookie.Builder()
                    .name(name)
                    .value(value)
                    .path(path)
                if (hostOnly) {
                    builder.hostOnlyDomain(domain)
                } else {
                    builder.domain(domain)
                }
                if (secure) builder.secure()
                if (httpOnly) builder.httpOnly()
                if (expiresAtMillis != null) builder.expiresAt(expiresAtMillis)
                parsed.add(builder.build())
            } catch (e: IllegalArgumentException) {
                Timber.d(e, "GeckoCookieJar.replaceFromExtension: invalid cookie skipped name=%s domain=%s", name, domain)
                skipped++
            }
        }

        snapshot.set(parsed)
        Timber.d(
            "GeckoCookieJar.replaceFromExtension: parsed=%d skipped=%d total=%d",
            parsed.size,
            skipped,
            array.length()
        )
    }

    /** Clears the in-memory OkHttp cookie snapshot. */
    fun clear() {
        snapshot.set(emptyList())
        Timber.d("GeckoCookieJar.clear: snapshot reset")
    }

    fun currentSnapshot(): List<Cookie> = snapshot.get()

    fun hasCfClearance(url: HttpUrl): Boolean =
        loadForRequest(url).any { it.name == "cf_clearance" && it.value.isNotBlank() }

    fun formatCookieHeader(url: HttpUrl): String =
        loadForRequest(url).joinToString("; ") { "${it.name}=${it.value}" }

    /**
     * Diagnostic helper to dump all cookies matching [url] for Cloudflare troubleshooting.
     */
    fun verifyCookies(url: HttpUrl): String {
        val matched = loadForRequest(url)
        val hasCf = matched.any { it.name == "cf_clearance" }
        return buildString {
            append("verifyCookies(url=").append(url)
            append(", count=").append(matched.size)
            append(", hasCfClearance=").append(hasCf).append(")")
            if (matched.isNotEmpty()) {
                append(": [")
                matched.joinTo(this, separator = ", ") { c ->
                    val valPreview = if (c.value.length > 8) "${c.value.take(4)}...(${c.value.length})" else "(${c.value.length})"
                    "${c.name}=$valPreview domain=${c.domain} path=${c.path} secure=${c.secure} httpOnly=${c.httpOnly} hostOnly=${c.hostOnly} expiresAt=${c.expiresAt}"
                }
                append("]")
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val nowMs = System.currentTimeMillis()
        val matching = snapshot.get().filter { cookie ->
            cookie.expiresAt > nowMs && cookie.matches(url)
        }
        Timber.d(
            "GeckoCookieJar.loadForRequest: host=%s path=%s count=%d names=[%s]",
            url.host,
            url.encodedPath,
            matching.size,
            matching.joinToString(", ") { it.name }
        )
        return matching
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        // No-op: GeckoView's cookie store is the single source of truth; cookies are
        // pushed into this CookieJar via GeckoCookieBridge -> replaceFromExtension().
    }
}
