package my.noveldokusha.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScraperCookieJarTest {

    @Test
    fun `host-only cookie omits Domain attribute and saves under request host`() {
        val url = "https://sub.example.com/books/1".toHttpUrl()
        val cookie = Cookie.parse(url, "sid=abc123; Path=/; HttpOnly; Secure")!!

        assertTrue(cookie.hostOnly)
        val header = ScraperCookieJar.formatSetCookieHeader(cookie, null)
        assertFalse(header.contains("Domain="))
        assertEquals("sid=abc123; Path=/; Secure; HttpOnly", header)
        assertEquals("https://sub.example.com", ScraperCookieJar.cookieSaveTargetUrl(url, cookie))
    }

    @Test
    fun `domain cookie preserves Domain attribute and saves under cookie domain`() {
        val url = "https://sub.example.com/books/1".toHttpUrl()
        val cookie = Cookie.parse(url, "cf_clearance=xyz; Domain=.example.com; Path=/; Secure")!!

        assertFalse(cookie.hostOnly)
        val header = ScraperCookieJar.formatSetCookieHeader(cookie, "Wed, 01 Jan 2027 00:00:00 GMT")
        assertTrue(header.contains("; Domain=example.com"))
        assertTrue(header.contains("; Expires=Wed, 01 Jan 2027 00:00:00 GMT"))
        assertEquals("https://example.com", ScraperCookieJar.cookieSaveTargetUrl(url, cookie))
    }
}
