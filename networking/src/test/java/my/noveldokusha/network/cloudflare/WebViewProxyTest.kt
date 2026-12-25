package my.noveldokusha.network.cloudflare

import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import kotlin.concurrent.thread

class WebViewProxyTest {

    private val ipv4a = InetAddress.getByAddress("site", byteArrayOf(1, 1, 1, 1))
    private val ipv4b = InetAddress.getByAddress("site", byteArrayOf(2, 2, 2, 2))
    private val ipv6a = InetAddress.getByAddress("site", ByteArray(16) { if (it == 15) 1 else 0x20 })
    private val ipv6b = InetAddress.getByAddress("site", ByteArray(16) { if (it == 15) 2 else 0x20 })

    @Test
    fun `addresses OkHttp has not used are interleaved with IPv6 first`() {
        assertEquals(
            listOf(ipv6a, ipv4a, ipv6b, ipv4b),
            listOf(ipv4a, ipv4b, ipv6a, ipv6b).orderLikeOkHttp(null),
        )
    }

    @Test
    fun `address family OkHttp used comes first with its address at head`() {
        assertEquals(
            listOf(ipv4b, ipv4a, ipv6a, ipv6b),
            listOf(ipv4a, ipv4b, ipv6a, ipv6b).orderLikeOkHttp(ipv4b),
        )
        assertEquals(
            listOf(ipv6b, ipv6a, ipv4a, ipv4b),
            listOf(ipv4a, ipv4b, ipv6a, ipv6b).orderLikeOkHttp(ipv6b),
        )
    }

    @Test
    fun `CONNECT tunnel relays bytes both ways`() {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { echoServer ->
            thread(isDaemon = true) {
                echoServer.accept().use { socket ->
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    val buffer = ByteArray(1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }

            withProxy(allowAnyTarget = true) { proxyPort ->
                Socket("127.0.0.1", proxyPort).use { client ->
                    client.soTimeout = 5_000
                    client.getOutputStream().write(
                        "CONNECT 127.0.0.1:${echoServer.localPort} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray(),
                    )
                    assertEquals("HTTP/1.1 200 Connection established", client.getInputStream().readHead())

                    client.getOutputStream().write("hello".toByteArray())
                    assertEquals("hello", String(client.getInputStream().readNBytes(5)))
                }
            }
        }
    }

    @Test
    fun `non-CONNECT methods are refused`() {
        withProxy { proxyPort ->
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 5_000
                client.getOutputStream().write("GET http://example.org/ HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                assertEquals("HTTP/1.1 405 Method Not Allowed", client.getInputStream().readHead())
            }
        }
    }

    @Test
    fun `unresolvable host returns 502 Bad Gateway`() {
        val dns = Dns { throw UnknownHostException(it) }
        withProxy(dns) { proxyPort ->
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 5_000
                client.getOutputStream().write("CONNECT nowhere.invalid:443 HTTP/1.1\r\n\r\n".toByteArray())
                assertEquals("HTTP/1.1 502 Bad Gateway", client.getInputStream().readHead())
            }
        }
    }

    @Test
    fun `loopback and link-local device targets are refused with 403`() {
        val dns = Dns { listOf(InetAddress.getByName("127.0.0.1")) }
        withProxy(dns) { proxyPort ->
            listOf("127.0.0.1:$proxyPort", "[::1]:443", "169.254.1.1:443", "localhost.example:443").forEach { target ->
                Socket("127.0.0.1", proxyPort).use { client ->
                    client.soTimeout = 5_000
                    client.getOutputStream().write("CONNECT $target HTTP/1.1\r\n\r\n".toByteArray())
                    assertEquals("HTTP/1.1 403 Forbidden", client.getInputStream().readHead())
                }
            }
        }
    }

    private fun withProxy(dns: Dns = Dns.SYSTEM, allowAnyTarget: Boolean = false, block: (port: Int) -> Unit) {
        val server = if (allowAnyTarget) {
            TunnelServer(dns = { dns }, okHttpAddress = { null }, isAllowedTarget = { true })
        } else {
            TunnelServer(dns = { dns }, okHttpAddress = { null })
        }
        server.use {
            block(server.address.substringAfterLast(':').toInt())
        }
    }

    private fun InputStream.readHead(): String {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val byte = read()
            if (byte < 0) break
            head.append(byte.toChar())
        }
        return head.toString().substringBefore("\r\n")
    }
}
