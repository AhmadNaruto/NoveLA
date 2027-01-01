package my.noveldokusha.network.interceptors

import okhttp3.Dns
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class AddressFamily {
    AUTO,
    IPV4_ONLY,
    IPV6_ONLY,
    ;

    companion object {
        fun fromAddress(address: InetAddress?): AddressFamily = when (address) {
            is Inet4Address -> IPV4_ONLY
            is Inet6Address -> IPV6_ONLY
            else -> AUTO
        }
    }
}

/**
 * Tracks the IP address family (`Inet4Address` vs `Inet6Address`) actually used by OkHttp per host,
 * and ensures WebView proxy connections and OkHttp retries agree on the same address family.
 */
object HostAddressFamilyTracker {

    private val hostFamilies = ConcurrentHashMap<String, AddressFamily>()

    fun recordConnected(host: String?, address: InetAddress?) {
        if (host.isNullOrBlank() || address == null) return
        val family = AddressFamily.fromAddress(address)
        if (family != AddressFamily.AUTO) {
            hostFamilies[host.lowercase(Locale.US)] = family
        }
    }

    fun recordFamily(host: String?, family: AddressFamily) {
        if (host.isNullOrBlank()) return
        val key = host.lowercase(Locale.US)
        if (family == AddressFamily.AUTO) {
            hostFamilies.remove(key)
        } else {
            hostFamilies[key] = family
        }
    }

    fun getFamily(host: String?): AddressFamily {
        if (host.isNullOrBlank()) return AddressFamily.AUTO
        val normalized = host.lowercase(Locale.US)
        hostFamilies[normalized]?.let { return it }
        val parts = normalized.split('.')
        for (i in 1 until parts.size - 1) {
            val parent = parts.subList(i, parts.size).joinToString(".")
            hostFamilies[parent]?.let { return it }
        }
        return AddressFamily.AUTO
    }

    /**
     * Filters [dns.lookup] results to [preferredFamily] when matching addresses exist,
     * falling back to the full list so third-party subresources without that family still load.
     */
    fun selectAddresses(
        dns: Dns,
        host: String,
        preferredFamily: AddressFamily,
    ): List<InetAddress> {
        val all = dns.lookup(host)
        if (all.isEmpty() || preferredFamily == AddressFamily.AUTO) return all

        val filtered = when (preferredFamily) {
            AddressFamily.IPV4_ONLY -> all.filterIsInstance<Inet4Address>()
            AddressFamily.IPV6_ONLY -> all.filterIsInstance<Inet6Address>()
            AddressFamily.AUTO -> all
        }
        return if (filtered.isNotEmpty()) filtered else all
    }

    /**
     * Probes reachable addresses from [dns] on [port] to pick a concrete family when none is
     * recorded yet, ensuring WebView and OkHttp converge on the same IP version on dual-stack/VPN.
     */
    fun resolveInitialFamily(
        dns: Dns,
        host: String,
        port: Int = 443,
        connectTimeoutMs: Int = 2_000,
    ): AddressFamily {
        val recorded = getFamily(host)
        if (recorded != AddressFamily.AUTO) return recorded

        val candidates = try {
            dns.lookup(host)
        } catch (_: Exception) {
            return AddressFamily.AUTO
        }
        if (candidates.isEmpty()) return AddressFamily.AUTO

        val hasV4 = candidates.any { it is Inet4Address }
        val hasV6 = candidates.any { it is Inet6Address }
        if (hasV4 && !hasV6) return AddressFamily.IPV4_ONLY
        if (hasV6 && !hasV4) return AddressFamily.IPV6_ONLY

        // Dual-stack: pick first address matching candidates' order that completes TCP connect.
        for (addr in candidates) {
            if (canConnect(addr, port, connectTimeoutMs)) {
                val chosen = AddressFamily.fromAddress(addr)
                recordFamily(host, chosen)
                return chosen
            }
        }
        return AddressFamily.fromAddress(candidates.firstOrNull())
    }

    private fun canConnect(address: InetAddress, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(address, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun clear() {
        hostFamilies.clear()
    }
}

/**
 * OkHttp [Dns] decorator enforcing a pinned [AddressFamily] (or tracker-recorded family) per host.
 */
class FamilyAwareDns(
    private val delegate: Dns,
    private val fixedFamily: AddressFamily? = null,
    private val tracker: HostAddressFamilyTracker = HostAddressFamilyTracker,
    private val ipv4OnlyProvider: () -> Boolean = { false },
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val family = when {
            ipv4OnlyProvider() -> AddressFamily.IPV4_ONLY
            fixedFamily != null -> fixedFamily
            else -> tracker.getFamily(hostname)
        }
        return tracker.selectAddresses(delegate, hostname, family)
    }
}
