package my.noveldokusha.network.interceptors

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.GzipSource
import okio.InflaterSource
import okio.buffer
import okio.source
import org.brotli.dec.BrotliInputStream
import java.util.zip.Inflater

/**
 * Interceptor to decode/uncompress a response body
 * with header content-encoding value:
 * 1) br
 * 2) gzip
 * 3) deflate
 */
internal class DecodeResponseInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())

        val code = response.code
        if (code == 204 || code == 304 || response.request.method.equals("HEAD", ignoreCase = true)) {
            return response
        }

        val body = response.body
        val contentEncoding = response.header("Content-Encoding")?.trim()?.lowercase()
            ?: return response

        val decompressedSource = try {
            when (contentEncoding) {
                "br" -> BrotliInputStream(body.source().inputStream()).source().buffer()
                "gzip" -> GzipSource(body.source()).buffer()
                "deflate" -> InflaterSource(body.source(), Inflater()).buffer()
                else -> return response
            }
        } catch (t: Throwable) {
            body.close()
            throw t
        }

        // We set the content length to -1 as we don't know the uncompressed size without reading it
        return response.newBuilder()
            .removeHeader("Content-Encoding")
            .removeHeader("Content-Length")
            .body(decompressedSource.asResponseBody(body.contentType(), -1))
            .build()
    }
}
