package my.noveldokusha.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SsrfGuardTest {

    @Test
    fun `rejects loopback private CGNAT link-local multicast and ULA addresses`() {
        val blocked = listOf(
            "127.0.0.1",
            "127.0.1.1",
            "10.0.0.1",
            "10.0.2.2",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "100.127.255.254",
            "0.0.0.0",
            "224.0.0.1",
            "255.255.255.255",
            "::1",
            "::",
            "fc00::1",
            "fd12:3456:789a::1",
            "fe80::1",
            "ff02::1",
        )
        blocked.forEach { ip ->
            assertFalse("Expected $ip to be blocked", SsrfGuard.isPublicAddress(InetAddress.getByName(ip)))
        }
    }

    @Test
    fun `allows public IPv4 and IPv6 addresses`() {
        val allowed = listOf(
            "1.1.1.1",
            "8.8.8.8",
            "93.184.216.34",
            "100.63.255.255",
            "100.128.0.1",
            "172.15.255.255",
            "172.32.0.1",
            "2606:4700:4700::1111",
        )
        allowed.forEach { ip ->
            assertTrue("Expected $ip to be allowed", SsrfGuard.isPublicAddress(InetAddress.getByName(ip)))
        }
    }

    @Test
    fun `isSafeUrl enforces http or https scheme and rejects private IP literals`() {
        assertFalse(SsrfGuard.isSafeUrl("file:///etc/passwd"))
        assertFalse(SsrfGuard.isSafeUrl("ftp://1.1.1.1/file"))
        assertFalse(SsrfGuard.isSafeUrl("http://127.0.0.1:8080/"))
        assertFalse(SsrfGuard.isSafeUrl("http://[::1]/"))
        assertFalse(SsrfGuard.isSafeUrl("http://100.64.0.1/api"))
        assertFalse(SsrfGuard.isSafeUrl("https://[fd00::1]/api"))
        assertTrue(SsrfGuard.isSafeUrl("https://1.1.1.1/novel"))
    }
}
