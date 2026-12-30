package my.noveldokusha.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeckoCookieJarTest {

    @Test
    fun `replaceFromExtension maps domain, flags, expiration and filters by url`() {
        val jar = GeckoCookieJar()
        val futureSec = (System.currentTimeMillis() / 1000L) + 3600L

        val payload = JSONObject().apply {
            put("cookies", JSONArray().apply {
                put(JSONObject().apply {
                    put("name", "cf_clearance")
                    put("value", "abc123")
                    put("domain", ".Example.COM")
                    put("path", "/")
                    put("secure", true)
                    put("httpOnly", true)
                    put("hostOnly", false)
                    put("expirationDate", futureSec.toDouble())
                })
                put(JSONObject().apply {
                    put("name", "expired_tok")
                    put("value", "old")
                    put("domain", "example.com")
                    put("expirationDate", 1000.0)
                })
                put(JSONObject().apply {
                    put("name", "")
                    put("value", "invalid")
                    put("domain", "example.com")
                })
            })
        }

        jar.replaceFromExtension(payload)

        val targetUrl = "https://sub.example.com/novel/1".toHttpUrl()
        val matched = jar.loadForRequest(targetUrl)
        assertEquals(1, matched.size)
        val cf = matched.first()
        assertEquals("cf_clearance", cf.name)
        assertEquals("abc123", cf.value)
        assertEquals("example.com", cf.domain)
        assertTrue(cf.secure)
        assertTrue(cf.httpOnly)
        assertEquals(futureSec * 1000L, cf.expiresAt)
        assertTrue(jar.hasCfClearance(targetUrl))

        val dump = jar.verifyCookies(targetUrl)
        assertTrue(dump.contains("cf_clearance"))
        assertTrue(dump.contains("hasCfClearance=true"))

        // HTTP should not receive Secure cookie
        assertEquals(0, jar.loadForRequest("http://sub.example.com/".toHttpUrl()).size)

        // saveFromResponse is no-op
        jar.saveFromResponse(
            targetUrl,
            listOf(Cookie.Builder().name("extra").value("1").domain("example.com").build())
        )
        assertEquals(1, jar.loadForRequest(targetUrl).size)

        jar.clear()
        assertFalse(jar.hasCfClearance(targetUrl))
        assertEquals(0, jar.loadForRequest(targetUrl).size)
    }
}
