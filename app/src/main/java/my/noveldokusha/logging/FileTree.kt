package my.noveldokusha.logging

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import my.noveldokusha.core.AppLogFiles
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Timber.Tree that asynchronously appends logs to a file via a bounded [Channel]
 * so callers on Main/OkHttp threads never block on disk I/O.
 * Only logs at or above [minPriority] are written.
 * On overflow the current file is kept as `<name>.1` (one previous copy),
 * so crash reports from the session before rotation are not lost.
 */
class FileTree(
    private val file: File,
    private val minPriority: Int = Log.WARN,
    private val maxFileSizeBytes: Long = MAX_FILE_SIZE
) : Timber.Tree() {

    private data class QueuedLog(
        val timestampMs: Long,
        val level: String,
        val tag: String?,
        val message: String,
        val throwable: Throwable?,
    )

    private val queue = Channel<QueuedLog>(
        capacity = QUEUE_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private val writerScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1)
    )

    init {
        writerScope.launch {
            synchronized(AppLogFiles.lock) {
                try {
                    file.parentFile?.mkdirs()
                    rotateIfNeeded()
                } catch (_: Exception) {
                    // Ignore log dir/rotation failure during startup
                }
            }
            for (entry in queue) {
                writeEntry(entry)
            }
        }
    }

    override fun isLoggable(tag: String?, priority: Int): Boolean = priority >= minPriority

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        val level = when (priority) {
            Log.ERROR -> "E"
            Log.WARN -> "W"
            Log.INFO -> "I"
            Log.DEBUG -> "D"
            else -> "V"
        }
        val resolvedTag = tag ?: inferCallerTag()
        queue.trySend(
            QueuedLog(
                timestampMs = System.currentTimeMillis(),
                level = level,
                tag = resolvedTag,
                message = message,
                throwable = t,
            )
        )
    }

    private fun inferCallerTag(): String {
        val element = Throwable().stackTrace.firstOrNull { frame ->
            !isIgnoredLogFrame(frame.className)
        } ?: return "unknown"
        val simpleName = element.className.substringAfterLast('.').substringBefore('$')
        return simpleName.take(MAX_TAG_LENGTH).ifEmpty { "unknown" }
    }

    private fun isIgnoredLogFrame(className: String): Boolean {
        if (IGNORED_CLASS_PREFIXES.any { className.startsWith(it) }) return true
        return IGNORED_EXACT_CLASSES.any { exact ->
            className == exact || className.startsWith("$exact\$")
        }
    }

    private fun writeEntry(entry: QueuedLog) {
        synchronized(AppLogFiles.lock) {
            try {
                file.parentFile?.mkdirs()
                rotateIfNeeded()
                val timestamp = DATE_FORMAT.format(Date(entry.timestampMs))
                val fullMessage = appendThrowableStackIfMissing(entry.message, entry.throwable)
                val sanitized = AppLogFiles.sanitizeForTextLog(fullMessage)
                val line = "$timestamp ${entry.level}/${entry.tag ?: "unknown"}: $sanitized\n"
                file.appendText(line)
            } catch (_: Exception) {
                // Swallow — logging should never crash the app
            }
        }
    }

    /**
     * Timber's prepareLog() already appends the throwable stack trace into [message]
     * before invoking log(). Only append here when a caller passes [t] directly without
     * Timber having embedded it yet, preventing duplicate stack traces.
     */
    internal fun appendThrowableStackIfMissing(message: String, t: Throwable?): String {
        if (t == null) return message
        val stack = t.stackTraceToString().trimEnd()
        if (stack.isEmpty() || message.contains(stack)) return message
        return if (message.isEmpty()) stack else "$message\n$stack"
    }

    // Must be called only while holding AppLogFiles.lock.
    private fun rotateIfNeeded() {
        if (!file.exists() || file.length() <= maxFileSizeBytes) return
        val backup = File(file.parentFile, file.name + ".1")
        backup.delete()
        file.renameTo(backup)
    }

    companion object {
        // Guarded by AppLogFiles.lock (called exclusively inside writeEntry).
        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        private const val MAX_FILE_SIZE = 5L * 1024 * 1024 // 5 MB
        private const val QUEUE_CAPACITY = 256
        private const val MAX_TAG_LENGTH = 40

        private val IGNORED_CLASS_PREFIXES = listOf(
            "timber.log.",
            "my.noveldokusha.logging.",
            "kotlin.coroutines.jvm.internal.",
        )

        // Include runtime class names so R8-obfuscated Timber/FileTree frames are still skipped.
        private val IGNORED_EXACT_CLASSES = listOf(
            Timber::class.java.name,
            Timber.Tree::class.java.name,
            Timber.Forest::class.java.name,
            FileTree::class.java.name,
        )
    }
}
