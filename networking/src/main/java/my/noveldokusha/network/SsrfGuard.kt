package my.noveldokusha.network

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.Locale

/** Request tag marking Lua plugin HTTP requests that must obey SSRF protection on every hop. */
object LuaSsrfTag

/**
 * SSRF guard blocking private, loopback, link-local, CGNAT, ULA, and non-HTTP(S) targets.
 */
object SsrfGuard {

    fun isPublicAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress ||
            addr.isSiteLocalAddress ||
            addr.isLinkLocalAddress ||
            addr.isAnyLocalAddress ||
            addr.isMulticastAddress
        ) {
            return false
        }
        val bytes = addr.address
        return when (addr) {
            is Inet4Address -> isPublicIpv4(bytes)
            is Inet6Address -> isPublicIpv6(bytes)
            else -> false
        }
    }

    private fun isPublicIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return when {
            b0 == 0 -> false                                  // 0.0.0.0/8 ("this" network)
            b0 == 10 -> false                                 // 10.0.0.0/8 (RFC 1918)
            b0 == 100 && (b1 and 0xC0) == 64 -> false         // 100.64.0.0/10 (CGNAT RFC 6598)
            b0 == 127 -> false                                // 127.0.0.0/8 (loopback)
            b0 == 169 && b1 == 254 -> false                   // 169.254.0.0/16 (link-local)
            b0 == 172 && b1 in 16..31 -> false                // 172.16.0.0/12 (RFC 1918)
            b0 == 192 && b1 == 168 -> false                   // 192.168.0.0/16 (RFC 1918)
            (b0 and 0xF0) == 224 -> false                     // 224.0.0.0/4 (multicast)
            (b0 and 0xF0) == 240 -> false                     // 240.0.0.0/4 (reserved / broadcast)
            else -> true
        }
    }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if ((b0 and 0xFE) == 0xFC) return false               // fc00::/7 (Unique Local Address)
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false // fe80::/10 (link-local)
        if (b0 == 0xFF) return false                          // ff00::/8 (multicast)

        // Check IPv4-mapped IPv6 ::ffff:0:0/96
        val isIpv4Mapped = (0..9).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        if (isIpv4Mapped) {
            return isPublicIpv4(bytes.copyOfRange(12, 16))
        }
        return true
    }

    fun isSafeUrl(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return false
        return try {
            val addresses = InetAddress.getAllByName(host)
            addresses.isNotEmpty() && addresses.all(::isPublicAddress)
        } catch (_: Exception) {
            false
        }
    }
}
