package my.noveldokusha.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class DnsOverHttpsIpv4Test {

    @Test
    fun `filterIpv4Only drops IPv6 addresses and preserves IPv4 order`() {
        val v4First = InetAddress.getByAddress("example.com", byteArrayOf(104, 21, 10, 1))
        val v6 = InetAddress.getByAddress(
            "example.com",
            byteArrayOf(0x26, 0x06, 0x47, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x68, 0x15),
        )
        val v4Second = InetAddress.getByAddress("example.com", byteArrayOf(172.toByte(), 67, 1, 2))

        val filtered = DnsOverHttps.filterIpv4Only(listOf(v6, v4First, v4Second))

        assertEquals(listOf(v4First, v4Second), filtered)
        assertTrue(filtered.all { it is Inet4Address })
    }
}
