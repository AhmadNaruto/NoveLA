package my.noveldokusha.text_translator

import kotlinx.coroutines.delay

internal data class RetryPolicy(
    val maxAttempts: Int,
    val baseDelayMs: Long = 0L,
    val maxDelayMs: Long = Long.MAX_VALUE,
) {
    suspend fun backoff(attempt: Int, retryAfterMs: Long? = null) {
        if (attempt >= maxAttempts - 1 && retryAfterMs == null) return
        val exponential = if (baseDelayMs > 0L) {
            (baseDelayMs shl attempt.coerceAtMost(10)).coerceAtMost(maxDelayMs)
        } else 0L
        val jitter = if (exponential > 0L) (0L..(exponential / 4).coerceAtLeast(1L)).random() else 0L
        val targetDelay = maxOf(exponential + jitter, retryAfterMs ?: 0L).coerceAtMost(maxDelayMs)
        if (targetDelay > 0L) delay(targetDelay)
    }
}
