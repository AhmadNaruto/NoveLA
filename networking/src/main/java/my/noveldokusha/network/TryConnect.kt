package my.noveldokusha.network

import my.noveldokusha.core.Response
import my.noveldokusha.core.flatMapError
import my.noveldokusha.core.flatten
import my.noveldokusha.core.tryAsResponse
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

suspend fun <T> tryFlatConnect(
    extraErrorInfo: String = "",
    call: suspend () -> Response<T>
): Response<T> = tryAsResponse { call() }.flatten().specifyNetworkErrors(extraErrorInfo)

suspend fun <T> tryConnect(
    extraErrorInfo: String = "",
    call: suspend () -> T
): Response<T> = tryAsResponse { call() }.specifyNetworkErrors(extraErrorInfo)


private suspend fun <T> Response<T>.specifyNetworkErrors(extraErrorInfo: String = "") =
    flatMapError {
        val e = it.exception
        val title = when (e) {
            is SocketTimeoutException -> "Timeout error."
            is UnknownHostException -> "DNS error: host not found."
            is ConnectException -> "Connection error: unable to reach server."
            is SSLException -> "SSL/TLS connection error."
            is HttpStatusException -> "HTTP ${e.code} ${e.statusMessage.ifBlank { "Error" }}."
            is IOException -> "Network error."
            else -> "Error (${e.javaClass.simpleName})."
        }
        val parts = buildList {
            add(title)
            if (extraErrorInfo.isNotBlank()) {
                add("")
                add("Info:")
                add(extraErrorInfo)
            }
            add("")
            add("Message:")
            add(e.message ?: "No details")
            if (e !is IOException) {
                add("")
                add("Stacktrace:")
                add(e.stackTraceToString())
            }
        }
        Response.Error(parts.joinToString("\n"), e)
    }
