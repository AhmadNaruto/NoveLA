package my.noveldokusha.network.cloudflare

import my.noveldokusha.network.interceptors.ChromeHeadersInterceptor
import my.noveldokusha.network.interceptors.GLOBAL_USER_AGENT
import my.noveldokusha.network.interceptors.UAPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewUserAgentHelperTest {

    private val defaultWebViewUa =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP1A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/149.0.6789.10 Mobile Safari/537.36"

    private val normalizedChromeUa =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP1A) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.6789.10 Mobile Safari/537.36"

    @Test
    fun `normalize strips wv and Version 4_0 while preserving engine version and mobile token`() {
        val normalized = WebViewUserAgentHelper.normalize(defaultWebViewUa)
        assertEquals(normalizedChromeUa, normalized)
        assertFalse(WebViewUserAgentHelper.looksLikeWebView(normalized))
        // Idempotent when called twice
        assertEquals(normalized, WebViewUserAgentHelper.normalize(normalized))
    }

    @Test
    fun `blank or identical UA resolves to normalized device UA`() {
        assertEquals(
            normalizedChromeUa,
            WebViewUserAgentHelper.resolveEffectiveUserAgent("", defaultWebViewUa, isBypassMode = true),
        )
        assertEquals(
            normalizedChromeUa,
            WebViewUserAgentHelper.resolveEffectiveUserAgent(defaultWebViewUa, defaultWebViewUa, isBypassMode = false),
        )
    }

    @Test
    fun `bypass mode rejects desktop and Firefox presets in favor of normalized mobile UA`() {
        assertTrue(WebViewUserAgentHelper.isIncompatibleWithAndroidWebView(UAPresets.CHROME_150_WINDOWS))
        assertTrue(WebViewUserAgentHelper.isIncompatibleWithAndroidWebView(UAPresets.FIREFOX_152_ANDROID))
        assertFalse(WebViewUserAgentHelper.isIncompatibleWithAndroidWebView(UAPresets.CHROME_150_ANDROID))

        val resolved = WebViewUserAgentHelper.resolveEffectiveUserAgent(
            requestedUserAgent = UAPresets.CHROME_150_WINDOWS,
            systemDefaultUserAgent = defaultWebViewUa,
            isBypassMode = true,
        )
        assertEquals(normalizedChromeUa, resolved)
    }

    @Test
    fun `toDesktop preserves engine version and toggles desktop viewport detection`() {
        val desktop = WebViewUserAgentHelper.toDesktop(normalizedChromeUa)
        assertTrue(desktop.startsWith("Mozilla/5.0 (X11; Linux x86_64)"))
        assertTrue(desktop.contains("Chrome/149.0.6789.10"))
        assertFalse(desktop.contains("Mobile"))
        assertTrue(WebViewUserAgentHelper.isDesktopUserAgent(desktop))
        assertFalse(WebViewUserAgentHelper.isDesktopUserAgent(normalizedChromeUa))
    }

    @Test
    fun `buildAlignedMetadata never exposes Android WebView and preserves version`() {
        val metadata = WebViewUserAgentHelper.buildAlignedMetadata(
            current = null,
            userAgent = normalizedChromeUa,
        )!!

        assertEquals("Android", metadata.platform)
        assertTrue(metadata.isMobile)
        assertEquals("149.0.6789.10", metadata.fullVersion)
        assertTrue(metadata.brandVersionList.any { it.brand == "Google Chrome" && it.majorVersion == "149" })
        assertTrue(metadata.brandVersionList.any { it.brand == "Chromium" && it.majorVersion == "149" })
        assertFalse(metadata.brandVersionList.any { it.brand == "Android WebView" })
    }

    @Test
    fun `default global UA uses Chrome 149`() {
        assertTrue(GLOBAL_USER_AGENT.contains("Chrome/149.0.0.0"))
        assertTrue(GLOBAL_USER_AGENT.contains("Mobile"))
    }

    @Test
    fun `X-Requested-With package spoofing is strictly scoped to Chromium stack frames`() {
        val chromiumStack = arrayOf(
            StackTraceElement("my.noveldokusha.App", "getPackageName", "App.kt", 10),
            StackTraceElement("org.chromium.base.BuildInfo", "getAll", "BuildInfo.java", 42),
        )
        val apkInfoStack = arrayOf(
            StackTraceElement("my.noveldokusha.App", "getPackageName", "App.kt", 10),
            StackTraceElement("org.chromium.base.ApkInfo", "<init>", "ApkInfo.java", 15),
        )
        val unrelatedStack = arrayOf(
            StackTraceElement("my.noveldokusha.App", "getPackageName", "App.kt", 10),
            StackTraceElement("androidx.work.impl.WorkManagerImpl", "getInstance", "WorkManagerImpl.java", 88),
        )

        assertTrue(WebViewUserAgentHelper.isChromiumXRequestedWithCall(chromiumStack))
        assertTrue(WebViewUserAgentHelper.isChromiumXRequestedWithCall(apkInfoStack))
        assertFalse(WebViewUserAgentHelper.isChromiumXRequestedWithCall(unrelatedStack))
    }

    @Test
    fun `ChromeHeadersInterceptor uses Android WebView brand only when wv token present`() {
        val wvHeader = ChromeHeadersInterceptor.secChUa(149, edge = false, isWebView = true)
        val chromeHeader = ChromeHeadersInterceptor.secChUa(149, edge = false, isWebView = false)

        assertTrue(wvHeader.contains("\"Android WebView\";v=\"149\""))
        assertTrue(chromeHeader.contains("\"Google Chrome\";v=\"149\""))
        assertFalse(chromeHeader.contains("Android WebView"))
    }
}
