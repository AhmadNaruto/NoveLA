package my.noveldokusha.network.interceptors

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.appPreferences.DohMode
import my.noveldokusha.core.domain.CloudfareVerificationBypassFailedException
import my.noveldokusha.network.DnsOverHttps
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CloudflareHardeningTest {

    private lateinit var appPreferences: AppPreferences

    @Before
    fun setUp() {
        HostAddressFamilyTracker.clear()
        PluginUARegistry.clear()
        appPreferences = AppPreferences(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        HostAddressFamilyTracker.clear()
        PluginUARegistry.clear()
    }

    @Test
    fun `dual stack selects recorded IPv4 or IPv6 family and falls back when absent`() {
        val v4 = InetAddress.getByAddress("dual.example", byteArrayOf(127, 0, 0, 1))
        val v6 = InetAddress.getByAddress(
            "dual.example",
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
        )
        val v4OnlySub = InetAddress.getByAddress("cdn.other", byteArrayOf(127, 0, 0, 2))
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "dual.example" -> listOf(v6, v4)
                else -> listOf(v4OnlySub)
            }
        }

        HostAddressFamilyTracker.recordConnected("dual.example", v4)
        val dns = FamilyAwareDns(fakeDns)

        val resolvedDual = dns.lookup("dual.example")
        assertTrue(resolvedDual.all { it is Inet4Address })

        HostAddressFamilyTracker.recordConnected("dual.example", v6)
        val resolvedDualV6 = dns.lookup("dual.example")
        assertTrue(resolvedDualV6.all { it is Inet6Address })

        // Third-party host that only has IPv4 must still resolve even when another domain used IPv6.
        assertEquals(listOf(v4OnlySub), dns.lookup("cdn.other"))

        // Explicit IPv4-only preference overrides even a previously recorded IPv6 family.
        appPreferences.NETWORK_IPV4_ONLY.value = true
        val prefDns = FamilyAwareDns(
            delegate = fakeDns,
            ipv4OnlyProvider = { appPreferences.NETWORK_IPV4_ONLY.value },
        )
        assertEquals(listOf(v4), prefDns.lookup("dual.example"))
        appPreferences.NETWORK_IPV4_ONLY.value = false
        assertEquals(listOf(v6), prefDns.lookup("dual.example"))
    }

    @Test
    fun `proxy server tunnels CONNECT and plain HTTP and respects refcounted applier`() {
        val upstreamEcho = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val echoThread = thread(isDaemon = true) {
            try {
                upstreamEcho.accept().use { sock ->
                    val input = sock.getInputStream()
                    val output = sock.getOutputStream()
                    val buf = ByteArray(128)
                    val n = input.read(buf)
                    if (n > 0) {
                        output.write(buf, 0, n)
                        output.flush()
                    }
                }
            } catch (_: Exception) {
            }
        }

        val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        httpServer.createContext("/hello") { ex ->
            val bytes = "proxy-ok".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        httpServer.start()

        val setCount = AtomicInteger(0)
        val clearCount = AtomicInteger(0)
        val fakeApplier = object : WebViewProxyApplier {
            override fun isSupported(): Boolean = true
            override fun setProxyOverride(host: String, port: Int): Boolean {
                setCount.incrementAndGet()
                return true
            }

            override fun clearProxyOverride() {
                clearCount.incrementAndGet()
            }
        }

        val loopbackDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
        val manager = WebViewSolveProxyManager(
            proxyApplier = fakeApplier,
            externalProxyDetector = { false },
        )

        val sessionA = manager.acquire(
            targetHost = "127.0.0.1",
            dns = loopbackDns,
            port = httpServer.address.port,
            preferredFamily = AddressFamily.IPV4_ONLY,
        )
        val sessionB = manager.acquire(
            targetHost = "other.example",
            dns = loopbackDns,
            port = 443,
            preferredFamily = AddressFamily.IPV4_ONLY,
        )
        assertTrue(sessionA.proxyActive)
        assertEquals(sessionA.proxyPort, sessionB.proxyPort)
        assertEquals(1, setCount.get())
        assertEquals(0, clearCount.get())

        val proxyPort = sessionA.proxyPort!!

        // 1. Verify plain HTTP via proxy
        val proxiedClient = OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort)))
            .build()
        proxiedClient.newCall(
            Request.Builder().url("http://127.0.0.1:${httpServer.address.port}/hello").build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("proxy-ok", resp.body.string())
        }

        // 2. Verify CONNECT tunnel via proxy
        Socket("127.0.0.1", proxyPort).use { client ->
            val out = client.getOutputStream()
            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
            out.write("CONNECT 127.0.0.1:${upstreamEcho.localPort} HTTP/1.1\r\nHost: 127.0.0.1:${upstreamEcho.localPort}\r\n\r\n".toByteArray())
            out.flush()
            val statusLine = reader.readLine()
            assertTrue("Expected 200 Connection Established, got $statusLine", statusLine.startsWith("HTTP/1.1 200"))
            reader.readLine() // blank header terminator
            out.write("ping\n".toByteArray())
            out.flush()
            assertEquals("ping", reader.readLine())
        }

        // Releasing first session keeps proxy alive; releasing last clears override.
        sessionA.close()
        assertEquals(0, clearCount.get())
        sessionB.close()
        assertEquals(1, clearCount.get())

        // Verify fallbackToDirect() immediately clears proxy override when proxy connection fails.
        val sessionC = manager.acquire(
            targetHost = "127.0.0.1",
            dns = loopbackDns,
            port = httpServer.address.port,
            preferredFamily = AddressFamily.IPV4_ONLY,
        )
        assertTrue(sessionC.proxyActive)
        assertTrue(manager.isProxyActive())
        sessionC.fallbackToDirect()
        assertFalse(sessionC.proxyActive)
        assertNull(sessionC.proxyPort)
        assertFalse(manager.isProxyActive())
        assertEquals(2, clearCount.get())
        sessionC.close()

        httpServer.stop(0)
        upstreamEcho.close()
        echoThread.join(500)
    }

    @Test
    fun `proxy manager falls back safely when unsupported or behind external proxy (VPN or WiFi proxy)`() {
        val unsupported = WebViewSolveProxyManager(
            proxyApplier = object : WebViewProxyApplier {
                override fun isSupported() = false
                override fun setProxyOverride(host: String, port: Int) = false
                override fun clearProxyOverride() = Unit
            },
            externalProxyDetector = { false },
        )
        val fallback1 = unsupported.acquire(
            targetHost = "example.com",
            dns = Dns { listOf(InetAddress.getLoopbackAddress()) },
            preferredFamily = AddressFamily.IPV4_ONLY,
        )
        assertFalse(fallback1.proxyActive)
        assertNull(fallback1.proxyPort)
        fallback1.close()

        val externalProxyActive = WebViewSolveProxyManager(
            proxyApplier = object : WebViewProxyApplier {
                override fun isSupported() = true
                override fun setProxyOverride(host: String, port: Int) = true
                override fun clearProxyOverride() = Unit
            },
            externalProxyDetector = { true },
        )
        val fallback2 = externalProxyActive.acquire(
            targetHost = "vpn-host.example",
            dns = Dns { listOf(InetAddress.getLoopbackAddress()) },
            preferredFamily = AddressFamily.IPV6_ONLY,
        )
        assertFalse(fallback2.proxyActive)
        assertEquals(AddressFamily.IPV6_ONLY, fallback2.pinnedFamily)
        fallback2.close()
    }

    @Test
    fun `clearance snapshot only succeeds when cf_clearance changes from initial snapshot`() {
        assertNull(ClearanceSnapshot.detectChangedClearance("", ""))
        assertNull(ClearanceSnapshot.detectChangedClearance("session=abc; path=/", ""))
        assertNull(ClearanceSnapshot.detectChangedClearance("cf_clearance=stale_123; session=1", "stale_123"))
        assertEquals(
            "fresh_456",
            ClearanceSnapshot.detectChangedClearance("session=1; cf_clearance=fresh_456; other=2", "stale_123"),
        )
        assertEquals(
            "brand_new",
            ClearanceSnapshot.detectChangedClearance("cf_clearance=brand_new", ""),
        )
    }

    @Test
    fun `user agent rejects raw WebView wv marker and stays identical across OkHttp and solver`() {
        val rawWv = "Mozilla/5.0 (Linux; Android 14; Pixel 8; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/126.0.0.0 Mobile Safari/537.36"
        assertNull(sanitizeUserAgent(rawWv))
        assertNotNull(sanitizeUserAgent(GLOBAL_USER_AGENT))

        // Corrupt preference containing `; wv` must never leak into OkHttp requests.
        appPreferences.SCRAPER_USER_AGENT.value = rawWv
        val resolved = resolveUserAgent(appPreferences)
        assertEquals(GLOBAL_USER_AGENT, resolved)

        PluginUARegistry.register("src_1", "Firefox 152 (Android)")
        val reqWithWv = Request.Builder()
            .url("https://novel.example/ch1")
            .tag(String::class.java, "source:src_1")
            .header("User-Agent", rawWv)
            .build()
        assertEquals(UAPresets.FIREFOX_152_ANDROID, resolveEffectiveUserAgent(reqWithWv, "novel.example", appPreferences))

        val capturedUa = mutableListOf<String?>()
        val client = OkHttpClient.Builder()
            .addInterceptor(UserAgentInterceptor(appPreferences))
            .addInterceptor { chain ->
                capturedUa.add(chain.request().header("User-Agent"))
                Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody(null))
                    .build()
            }
            .build()
        client.newCall(reqWithWv).execute().close()
        assertEquals(listOf(UAPresets.FIREFOX_152_ANDROID), capturedUa)
    }

    @Test
    fun `adblock short circuit exempts main frame and cloudflare turnstile ddos guard urls`() {
        assertTrue(ChallengeUrlPolicy.shouldBypassAdBlock("https://ads.tracker.example/banner.js", isForMainFrame = true))
        assertTrue(ChallengeUrlPolicy.shouldBypassAdBlock("https://challenges.cloudflare.com/turnstile/v0/api.js", isForMainFrame = false))
        assertTrue(ChallengeUrlPolicy.shouldBypassAdBlock("https://target.example/cdn-cgi/challenge-platform/h/b/orchestrate/chl_page/v1", isForMainFrame = false))
        assertTrue(ChallengeUrlPolicy.shouldBypassAdBlock("https://check.ddos-guard.net/check.js", isForMainFrame = false))
        assertTrue(ChallengeUrlPolicy.shouldBypassAdBlock("about:srcdoc", isForMainFrame = false))
        assertFalse(ChallengeUrlPolicy.shouldBypassAdBlock("https://doubleclick.net/pixel.js", isForMainFrame = false))
    }

    private fun executeWhilePumpingMainLooper(
        client: OkHttpClient,
        request: Request,
    ): Result<Response> {
        val future = CompletableFuture.supplyAsync {
            runCatching { client.newCall(request).execute() }
        }
        val mainShadow = Shadows.shadowOf(Looper.getMainLooper())
        val deadlineMs = System.currentTimeMillis() + 10_000L
        while (!future.isDone && System.currentTimeMillis() < deadlineMs) {
            mainShadow.idle()
            Thread.sleep(10)
        }
        check(future.isDone) { "Timed out waiting for interceptor call while pumping Robolectric MainLooper" }
        return future.get()
    }

    @Test(timeout = 15_000L)
    fun `escalation runs headless then single manual once then cooldown fails fast without new WebView`() {
        appPreferences.CLOUDFLARE_BYPASS_ENABLED.value = true
        val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val serverHits = AtomicInteger(0)
        httpServer.createContext("/protected") { ex ->
            serverHits.incrementAndGet()
            ex.responseHeaders.add("Server", "cloudflare")
            val body = "<html><div class=\"cf-browser-verification\"></div></html>".toByteArray()
            ex.sendResponseHeaders(403, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        httpServer.start()

        val applier = object : WebViewProxyApplier {
            override fun isSupported() = true
            override fun setProxyOverride(host: String, port: Int) = true
            override fun clearProxyOverride() = Unit
        }
        val testProxyManager = WebViewSolveProxyManager(
            proxyApplier = applier,
            externalProxyDetector = { false },
        )

        try {
            val interceptor = CloudFareVerificationInterceptor(
                appContext = ApplicationProvider.getApplicationContext(),
                appPreferences = appPreferences,
                connectionPool = ConnectionPool(4, 1, TimeUnit.MINUTES),
                dns = Dns { listOf(InetAddress.getLoopbackAddress()) },
                proxyManager = testProxyManager,
                autoTimeoutMs = 150L,
                manualTimeoutMs = 200L,
            )
            val client = OkHttpClient.Builder()
                .addInterceptor(interceptor)
                .build()

            val request = Request.Builder()
                .url("http://127.0.0.1:${httpServer.address.port}/protected")
                .build()

            // First call: Level 1 (headless timeout) -> Level 2 (1 manual Activity start) -> Level 3 (cooldown)
            val firstFailure = executeWhilePumpingMainLooper(client, request).exceptionOrNull()
            assertTrue(
                "Expected CloudfareVerificationBypassFailedException, got $firstFailure",
                firstFailure is CloudfareVerificationBypassFailedException,
            )
            // Only initial challenge hit (no wasted finalRetry after manual timeout without new cf_clearance)
            assertEquals(1, serverHits.get())

            val app = ApplicationProvider.getApplicationContext<Application>()
            val shadowApp = Shadows.shadowOf(app)
            val manualIntent = shadowApp.nextStartedActivity
            assertNotNull("Expected single manual WebViewActivity escalation", manualIntent)
            assertEquals("my.noveldokusha.webview.WebViewActivity", manualIntent.component?.className)
            assertTrue(manualIntent.getBooleanExtra("isBypassMode", false))
            assertEquals(GLOBAL_USER_AGENT, manualIntent.getStringExtra("userAgent"))
            assertNull("Must not escalate to manual WebView more than once", shadowApp.nextStartedActivity)

            // Second call during cooldown: fails fast after 403 without starting WebViewActivity again
            val secondFailure = executeWhilePumpingMainLooper(client, request).exceptionOrNull()
            assertTrue(
                "Expected fast-fail CloudfareVerificationBypassFailedException, got $secondFailure",
                secondFailure is CloudfareVerificationBypassFailedException,
            )
            assertNull(shadowApp.nextStartedActivity)
        } finally {
            httpServer.stop(0)
        }
    }

    @Test
    fun `DnsOverHttps recognizes IP literals and respects DISABLED mode`() {
        assertTrue(DnsOverHttps.isIpLiteral("127.0.0.1"))
        assertTrue(DnsOverHttps.isIpLiteral("192.168.1.10"))
        assertTrue(DnsOverHttps.isIpLiteral("::1"))
        assertFalse(DnsOverHttps.isIpLiteral("example.com"))

        val doh = DnsOverHttps(dohModeProvider = { DohMode.DISABLED })
        val resolved = doh.lookup("127.0.0.1")
        assertEquals(1, resolved.size)
        assertEquals("127.0.0.1", resolved.first().hostAddress)
    }
}
