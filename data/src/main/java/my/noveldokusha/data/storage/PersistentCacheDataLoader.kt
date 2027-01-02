package my.noveldokusha.data.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import my.noveldokusha.core.Response
import my.noveldokusha.core.flatMapError
import my.noveldokusha.core.tryAsResponse
import my.noveldokusha.core.utils.AppJson
import timber.log.Timber
import java.io.File

class PersistentCacheDataLoader<T>(
    private val cacheFile: File,
    private val serializer: KSerializer<T>,
) {
    private suspend fun hasFile(): Boolean = withContext(Dispatchers.IO) { cacheFile.exists() }
    private suspend fun getFileContent(): Response<T> = tryAsResponse {
        withContext(Dispatchers.IO) {
            AppJson.decodeFromString(serializer, cacheFile.readText())
        }
    }

    private suspend fun set(value: T) = tryAsResponse {
        withContext(Dispatchers.IO) {
            cacheFile.writeText(AppJson.encodeToString(serializer, value))
        }
    }

    private suspend fun cache(fn: suspend () -> Response<T>): Response<T> {
        return when {
            hasFile() -> getFileContent()
                .onError { Timber.e(it.exception, it.message) }
                .flatMapError { fn() }
            else -> fn()
        }.onSuccess { set(it) }
    }

    suspend fun fetch(
        tryCache: Boolean = true,
        getRemote: suspend PersistentCacheDataLoader<T>.() -> Response<T>
    ): Response<T> = if (tryCache) cache { getRemote() } else getRemote()
}

