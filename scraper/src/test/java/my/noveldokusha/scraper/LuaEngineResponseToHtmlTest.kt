package my.noveldokusha.scraper

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import com.github.anaruto.lua.Globals
import kotlinx.coroutines.runBlocking
import my.noveldokusha.network.NetworkClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.nio.file.Files
import java.util.Locale

class LuaEngineResponseToHtmlTest {

    private val tempDir: File = Files.createTempDirectory("lua-response-tohtml").toFile()

    private fun createGlobals(
        htmlBody: String = """
            <html>
              <head><title>Catalog</title></head>
              <body>
                <div class="list">
                  <a class="book" href="/novels/1">First Novel</a>
                  <a class="book" href="sub/2">Second Novel</a>
                </div>
              </body>
            </html>
        """.trimIndent(),
        binaryBody: ByteArray? = null,
    ): Globals {
        val networkClient = mock<NetworkClient>()
        runBlocking {
            whenever(networkClient.call(any(), any())).thenAnswer { inv ->
                val req = inv.getArgument<Request.Builder>(0).build()
                val bytes = binaryBody ?: htmlBody.toByteArray()
                val mediaType = if (binaryBody != null) "application/octet-stream" else "text/html; charset=utf-8"
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bytes.toResponseBody(mediaType.toMediaType()))
                    .build()
            }
        }
        val context = mock<Context>()
        whenever(context.filesDir).thenReturn(tempDir)
        val resources = mock<Resources>()
        val configuration = Configuration()
        configuration.locale = Locale.US
        whenever(resources.configuration).thenReturn(configuration)
        whenever(context.resources).thenReturn(resources)

        val engine = LuaEngine(context, networkClient)
        return runBlocking { engine.loadScript("-- response toHtml probe") as Globals }
    }

    @Test
    fun `http_get response toHtml parses dom and resolves relative url from request`() {
        val g = createGlobals()
        val script = """
            function probe_get()
                local doc = http_get("https://example.com/catalog/"):toHtml()
                local first = doc:selectFirst("a.book")
                return first.text .. "|" .. first.href .. "|" .. tostring(#doc:select("a.book"))
            end
        """
        runBlocking { g.load(script).call() }
        assertEquals(
            "First Novel|https://example.com/novels/1|2",
            g.get("probe_get").call().tojstring()
        )
    }

    @Test
    fun `to_html alias and explicit baseUrl override work`() {
        val g = createGlobals()
        val script = """
            function probe_alias()
                local res = http_get("https://example.com/catalog/")
                local doc = res:to_html("https://mirror.example/dir/")
                local items = doc:select("a.book")
                return items[2].text .. "|" .. items[2].href
            end
        """
        runBlocking { g.load(script).call() }
        assertEquals(
            "Second Novel|https://mirror.example/dir/sub/2",
            g.get("probe_alias").call().tojstring()
        )
    }

    @Test
    fun `http_post and http_get_batch responses support toHtml`() {
        val g = createGlobals()
        val script = """
            function probe_post_and_batch()
                local postDoc = http_post("https://example.com/api", "q=a"):toHtml()
                local batch = http_get_batch({ "https://example.com/catalog/" })
                local batchDoc = batch[1]:toHtml()
                return postDoc:select_first("a.book").text .. "|" .. batchDoc:selectFirst("a.book").href
            end
        """
        runBlocking { g.load(script).call() }
        assertEquals(
            "First Novel|https://example.com/novels/1",
            g.get("probe_post_and_batch").call().tojstring()
        )
    }

    @Test
    fun `binary response toHtml returns nil safely`() {
        val g = createGlobals(binaryBody = byteArrayOf(0x01, 0x02, 0x03))
        val script = """
            function probe_binary()
                local res = http_get("https://example.com/file.bin", { binary = true })
                return res:toHtml() == nil
            end
        """
        runBlocking { g.load(script).call() }
        assertTrue(g.get("probe_binary").call().toboolean())
    }
}
