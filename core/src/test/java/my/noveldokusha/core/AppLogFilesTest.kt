package my.noveldokusha.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppLogFilesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun readTailFromFile_readsWholeFileWhenWithinLimit() {
        val file = tempFolder.newFile("novela_crash.txt")
        val content = "=== CRASH ===\njava.lang.IllegalStateException: boom\n"
        file.writeText(content, Charsets.UTF_8)

        val result = AppLogFiles.readTailFromFile("novela_crash.txt", file, maxBytes = 1024)

        assertEquals("novela_crash.txt", result.label)
        assertEquals(content, result.content)
        assertEquals(content.toByteArray(Charsets.UTF_8).size.toLong(), result.totalBytes)
        assertFalse(result.isTruncated)
    }

    @Test
    fun readTailFromFile_tailsCleanLineBoundaryAndUtf8WhenExceedingLimit() {
        val file = tempFolder.newFile("app.log")
        val lines = (1..20).joinToString("\n") { idx ->
            "2026-01-01 00:00:%02d E/Tag: halo dunia — line $idx".format(idx)
        } + "\n"
        file.writeText(lines, Charsets.UTF_8)

        val result = AppLogFiles.readTailFromFile("app.log", file, maxBytes = 160)

        assertTrue(result.isTruncated)
        assertTrue(result.content.contains("line 20"))
        assertFalse(result.content.startsWith("ine "))
        assertFalse(result.content.contains('\uFFFD'))
    }

    @Test
    fun formatEntriesForClipboard_preservesCrashLogWhenTotalExceedsBudget() {
        val crash = AppLogFiles.LogEntryContent(
            label = "novela_crash.txt",
            content = "=== CRASH ===\nNullPointerException at Foo.bar",
            totalBytes = 47L,
            isTruncated = false,
        )
        val appLog = AppLogFiles.LogEntryContent(
            label = "app.log",
            content = (1..40).joinToString("\n") { "log line number $it with padding text" },
            totalBytes = 1500L,
            isTruncated = false,
        )

        val (formatted, truncated) = AppLogFiles.formatEntriesForClipboard(
            entries = listOf(crash, appLog),
            maxTotalChars = 300,
        )

        assertTrue(truncated)
        assertTrue(formatted.length <= 300)
        assertTrue("Crash log must be preserved at top", formatted.contains("NullPointerException at Foo.bar"))
        assertTrue("Tail of app.log should be retained", formatted.contains("log line number 40"))
    }

    @Test
    fun sanitizeForTextLog_stripsNulAndControlBytesPreservingNewlinesAndTabs() {
        val raw = "ok\u0000text\u0007\u001B\nline2\tindented"
        val cleaned = AppLogFiles.sanitizeForTextLog(raw)

        assertFalse(cleaned.contains('\u0000'))
        assertFalse(cleaned.contains('\u0007'))
        assertFalse(cleaned.contains('\u001B'))
        assertTrue(cleaned.contains("\nline2\tindented"))
    }

    @Test
    fun formatBodyPreview_replacesBinaryOrEncodedPayloadsAndKeepsHtml() {
        val gzipGarbage = "\u001F\uFFFD\u0000\u0008binary\u0003\uFFFD"
        assertEquals(
            "<binary/encoded (gzip)>",
            AppLogFiles.formatBodyPreview(gzipGarbage, contentEncoding = "gzip"),
        )

        val html = "<!DOCTYPE html>\n<html>\t<title>Just a moment...</title></html>"
        assertEquals(
            "<!DOCTYPE html> <html> <title>Just a moment...</title></html>",
            AppLogFiles.formatBodyPreview(html, contentEncoding = null),
        )
    }

    @Test
    fun truncateUrlForLog_capsOverlongUrlsCleanly() {
        val shortUrl = "https://example.com/book/1"
        assertEquals(shortUrl, AppLogFiles.truncateUrlForLog(shortUrl))
        assertEquals("null", AppLogFiles.truncateUrlForLog(null))

        val hugeUrl = "https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/g/pat/" + "a".repeat(300)
        val truncated = AppLogFiles.truncateUrlForLog(hugeUrl, maxLength = 80)
        assertEquals(80 + "...<truncated>".length, truncated.length)
        assertTrue(truncated.endsWith("...<truncated>"))
    }
}
