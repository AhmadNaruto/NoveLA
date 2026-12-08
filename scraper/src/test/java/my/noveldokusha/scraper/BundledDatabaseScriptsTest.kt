package my.noveldokusha.scraper

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import kotlinx.coroutines.runBlocking
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.nio.file.Files
import java.util.Locale

class BundledDatabaseScriptsTest {

    private val tempDir: File = Files.createTempDirectory("bundled-lua-db").toFile()

    private fun readAssetScript(fileName: String): String {
        val candidates = listOf(
            File("src/main/assets/lua_databases/$fileName"),
            File("scraper/src/main/assets/lua_databases/$fileName"),
        )
        return candidates.first { it.isFile }.readText(Charsets.UTF_8)
    }

    private fun loadAdapter(fileName: String, responder: (String) -> String): Pair<LuaDatabaseAdapter, MutableList<String>> {
        val requestedUrls = mutableListOf<String>()
        val networkClient = mock<NetworkClient>()
        runBlocking {
            whenever(networkClient.call(any(), any())).thenAnswer { inv ->
                val request = inv.getArgument<Request.Builder>(0).build()
                val url = request.url.toString()
                requestedUrls.add(url)
                val html = responder(url)
                okhttp3.Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(html.toResponseBody("text/html; charset=utf-8".toMediaType()))
                    .build()
            }
        }
        val context = mock<Context>()
        whenever(context.filesDir).thenReturn(tempDir)
        val resources = mock<Resources>()
        val configuration = Configuration().apply { locale = Locale.US }
        whenever(resources.configuration).thenReturn(configuration)
        whenever(context.resources).thenReturn(resources)

        val engine = LuaEngine(context, networkClient)
        val code = readAssetScript(fileName)
        val loaded = runBlocking { engine.loadScriptWithGlobals(code, fileName) }
        val adapter = createLuaDatabaseAdapter(
            context = context,
            luaScript = loaded.script,
            luaEngine = engine,
            fileName = fileName.removeSuffix(".lua"),
        )
        return adapter to requestedUrls
    }

    @Test
    fun `novel_updates lua script parses catalog filters search and book data`() = runBlocking {
        val listHtml = """
            <html><body>
                <div class="search_main_box_nu">
                    <div class="search_img_nu"><img src="/img/mushoku.jpg"/></div>
                    <div class="search_title"><a href="https://www.novelupdates.com/series/mushoku-tensei/">Mushoku Tensei</a></div>
                </div>
                <div class="digg_pagination">
                    <a href="https://www.novelupdates.com/novelslisting/?pg=2">2</a>
                    <a href="https://www.novelupdates.com/novelslisting/?pg=5">5</a>
                </div>
            </body></html>
        """.trimIndent()

        val filtersHtml = """
            <html><body>
                <a class="genreme" genreid="8">Action</a>
                <a class="genreme" genreid="16">Fantasy</a>
            </body></html>
        """.trimIndent()

        val bookHtml = """
            <html><body>
                <div class="seriestitlenu">Mushoku Tensei</div>
                <div class="seriesimg"><img src="https://cdn.novelupdates.com/images/mt.jpg"/></div>
                <div id="editdescription"><p>Jobless reincarnation.</p><p>Second paragraph.</p></div>
                <div id="editassociated">無職転生<br>Jobless Reincarnation</div>
                <span class="type">Web Novel (JP)</span>
                <div id="showauthors"><a href="https://www.novelupdates.com/nauthor/rifujin/">Rifujin na Magonote</a></div>
                <div id="seriesgenre"><a gid="8" href="/genre/action/">Action</a><a gid="16" href="/genre/fantasy/">Fantasy</a></div>
                <div id="showtags"><a href="/stag/isekai/">Isekai</a><a href="/stag/magic/">Magic</a></div>
                <h5 class="seriesother">Related Series</h5>
                <a href="https://www.novelupdates.com/series/redundancy/">Redundancy</a>
                <h5 class="seriesother">Recommendations</h5>
                <a href="https://www.novelupdates.com/series/tbate/">TBATE</a>
                <h5 class="seriesother">Other</h5>
                <a href="https://www.novelupdates.com/ignored/">Ignored</a>
            </body></html>
        """.trimIndent()

        val (db, urls) = loadAdapter("novel_updates.lua") { url ->
            when {
                url.contains("series-finder") && !url.contains("sf=1") -> filtersHtml
                url.contains("/series/") -> bookHtml
                else -> listHtml
            }
        }

        assertEquals("novel_updates", db.id)
        assertEquals("Novel Updates", db.name)
        assertEquals("https://www.novelupdates.com/", db.baseUrl)

        val catalog = (db.getCatalog(0) as Response.Success).data
        assertEquals(1, catalog.list.size)
        assertEquals("Mushoku Tensei", catalog.list[0].title)
        assertEquals("https://www.novelupdates.com/img/mushoku.jpg", catalog.list[0].coverImageUrl)
        assertFalse(catalog.isLastPage)

        val filters = (db.getSearchFilters() as Response.Success).data
        assertEquals(listOf(SearchGenre("8", "Action"), SearchGenre("16", "Fantasy")), filters)

        db.searchByFilters(0, listOf("8", "16"), listOf("99"))
        assertTrue(urls.last().contains("gi=8,16"))
        assertTrue(urls.last().contains("ge=99"))

        val book = (db.getBookData("https://www.novelupdates.com/series/mushoku-tensei/") as Response.Success).data
        assertEquals("Mushoku Tensei", book.title)
        assertTrue(book.description.contains("Jobless reincarnation."))
        assertTrue(book.description.contains("Second paragraph."))
        assertEquals(listOf("無職転生", "Jobless Reincarnation"), book.alternativeTitles)
        assertEquals("Web Novel (JP)", book.bookType)
        assertEquals("Rifujin na Magonote", book.authors.single().name)
        assertEquals(listOf(SearchGenre("8", "Action"), SearchGenre("16", "Fantasy")), book.genres)
        assertEquals(listOf("Isekai", "Magic"), book.tags)
        assertEquals(listOf("Redundancy"), book.relatedBooks.map { it.title })
        assertEquals(listOf("TBATE"), book.similarRecommended.map { it.title })
        assertEquals("https://cdn.novelupdates.com/images/mt.jpg", book.coverImageUrl)
    }

    @Test
    fun `baka_updates lua script parses catalog filters and book data`() = runBlocking {
        val listHtml = """
            <html><body>
                <div class="col-12 col-lg-6 p-3 text">
                    <img src="https://www.mangaupdates.com/image/thumb.jpg"/>
                    <div class="text"><a href="https://www.mangaupdates.com/series/abc/book">Overlord (Novel)</a></div>
                    <div class="text flex-grow-1">Ainz Ooal Gown (Novel)</div>
                </div>
                <a href="https://www.mangaupdates.com/series.html?page=2">Next Page</a>
            </body></html>
        """.trimIndent()

        val filtersHtml = """
            <html><body>
                <div class="p-1 col-6 text">Action</div>
                <div class="p-1 col-6 text">Slice of Life</div>
            </body></html>
        """.trimIndent()

        val bookHtml = """
            <html><body>
                <span class="releasestitle tabletitle">Overlord (Novel)</span>
                <div class="sCat"><b>Type</b></div>
                <div class="sContent">Novel</div>
                <div class="sCat"><b>Description</b></div>
                <div class="sContent"><div id="div_desc_more">Story about Momonga. <a href="#">Less...</a></div></div>
                <div class="sCat"><b>Associated Names</b></div>
                <div class="sContent">オーバーロード<br>Over Lord</div>
                <div class="sCat"><b>Image</b></div>
                <div class="sContent"><img src="https://www.mangaupdates.com/image/full.jpg"/></div>
                <div class="sCat"><b>Genre</b></div>
                <div class="sContent"><a href="/g/1">Action</a> <a href="/g/2">Fantasy</a> <a href="/search">Search</a></div>
                <div class="sCat"><b>Categories</b></div>
                <div class="sContent"><ul><li><a href="/c/1">Antihero</a></li></ul></div>
                <div class="sCat"><b>Author(s)</b></div>
                <div class="sContent">
                    <a href="https://www.mangaupdates.com/author/123/maruyama">Maruyama Kugane</a>
                    <a href="https://www.mangaupdates.com/submit.html?act=add_author&author=Guest+Writer">Add</a>
                </div>
                <div class="sCat"><b>Category Recommendations</b></div>
                <div class="sContent"><a href="https://www.mangaupdates.com/series/1">Log Horizon (Novel)</a></div>
                <div class="sCat"><b>Recommendations</b></div>
                <div class="sContent"><a href="https://www.mangaupdates.com/series/2">Slime (Novel)</a></div>
            </body></html>
        """.trimIndent()

        val (db, urls) = loadAdapter("baka_updates.lua") { url ->
            when {
                url.contains("act=genresearch") -> filtersHtml
                url.contains("/series/") -> bookHtml
                else -> listHtml
            }
        }

        assertEquals("baka_updates", db.id)
        assertEquals("Baka-Updates", db.name)

        val catalog = (db.getCatalog(0) as Response.Success).data
        assertEquals("Overlord", catalog.list.single().title)
        assertEquals("Ainz Ooal Gown", catalog.list.single().description)
        assertFalse(catalog.isLastPage)

        val filters = (db.getSearchFilters() as Response.Success).data
        assertEquals(listOf(SearchGenre("Action", "Action"), SearchGenre("Slice of Life", "Slice of Life")), filters)

        db.searchByFilters(0, listOf("Slice of Life"), listOf("Horror"))
        assertTrue(urls.last().contains("genre=Slice+of+Life"))
        assertTrue(urls.last().contains("exclude_genre=Horror"))

        val book = (db.getBookData("https://www.mangaupdates.com/series/abc/book") as Response.Success).data
        assertEquals("Overlord", book.title)
        assertEquals("Novel", book.bookType)
        assertEquals("Story about Momonga.", book.description)
        assertEquals(listOf("オーバーロード", "Over Lord"), book.alternativeTitles)
        assertEquals("https://www.mangaupdates.com/image/full.jpg", book.coverImageUrl)
        assertEquals(listOf(SearchGenre("Action", "Action"), SearchGenre("Fantasy", "Fantasy")), book.genres)
        assertEquals(listOf("Antihero"), book.tags)
        assertEquals(
            listOf(
                DatabaseInterface.AuthorMetadata("Maruyama Kugane", "https://www.mangaupdates.com/author/123/maruyama"),
                DatabaseInterface.AuthorMetadata("Guest Writer", null),
            ),
            book.authors
        )
        assertEquals(listOf("Log Horizon"), book.relatedBooks.map { it.title })
        assertEquals(listOf("Slime"), book.similarRecommended.map { it.title })
    }
}
