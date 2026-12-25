package my.noveldokusha.network.cloudflare

import my.noveldokusha.network.interceptors.ChromeHeadersInterceptor
import my.noveldokusha.network.interceptors.UAPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewUserAgentHelperTest {

    private val defaultWebViewUa =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP1A) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/135.0.0.0 Mobile Safari/537.36; wv"

    @Test
    fun `blank or identical UA keeps system default`() {
        assertNull(WebViewUserAgentHelper.resolveEffectiveUserAgent("", defaultWebViewUa, isBypassMode = true))
        assertNull(WebViewUserAgentHelper.resolveEffectiveUserAgent(defaultWebViewUa, defaultWebViewUa, isBypassMode = false))
    }

    @Test
    fun `bypass mode rejects desktop and Firefox presets`() {
        assertTrue(WebViewUserAgentHelper.isIncompatibleWithAndroidWebView(UAPresets.CHROME_150_WINDOWS))
        assertTrue(WebViewUserAgentHelper.isIncompatibleWithAndroidWebView(UAPresets.FIREFOX_152_ANDROID))
        assertFalse(WebViewUserAgentHelper.isIncompatibleWithAndroidWebView(UAPresets.CHROME_150_ANDROID))

        val resolved = WebViewUserAgentHelper.resolveEffectiveUserAgent(
            requestedUserAgent = UAPresets.CHROME_150_WINDOWS,
            systemDefaultUserAgent = defaultWebViewUa,
            isBypassMode = true,
        )
        assertEquals(defaultWebViewUa.replace("; wv", ""), resolved)
    }

    @Test
    fun `buildAlignedMetadata replaces Android WebView brand with Google Chrome`() {
        val mobileUa = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36"
        val metadata = WebViewUserAgentHelper.buildAlignedMetadata(current = null, userAgent = mobileUa)!!

        assertEquals("Android", metadata.platform)
        assertTrue(metadata.isMobile)
        assertTrue(metadata.brandVersionList.any { it.brand == "Google Chrome" && it.majorVersion == "135" })
        assertFalse(metadata.brandVersionList.any { it.brand == "Android WebView" })
    }

    @Test
    fun `ChromeHeadersInterceptor uses Android WebView brand when wv token present`() {
        val wvHeader = ChromeHeadersInterceptor.secChUa(135, edge = false, isWebView = true)
        val chromeHeader = ChromeHeadersInterceptor.secChUa(135, edge = false, isWebView = false)

        assertTrue(wvHeader.contains("\"Android WebView\";v=\"135\""))
        assertTrue(chromeHeader.contains("\"Google Chrome\";v=\"135\""))
    }
}
