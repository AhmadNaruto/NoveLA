package my.noveldokusha.core

import android.content.Context
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shared coordinator for application log files (`app.log`, `app.log.1`, `novela_crash.txt`),
 * synchronizing concurrent writes/rotations in FileTree with Settings export & clear actions.
 */
object AppLogFiles {
    val lock = Any()

    data class LogEntryContent(
        val label: String,
        val content: String,
        val totalBytes: Long,
        val isTruncated: Boolean,
    )

    const val MAX_VIEW_BYTES: Int = 128 * 1024
    const val MAX_CLIPBOARD_CHARS: Int = 256 * 1024

    private const val LOGS_SUBDIR = "logs"
    private const val APP_LOG_NAME = "app.log"
    private const val APP_LOG_ROTATED_NAME = "app.log.1"
    private const val CRASH_LOG_NAME = "novela_crash.txt"

    fun logsDir(context: Context): File = File(context.filesDir, LOGS_SUBDIR)

    fun appLogFile(context: Context): File = File(logsDir(context), APP_LOG_NAME)

    fun defaultExportFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "novela_logs_$stamp.txt"
    }

    private fun logFileEntries(context: Context): List<Pair<String, File>> {
        val dir = logsDir(context)
        val entries = mutableListOf(
            "novela_crash.txt" to File(dir, CRASH_LOG_NAME),
        )
        context.getExternalFilesDir(null)?.let { extDir ->
            val extCrash = File(extDir, CRASH_LOG_NAME)
            if (extCrash.absolutePath != File(dir, CRASH_LOG_NAME).absolutePath) {
                entries.add("novela_crash.txt (external)" to extCrash)
            }
        }
        entries.add(APP_LOG_ROTATED_NAME to File(dir, APP_LOG_ROTATED_NAME))
        entries.add(APP_LOG_NAME to File(dir, APP_LOG_NAME))
        return entries
    }

    fun collectExistingLogFiles(context: Context): List<Pair<String, File>> =
        logFileEntries(context).filter { (_, file) -> file.isFile && file.length() > 0L }

    fun hasLogs(context: Context): Boolean = synchronized(lock) {
        collectExistingLogFiles(context).isNotEmpty()
    }

    fun getTotalLogsSizeBytes(context: Context): Long = synchronized(lock) {
        logFileEntries(context).sumOf { (_, file) -> if (file.isFile) file.length() else 0L }
    }

    fun exportLogsToUri(context: Context, uri: Uri): Boolean = synchronized(lock) {
        val existing = collectExistingLogFiles(context)
        if (existing.isEmpty()) return false
        return try {
            val stream = try {
                context.contentResolver.openOutputStream(uri, "wt")
            } catch (_: Exception) {
                null
            } ?: context.contentResolver.openOutputStream(uri) ?: return false
            BufferedOutputStream(stream).use { out ->
                val buf = ByteArray(4096)
                existing.forEachIndexed { idx, (label, file) ->
                    if (idx > 0) out.write('\n'.code)
                    out.write("=== $label ===\n".toByteArray(Charsets.UTF_8))
                    FileInputStream(file).use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    out.write('\n'.code)
                }
                out.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun clearLogs(context: Context) {
        synchronized(lock) {
            logFileEntries(context).forEach { (_, file) ->
                if (file.exists()) {
                    file.delete()
                }
            }
        }
    }

    fun readLogsForViewing(
        context: Context,
        maxBytesPerFile: Int = MAX_VIEW_BYTES,
    ): List<LogEntryContent> = synchronized(lock) {
        collectExistingLogFiles(context).map { (label, file) ->
            readTailFromFile(label = label, file = file, maxBytes = maxBytesPerFile)
        }
    }

    internal fun readTailFromFile(
        label: String,
        file: File,
        maxBytes: Int = MAX_VIEW_BYTES,
    ): LogEntryContent {
        if (maxBytes <= 0 || !file.isFile) {
            return LogEntryContent(label = label, content = "", totalBytes = 0L, isTruncated = false)
        }
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val length = raf.length()
                if (length <= 0L) {
                    return@use LogEntryContent(label = label, content = "", totalBytes = 0L, isTruncated = false)
                }
                if (length <= maxBytes) {
                    val bytes = ByteArray(length.toInt())
                    raf.readFully(bytes)
                    return@use LogEntryContent(
                        label = label,
                        content = sanitizeForTextLog(String(bytes, Charsets.UTF_8)),
                        totalBytes = length,
                        isTruncated = false,
                    )
                }
                raf.seek(length - maxBytes)
                val bytes = ByteArray(maxBytes)
                raf.readFully(bytes)
                var offset = 0
                while (offset < bytes.size && offset < 3 && (bytes[offset].toInt() and 0xC0) == 0x80) {
                    offset++
                }
                val raw = sanitizeForTextLog(String(bytes, offset, bytes.size - offset, Charsets.UTF_8))
                val firstNewline = raw.indexOf('\n')
                val aligned = if (firstNewline in 0 until raw.length - 1) {
                    raw.substring(firstNewline + 1)
                } else {
                    raw
                }
                LogEntryContent(
                    label = label,
                    content = aligned,
                    totalBytes = length,
                    isTruncated = true,
                )
            }
        } catch (_: Exception) {
            LogEntryContent(label = label, content = "", totalBytes = 0L, isTruncated = false)
        }
    }

    fun formatEntriesForClipboard(
        entries: List<LogEntryContent>,
        maxTotalChars: Int = MAX_CLIPBOARD_CHARS,
    ): Pair<String, Boolean> {
        if (entries.isEmpty() || maxTotalChars <= 0) return "" to false
        var truncated = entries.any { it.isTruncated }

        val combined = if (entries.size == 1) {
            entries.first().content
        } else {
            entries.joinToString("\n\n") { entry ->
                "=== ${entry.label} ===\n${entry.content}"
            }
        }
        if (combined.length <= maxTotalChars) {
            return combined to truncated
        }

        truncated = true
        if (entries.size == 1) {
            return tailAlignedToLine(combined, maxTotalChars) to true
        }

        // Preserve crash sections first so large app.log tails cannot push crash traces out.
        val crashEntries = entries.filter { it.label.startsWith(CRASH_LOG_NAME) }
        val otherEntries = entries.filterNot { it.label.startsWith(CRASH_LOG_NAME) }

        val builder = StringBuilder()
        var remaining = maxTotalChars

        for (entry in crashEntries) {
            val section = "=== ${entry.label} ===\n${entry.content}"
            val sep = if (builder.isNotEmpty()) "\n\n" else ""
            if (sep.length + section.length <= remaining) {
                builder.append(sep).append(section)
                remaining -= (sep.length + section.length)
            } else {
                val allowed = (remaining - sep.length - entry.label.length - 9).coerceAtLeast(0)
                if (allowed > 0) {
                    builder.append(sep)
                        .append("=== ").append(entry.label).append(" ===\n")
                        .append(entry.content.take(allowed))
                }
                remaining = 0
                break
            }
        }

        if (remaining > 64 && otherEntries.isNotEmpty()) {
            val othersJoined = otherEntries.joinToString("\n\n") { entry ->
                "=== ${entry.label} ===\n${entry.content}"
            }
            val sep = if (builder.isNotEmpty()) "\n\n" else ""
            val avail = remaining - sep.length
            if (avail > 0) {
                val body = if (othersJoined.length <= avail) {
                    othersJoined
                } else {
                    tailAlignedToLine(othersJoined, avail)
                }
                if (body.isNotEmpty()) {
                    builder.append(sep).append(body)
                }
            }
        }

        return builder.toString() to true
    }

    private fun tailAlignedToLine(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val tail = text.substring(text.length - maxChars)
        val firstNewline = tail.indexOf('\n')
        return if (firstNewline in 0 until tail.length - 1) {
            tail.substring(firstNewline + 1)
        } else {
            tail
        }
    }

    /**
     * Strips NUL and non-printable ASCII control characters (keeping tab, CR, LF)
     * so log files remain valid plain text and never degrade into binary output.
     */
    fun sanitizeForTextLog(text: String): String {
        if (text.none { ch -> ch.code < 0x20 && ch != '\n' && ch != '\r' && ch != '\t' }) {
            return text
        }
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when {
                ch == '\n' || ch == '\r' || ch == '\t' || ch.code >= 0x20 -> sb.append(ch)
                else -> sb.append(' ')
            }
        }
        return sb.toString()
    }

    /**
     * Formats an HTTP response body snippet for error logs, replacing compressed/binary
     * payloads with a short placeholder instead of writing binary/NUL bytes to disk.
     */
    fun formatBodyPreview(
        body: String,
        contentEncoding: String? = null,
        maxChars: Int = 160,
    ): String {
        if (body.isEmpty() || maxChars <= 0) return ""
        val sample = body.take(maxChars)
        val nonPrintableCount = sample.count { ch ->
            ch == '\uFFFD' || (ch.code < 0x20 && ch != '\n' && ch != '\r' && ch != '\t')
        }
        val encodingTag = contentEncoding?.trim()?.takeIf { it.isNotEmpty() }
        if ((encodingTag != null && nonPrintableCount > 0) || nonPrintableCount * 4 > sample.length) {
            return if (encodingTag != null) "<binary/encoded ($encodingTag)>" else "<binary/encoded>"
        }
        return sanitizeForTextLog(sample)
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    /**
     * Truncates overly long diagnostic URLs (e.g. Cloudflare PAT challenge tokens)
     * so individual log lines stay readable.
     */
    fun truncateUrlForLog(url: String?, maxLength: Int = 200): String {
        if (url == null) return "null"
        if (maxLength <= 0 || url.length <= maxLength) return url
        return url.take(maxLength) + "...<truncated>"
    }

    private val WHITESPACE_REGEX = Regex("\\s+")
}
