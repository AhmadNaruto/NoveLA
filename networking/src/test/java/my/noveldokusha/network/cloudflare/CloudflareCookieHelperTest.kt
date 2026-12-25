package my.noveldokusha.network.cloudflare

import okhttp3.HttpUrl.Companion.toHttpUrl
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
    fun `clearClearanceCookies expires cf_clearance on root, cdn-cgi, parent domains, and partitioned cookies`() {
        val store = FakeCookieStore().apply {
            cookiesByUrl["https://www.fucknovelpia.com/chapter.php"] = "cf_clearance=old; theme=dark"
        }

        CloudflareCookieHelper.clearClearanceCookies(
            targetUrl = "https://www.fucknovelpia.com/chapter.php",
            store = store,
        )

        assertTrue(store.entries.any { it.first == "https://www.fucknovelpia.com/" && it.second.contains("cf_clearance=; Max-Age=0; Path=/") })
        assertTrue(store.entries.any { it.first == "https://www.fucknovelpia.com/cdn-cgi/" && it.second.contains("Path=/cdn-cgi/") })
        assertTrue(store.entries.any { it.second.contains("Domain=.fucknovelpia.com") })
        assertTrue(store.entries.any { it.second.contains("SameSite=None; Partitioned") })
        assertEquals(1, store.flushedCount)
    }

    @Test
    fun `removeCookies deletes all matching cookies not just first match and flushes`() {
        val store = FakeCookieStore().apply {
            cookiesByUrl["https://sub.example.com/"] = "cf_clearance=c1; __cf_bm=b1; keep=ok"
            cookiesByUrl["https://sub.example.com/path"] = "cf_clearance=c1; session=s1"
        }

        val removedCount = CloudflareCookieHelper.removeCookies(
            targetUrl = "https://sub.example.com/path".toHttpUrl(),
            cookieNames = listOf("cf_clearance", "__cf_bm"),
            maxAge = 0,
            store = store,
        )

        assertEquals(2, removedCount)
        assertTrue(store.entries.any { it.second.startsWith("cf_clearance=; Max-Age=0") })
        assertTrue(store.entries.any { it.second.startsWith("__cf_bm=; Max-Age=0") })
        assertFalse(store.entries.any { it.second.startsWith("keep=") || it.second.startsWith("session=") })
        assertTrue(store.entries.any { it.second.contains("Domain=.example.com") })
        assertTrue(store.entries.any { it.second.contains("Domain=sub.example.com") })
        assertEquals(1, store.flushedCount)
    }
}
