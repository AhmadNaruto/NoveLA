package my.noveldokusha.network.interceptors

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Test

class CloudflareInterceptorBehaviorTest {

    @Test
    fun `non-GET challenged requests solve on site root`() {
        val postBody = """{"chapter":"1"}""".toRequestBody("application/json".toMediaType())
        val postReq = Request.Builder()
            .url("https://fucknovelpia.com/proc/chapter?id=123#frag")
            .post(postBody)
            .build()

        assertEquals(
            "https://fucknovelpia.com/",
            CloudFareVerificationInterceptor.resolveChallengeUrl(postReq),
        )

        val deleteReq = Request.Builder()
            .url("https://example.org:8443/api/bookmark/5")
            .delete()
            .build()

        assertEquals(
            "https://example.org:8443/",
            CloudFareVerificationInterceptor.resolveChallengeUrl(deleteReq),
        )
    }

    @Test
    fun `GET challenged requests keep exact url unless api with referer`() {
        val getReq = Request.Builder()
            .url("https://fucknovelpia.com/chapter.php?hash=abc&ch=0001")
            .get()
            .build()

        assertEquals(
            "https://fucknovelpia.com/chapter.php?hash=abc&ch=0001",
            CloudFareVerificationInterceptor.resolveChallengeUrl(getReq),
        )

        val apiGetWithReferer = Request.Builder()
            .url("https://example.org/api/v1/chapters")
            .header("Referer", "https://example.org/novel/1")
            .get()
            .build()

        assertEquals(
            "https://example.org/novel/1",
            CloudFareVerificationInterceptor.resolveChallengeUrl(apiGetWithReferer),
        )
    }
}
