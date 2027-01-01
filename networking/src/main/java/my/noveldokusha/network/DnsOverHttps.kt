package my.noveldokusha.network

import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import my.noveldokusha.core.AppCacheConfig
import my.noveldokusha.core.appPreferences.DohMode
import my.noveldokusha.core.utils.AppJson
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Кастомный DNS resolver через DNS-over-HTTPS (DoH) с поддержкой режимов:
 * - [DohMode.SYSTEM_FIRST]: сначала системный DNS, при сбое — перебор DoH-провайдеров
 * - [DohMode.DOH_FIRST]: сначала DoH-провайдеры (обход медленного/заблокированного DNS ISP), фолбэк на системный DNS
 * - [DohMode.DISABLED]: только системный DNS
 *
 * Литералы IPv4/IPv6 пропускаются напрямую без сетевых запросов и кэша.
 */
class DnsOverHttps(
    private val dohModeProvider: () -> DohMode = { DohMode.SYSTEM_FIRST },
    private val ipv4OnlyProvider: () -> Boolean = { false },
    dispatcher: Dispatcher? = null,
) : Dns {

    private data class DoHProvider(
        val name: String,
        val domain: String,
        val primaryIp: String,
        val fallbackIp: String,
    )

    private val providers = listOf(
        DoHProvider("Cloudflare", "cloudflare-dns.com", "1.1.1.1", "1.0.0.1"),
        DoHProvider("Google", "dns.google", "8.8.8.8", "8.8.4.4"),
        DoHProvider("Yandex", "common.dot.dns.yandex.net", "77.88.8.8", "77.88.8.1"),
        DoHProvider("AdGuard", "dns.adguard-dns.com", "94.140.14.14", "94.140.15.15"),
        DoHProvider("Quad9", "dns.quad9.net", "9.9.9.9", "149.112.112.112"),
        DoHProvider("Comodo", "cdn77-doh.com", "8.26.56.26", "8.20.247.20"),
    )

    private val dohDomainIps: Map<String, List<InetAddress>> = buildMap {
        for (p in providers) {
            put(
                p.domain,
                listOf(
                    InetAddress.getByName(p.primaryIp),
                    InetAddress.getByName(p.fallbackIp),
                )
            )
        }
    }

    private val dohClient = OkHttpClient.Builder()
        .apply { if (dispatcher != null) dispatcher(dispatcher) }
        .dns(Dns { hostname ->
            dohDomainIps[hostname] ?: Dns.SYSTEM.lookup(hostname)
        })
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    // In-memory кэш — TTL 5 минут, ограниченный размер
    private val cache = ConcurrentHashMap<String, CacheEntry>()

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val timestamp: Long,
    ) {
        fun isValid(now: Long = System.currentTimeMillis()): Boolean =
            now - timestamp < CACHE_TTL_MS
    }

    private val failedAt = ConcurrentHashMap<String, Long>()

    companion object {
        private const val TAG = "DnsOverHttps"
        private const val MEDIA_TYPE = "application/dns-json"
        private const val CACHE_TTL_MS = AppCacheConfig.DNS_CACHE_TTL_MS
        private const val CACHE_MAX_SIZE = 512
        private const val NEGATIVE_TTL_MS = AppCacheConfig.DNS_NEGATIVE_TTL_MS
        private const val NEGATIVE_MAX_SIZE = AppCacheConfig.DNS_NEGATIVE_MAX_SIZE
        private const val DNS_TYPE_A = 1
        private const val DNS_TYPE_AAAA = 28

        private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

        internal fun isIpLiteral(hostname: String): Boolean {
            if (hostname.isEmpty()) return false
            if (IPV4_LITERAL.matches(hostname)) return true
            return hostname.contains(':')
        }
    }

    fun clearCache() {
        cache.clear()
        failedAt.clear()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (isIpLiteral(hostname)) {
            return InetAddress.getAllByName(hostname).toList()
        }

        val mode = dohModeProvider()
        if (mode == DohMode.DISABLED) {
            return Dns.SYSTEM.lookup(hostname)
        }

        val now = System.currentTimeMillis()

        // 0. Negative cache
        failedAt[hostname]?.let { ts ->
            if (now - ts < NEGATIVE_TTL_MS) {
                Timber.tag(TAG).d("NEGATIVE: %s -> fast fail", hostname)
                throw UnknownHostException("Unable to resolve host \"$hostname\": failed recently (negative cache)")
            }
        }

        // 1. Positive cache
        cache[hostname]?.let { entry ->
            if (entry.isValid(now) && entry.addresses.isNotEmpty()) {
                Timber.tag(TAG).d("CACHE: %s -> %s", hostname, entry.addresses.firstOrNull()?.hostAddress)
                return entry.addresses
            }
        }

        val resolved = when (mode) {
            DohMode.SYSTEM_FIRST -> resolveSystemThenDoh(hostname)
            DohMode.DOH_FIRST -> resolveDohThenSystem(hostname)
            DohMode.DISABLED -> Dns.SYSTEM.lookup(hostname)
        }

        if (resolved != null && resolved.isNotEmpty()) {
            putCache(hostname, resolved, now)
            failedAt.remove(hostname)
            return resolved
        }

        // All methods exhausted — store negative entry
        failedAt[hostname] = now
        if (failedAt.size >= NEGATIVE_MAX_SIZE) {
            failedAt.entries.removeIf { now - it.value >= NEGATIVE_TTL_MS }
        }
        Timber.tag(TAG).w("ALL DNS FAILED: %s", hostname)
        throw UnknownHostException("Unable to resolve host \"$hostname\": all DNS methods failed")
    }

    private fun resolveSystemThenDoh(hostname: String): List<InetAddress>? {
        try {
            val systemResult = Dns.SYSTEM.lookup(hostname)
            if (systemResult.isNotEmpty()) {
                Timber.tag(TAG).d("SYSTEM: %s -> %s", hostname, systemResult.firstOrNull()?.hostAddress)
                return systemResult
            }
        } catch (_: UnknownHostException) {
            Timber.tag(TAG).w("SYSTEM: %s -> DNS failed, trying DoH", hostname)
        }
        return resolveViaProviders(hostname)
    }

    private fun resolveDohThenSystem(hostname: String): List<InetAddress>? {
        resolveViaProviders(hostname)?.let { return it }
        Timber.tag(TAG).w("DoH: %s -> all providers failed, falling back to system DNS", hostname)
        return try {
            Dns.SYSTEM.lookup(hostname).takeIf { it.isNotEmpty() }
        } catch (_: UnknownHostException) {
            null
        }
    }

    private fun resolveViaProviders(hostname: String): List<InetAddress>? {
        val includeIpv6 = !ipv4OnlyProvider()
        for (provider in providers) {
            val aRecords = tryResolveViaProvider(hostname, provider, "A", DNS_TYPE_A)
            if (!aRecords.isNullOrEmpty()) return aRecords
            if (includeIpv6) {
                val aaaaRecords = tryResolveViaProvider(hostname, provider, "AAAA", DNS_TYPE_AAAA)
                if (!aaaaRecords.isNullOrEmpty()) return aaaaRecords
            }
        }
        return null
    }

    private fun putCache(hostname: String, addresses: List<InetAddress>, now: Long) {
        if (cache.size >= CACHE_MAX_SIZE) {
            cache.entries.removeIf { !it.value.isValid(now) }
            if (cache.size >= CACHE_MAX_SIZE) {
                val oldestKey = cache.entries.minByOrNull { it.value.timestamp }?.key
                if (oldestKey != null) cache.remove(oldestKey)
            }
        }
        cache[hostname] = CacheEntry(addresses, now)
    }

    private fun tryResolveViaProvider(
        hostname: String,
        provider: DoHProvider,
        recordType: String,
        expectedDnsType: Int,
    ): List<InetAddress>? {
        return try {
            val url = HttpUrl.Builder()
                .scheme("https")
                .host(provider.domain)
                .addPathSegment("dns-query")
                .addQueryParameter("name", hostname)
                .addQueryParameter("type", recordType)
                .build()
            val request = Request.Builder()
                .url(url)
                .header("Accept", MEDIA_TYPE)
                .build()

            val body = dohClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Timber.tag(TAG).d("DoH %s (%s): HTTP %d for %s", provider.name, recordType, response.code, hostname)
                    return null
                }
                response.body.string()
            }

            if (body.isBlank()) {
                Timber.tag(TAG).d("DoH %s (%s): empty body for %s", provider.name, recordType, hostname)
                return null
            }

            val root = AppJson.parseToJsonElement(body).jsonObject
            val answers = root["Answer"]?.jsonArray ?: return null
            val addresses = mutableListOf<InetAddress>()
            for (element in answers) {
                val obj = element.jsonObject
                val type = obj["type"]?.jsonPrimitive?.intOrNull
                if (type != null && type != expectedDnsType) continue
                val data = obj["data"]?.jsonPrimitive?.content ?: continue
                try {
                    addresses.add(InetAddress.getByName(data))
                } catch (_: Exception) {
                    // skip malformed record data
                }
            }

            if (addresses.isEmpty()) {
                Timber.tag(TAG).d("DoH %s: no %s records for %s", provider.name, recordType, hostname)
                return null
            }

            Timber.tag(TAG).d("DoH %s (%s): %s -> %s", provider.name, recordType, hostname, addresses.firstOrNull()?.hostAddress)
            addresses
        } catch (e: Exception) {
            Timber.tag(TAG).d("DoH %s (%s): failed for %s: %s", provider.name, recordType, hostname, e.message ?: e.javaClass.simpleName)
            null
        }
    }
}
