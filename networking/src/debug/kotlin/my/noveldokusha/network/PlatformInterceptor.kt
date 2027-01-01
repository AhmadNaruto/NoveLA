package my.noveldokusha.network

import okhttp3.Interceptor
import okhttp3.logging.HttpLoggingInterceptor
import timber.log.Timber

internal fun createLoggingInterceptor(): Interceptor? = HttpLoggingInterceptor { Timber.v(it) }.apply {
    level = HttpLoggingInterceptor.Level.HEADERS
    redactHeader("Authorization")
    redactHeader("x-goog-api-key")
    redactHeader("X-Goog-API-Key")
    redactHeader("Cookie")
    redactHeader("Set-Cookie")
}
