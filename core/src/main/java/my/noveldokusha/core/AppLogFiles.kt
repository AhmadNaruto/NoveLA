package my.noveldokusha.core

import android.content.Context
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shared coordinator for application log files (`app.log`, `app.log.1`, `novela_crash.txt`),
 * synchronizing concurrent writes/rotations in FileTree with Settings export & clear actions.
 */
object AppLogFiles {
    val lock = Any()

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
}
