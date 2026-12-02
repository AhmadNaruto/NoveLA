package my.noveldokusha.features.chapterslist

import org.junit.Assert.assertEquals
import org.junit.Test

class ChaptersRepositoryKtTest {

    // ─── formatBytes ─────────────────────────────────────────────────────────

    @Test
    fun `formatBytes formats bytes, kb and mb`() {
        assertEquals("512 B", formatBytes(512))
        assertEquals("2 KB", formatBytes(1536)) // 1.5 KB округляется до целых
        assertEquals("2.0 MB", formatBytes(2 * 1024 * 1024))
        assertEquals("0 B", formatBytes(0))
    }
}