package my.noveldokusha.network

import kotlinx.serialization.json.JsonElement
import my.noveldokusha.core.utils.AppJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.nio.charset.Charset
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
private suspend fun Call.await(): Response = withContext(Dispatchers.IO) {
    suspendCancellableCoroutine { continuation ->
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response)
            }
        })
        continuation.invokeOnCancellation {
            try {
                cancel()
            } catch (_: Throwable) {
                // Ignore cancellation failure
            }
        }
    }
}

suspend fun OkHttpClient.call(builder: Request.Builder) = newCall(builder.build()).await()

fun Response.toHtmlString(charset: String = Charsets.UTF_8.name()): String =
    String(body.bytes(), Charset.forName(charset))

fun Response.toDocument(): Document {
    val html = body.string()
    return Jsoup.parse(html, request.url.toString())
}

fun Response.toDocument(charset: String): Document {
    val html = toHtmlString(charset)
    val baseUrl = request.url.toString()
    return Jsoup.parse(html, baseUrl)
}

fun Response.toJson(): JsonElement {
    val jsonString = body.string()
    return AppJson.parseToJsonElement(jsonString)
}

class HttpStatusException(
    val code: Int,
    val statusMessage: String,
    val url: String
) : IOException("HTTP $code ${statusMessage.ifBlank { "Error" }} ($url)")