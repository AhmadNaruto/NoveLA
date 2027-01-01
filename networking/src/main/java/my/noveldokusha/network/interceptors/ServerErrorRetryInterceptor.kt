package my.noveldokusha.network.interceptors

import my.noveldokusha.core.domain.CloudfareVerificationBypassFailedException
import okhttp3.Interceptor
import okhttp3.Response
import timber.log.Timber
import java.io.IOException

/**
 * Маркер запроса с жёстким бюджетом: его ставит NetworkClient.callWithTimeout
 * через Request.Builder.tag(). Живёт тег только внутри OkHttp — не сериализуется
 * и по проводу не уходит, это чисто локальный сигнал интерсепторам о том, что
 * ретраи и backoff-сон здесь запрещены (бюджет не выдержит).
 */
object BudgetedCall

/**
 * Retry для transient server errors (429/502/503/504) с экспоненциальным backoff и поддержкой Retry-After.
 * Ретраит только GET-запросы (идемпотентные).
 */
class ServerErrorRetryInterceptor(
    private val maxRetries: Int = 4,
    private val initialBackoffMs: Long = 500,
    private val retryIoExceptions: Boolean = true,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.method.equals("GET", ignoreCase = true)) {
            return chain.proceed(request)
        }
        // Cache-only запрос (Coil офлайн: only-if-cached) — OkHttp отвечает
        // 504 из кэша мгновенно и в сеть не ходит.
        if (request.header("Cache-Control")?.contains("only-if-cached") == true) {
            return chain.proceed(request)
        }
        // Вызов с жёстким бюджетом (NetworkClient.callWithTimeout) — одна попытка
        // без ретраев и без backoff-сна.
        if (request.tag(BudgetedCall::class.java) != null) {
            return chain.proceed(request)
        }

        var lastResponse: Response? = null
        var lastException: IOException? = null

        repeat(maxRetries + 1) { attempt ->
            if (chain.call().isCanceled()) {
                throw IOException("Canceled")
            }

            val response = try {
                chain.proceed(request)
            } catch (e: IOException) {
                // CF-обход терминален; если retryIoExceptions == false, сетевые сбои
                // ретраит верхний цикл ScraperNetworkClient.call() без двойного умножения.
                if (e is CloudfareVerificationBypassFailedException || !retryIoExceptions) throw e
                lastException = e
                null
            }

            if (response != null && !isRetryable(response.code)) {
                return response
            }

            if (attempt < maxRetries) {
                val backoff = resolveBackoffMs(response, attempt)
                // Закрываем ДО sleep и ДО следующего chain.proceed, чтобы не держать соединение.
                response?.close()
                Timber.d("ServerErrorRetry: ${response?.code ?: "exception"} on ${request.url.host}, retry ${attempt + 1}/$maxRetries in ${backoff}ms")
                sleepCancellable(backoff, chain)
            } else {
                lastResponse = response
            }
        }

        lastResponse?.let { return it }
        throw lastException ?: IOException("All retries exhausted")
    }

    private fun resolveBackoffMs(response: Response?, attempt: Int): Long {
        val retryAfterSeconds = response?.header("Retry-After")?.trim()?.toLongOrNull()
        if (retryAfterSeconds != null && retryAfterSeconds > 0) {
            return (retryAfterSeconds * 1000L).coerceIn(100L, MAX_RETRY_AFTER_MS)
        }
        return (initialBackoffMs * (1L shl attempt)).coerceAtMost(MAX_BACKOFF_MS)
    }

    private fun sleepCancellable(totalMs: Long, chain: Interceptor.Chain) {
        if (totalMs <= 0L) return
        var remaining = totalMs
        while (remaining > 0L) {
            if (chain.call().isCanceled()) throw IOException("Canceled")
            val slice = minOf(remaining, SLEEP_SLICE_MS)
            Thread.sleep(slice)
            remaining -= slice
        }
    }

    private fun isRetryable(code: Int): Boolean = code in RETRYABLE_CODES

    companion object {
        private const val MAX_BACKOFF_MS = 3_000L
        private const val MAX_RETRY_AFTER_MS = 5_000L
        private const val SLEEP_SLICE_MS = 100L
        private val RETRYABLE_CODES = setOf(429, 502, 503, 504)
    }
}
