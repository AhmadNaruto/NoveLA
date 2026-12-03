package my.noveldokusha.features.reader.tools

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.util.Collections

internal sealed interface CopyStreamResult {
    data object Success : CopyStreamResult
    data object OpenFailed : CopyStreamResult
    data object SizeExceeded : CopyStreamResult
}

internal fun queryUriDisplayName(context: Context, uri: Uri, fallback: String): String =
    context.contentResolver.query(uri, null, null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else null
            } else null
        }
        ?: uri.lastPathSegment
        ?: fallback

internal fun copyUriStreamWithLimit(
    context: Context,
    uri: Uri,
    dest: File,
    maxBytes: Int,
): CopyStreamResult {
    val input = context.contentResolver.openInputStream(uri)
        ?: return CopyStreamResult.OpenFailed

    val buffer = ByteArray(8192)
    var totalBytes = 0L
    try {
        input.use { stream ->
            dest.outputStream().use { out ->
                while (true) {
                    val read = stream.read(buffer)
                    if (read == -1) break
                    totalBytes += read
                    if (totalBytes > maxBytes) {
                        dest.delete()
                        return CopyStreamResult.SizeExceeded
                    }
                    out.write(buffer, 0, read)
                }
            }
        }
    } catch (t: Throwable) {
        dest.delete()
        throw t
    }
    return CopyStreamResult.Success
}

internal fun <K, V> boundedLruMap(maxEntries: Int): MutableMap<K, V> =
    Collections.synchronizedMap(
        object : LinkedHashMap<K, V>(maxEntries + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
                size > maxEntries
        }
    )
