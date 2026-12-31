package my.noveldokusha.network.interceptors

import androidx.test.core.app.ApplicationProvider
import com.github.zhkl0228.impersonator.ImpersonatorFactory
import com.sun.net.httpserver.HttpServer
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.network.BrowserChallengeHandler
import my.noveldokusha.network.GeckoCookieJar
import my.noveldokusha.network.GeckoFetchResponse
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.OkHttpClientFactory
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudfareVerificationInterceptorTest {

    private lateinit var server: HttpServer
    private lateinit var appPreferences: AppPreferences

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        appPreferences = AppPreferences(ApplicationProvider.getApplicationContext())
        appPreferences.CLOUDFLARE_BYPASS_ENABLED.value = true
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `FirefoxAndroid impersonator sends GeckoView User-Agent and omits sec-ch-ua`() {
        val observedUa = mutableListOf<String?>()
        val observedSecChUa = mutableListOf<String?>()
        server.createContext("/") { exchange ->
            observedUa.add(exchange.requestHeaders.getFirst("User-Agent"))
            observedSecChUa.add(exchange.requestHeaders.getFirst("sec-ch-ua"))
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()

        val client = OkHttpClientFactory
            .create(ImpersonatorFactory.firefoxAndroid())
            .newHttpClient()

        val req = Request.Builder()
            .url("http://127.0.0.1:${server.address.port}/chapter")
            .build()

        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals(
            listOf("Mozilla/5.0 (Android 13; Mobile; rv:162.0) Gecko/162.0 Firefox/162.0"),
            observedUa,
        )
        assertEquals(1, observedSecChUa.size)
        assertNull(observedSecChUa.single())
    }

    @Test
    fun `falls back to GeckoWebExecutor when OkHttp gets CF 403 despite cf_clearance`() {
        val okHttpHits = AtomicInteger(0)
        server.createContext("/chapter-1") { exchange ->
            okHttpHits.incrementAndGet()
            exchange.responseHeaders.add("Server", "cloudflare")
            val body = "<html><title>Just a moment...</title><div class=\"cf-browser-verification\"></div></html>"
                .toByteArray()
            exchange.sendResponseHeaders(403, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/chapter-2") { exchange ->
            okHttpHits.incrementAndGet()
            val body = "should-not-hit-okhttp".toByteArray()
            exchange.sendResponseHeaders(403, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()

        val cookieJar = GeckoCookieJar().apply {
            val futureSec = (System.currentTimeMillis() / 1000L) + 3600L
            replaceFromExtension(
                JSONObject().put(
                    "cookies",
                    JSONArray().put(
                        JSONObject().apply {
                            put("name", "cf_clearance")
                            put("value", "valid_token")
                            put("domain", "127.0.0.1")
                            put("path", "/")
                            put("secure", false)
                            put("hostOnly", true)
                            put("expirationDate", futureSec.toDouble())
                        }
                    )
                )
            )
        }

        val geckoCalls = AtomicInteger(0)
        val clearCalls = AtomicInteger(0)
        val handler = object : BrowserChallengeHandler {
            override fun defaultUserAgent(): String = "GeckoViewUA/162.0"
            override suspend fun resolveAutomatic(
                url: String,
                timeoutMs: Long,
                isIpBlockedUrl: (String) -> Boolean,
                probeIsClear: suspend (url: String, cookieHeader: String, userAgent: String) -> Boolean,
            ): Boolean = false

            override fun launchManualChallenge(url: String) = Unit
            override fun clearHostStorage(url: String) {
                clearCalls.incrementAndGet()
            }

            override suspend fun fetchViaGecko(
                url: String,
                method: String,
                headers: Map<String, String>,
                body: ByteArray?,
                followRedirects: Boolean,
                timeoutMs: Long,
            ): GeckoFetchResponse {
                geckoCalls.incrementAndGet()
                return GeckoFetchResponse(
                    statusCode = 200,
                    uri = url,
                    headers = mapOf("Content-Type" to "text/html; charset=utf-8"),
                    body = "chapter-content-from-gecko".toByteArray(),
                )
            }
        }

        val client = OkHttpClient.Builder()
            .addInterceptor(
                CloudFareVerificationInterceptor(
                    appPreferences = appPreferences,
                    connectionPool = ConnectionPool(4, 1, TimeUnit.MINUTES),
                    cookieJar = cookieJar,
                    browserChallengeHandler = handler,
                )
            )
            .build()

        val base = "http://127.0.0.1:${server.address.port}"
        client.newCall(Request.Builder().url("$base/chapter-1").get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("chapter-content-from-gecko", resp.body.string())
        }
        assertEquals(0, clearCalls.get())
        assertEquals(1, geckoCalls.get())
        val hitsAfterFirst = okHttpHits.get()

        // Second request to the same host uses Gecko transport fast-path without hitting OkHttp.
        client.newCall(Request.Builder().url("$base/chapter-2").get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("chapter-content-from-gecko", resp.body.string())
        }
        assertEquals(hitsAfterFirst, okHttpHits.get())
        assertEquals(2, geckoCalls.get())
    }

    @Test
    fun `CloudflareBypassSignal markHostVerifiedInBrowser sets and consumes reset`() {
        assertFalse(CloudflareBypassSignal.consumeCooldownReset("fucknovelpia.com"))
        CloudflareBypassSignal.markHostVerifiedInBrowser("www.fucknovelpia.com")
        assertTrue(CloudflareBypassSignal.consumeCooldownReset("fucknovelpia.com"))
        assertFalse(CloudflareBypassSignal.consumeCooldownReset("fucknovelpia.com"))
    }
}
