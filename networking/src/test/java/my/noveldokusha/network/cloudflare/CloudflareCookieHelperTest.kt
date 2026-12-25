package my.noveldokusha.network.cloudflare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudflareCookieHelperTest {

    private class FakeCookieStore : CloudflareCookieStore {
        val entries = mutableListOf<Pair<String, String>>()
        val cookiesByUrl = mutableMapOf<String, String>()
        var flushedCount = 0

        override fun getCookie(url: String): String? = cookiesByUrl[url]

        override fun setCookie(url: String, setCookieValue: String) {
            entries.add(url to setCookieValue)
        }

        override fun flush() {
            flushedCount++
        }
    }

    @Test
    fun `normalizes cf_clearance from cdn-cgi path to root path`() {
        val store = FakeCookieStore().apply {
            cookiesByUrl["https://fucknovelpia.com/cdn-cgi/"] = "cf_clearance=abc123; __cf_bm=xyz"
            cookiesByUrl["https://fucknovelpia.com/"] = "session=keepme"
        }

        val header = CloudflareCookieHelper.normalizeAndStoreCookies(
            targetUrl = "https://fucknovelpia.com/chapter.php?hash=1&ch=0001",
            store = store,
            nowMs = 1_700_000_000_000L,
        )

        assertTrue(CloudflareCookieHelper.hasCfClearance(header))
        assertTrue(header.contains("cf_clearance=abc123"))
        assertTrue(header.contains("session=keepme"))
        assertTrue(store.entries.any { it.first == "https://fucknovelpia.com/" && it.second.contains("Domain=.fucknovelpia.com; Path=/") })
        assertTrue(store.entries.any { it.first == "https://fucknovelpia.com/" && it.second.contains("cf_clearance=abc123; Path=/") })
        assertEquals(1, store.flushedCount)
    }

    @Test
    fun `clearClearanceCookies expires cf_clearance on root and cdn-cgi`() {
        val store = FakeCookieStore()

        CloudflareCookieHelper.clearClearanceCookies(
            targetUrl = "https://www.fucknovelpia.com/chapter.php",
            store = store,
        )

        assertTrue(store.entries.any { it.first == "https://www.fucknovelpia.com/" && it.second.contains("cf_clearance=; Max-Age=0; Path=/") })
        assertTrue(store.entries.any { it.first == "https://www.fucknovelpia.com/cdn-cgi/" && it.second.contains("Path=/cdn-cgi/") })
        assertTrue(store.entries.any { it.second.contains("Domain=.fucknovelpia.com") })
        assertFalse(store.entries.isEmpty())
        assertEquals(1, store.flushedCount)
    }
}
