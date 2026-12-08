package my.noveldokusha.scraper

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import kotlinx.coroutines.runBlocking
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.nio.file.Files
import java.util.Locale

class LuaDatabaseAdapterTest {

    private val tempDir: File = Files.createTempDirectory("lua-db-adapter").toFile()

    private fun createEngineAndContext(): Pair<LuaEngine, Context> {
        val networkClient = mock<NetworkClient>()
        runBlocking {
            whenever(networkClient.call(any(), any())).thenThrow(
                AssertionError("Unexpected network call in LuaDatabaseAdapterTest")
            )
        }
        val context = mock<Context>()
        whenever(context.filesDir).thenReturn(tempDir)
        val resources = mock<Resources>()
        val configuration = Configuration().apply { locale = Locale.US }
        whenever(resources.configuration).thenReturn(configuration)
        whenever(context.resources).thenReturn(resources)

        val engine = LuaEngine(context, networkClient)
        return engine to context
    }

    private fun adapter(script: String): LuaDatabaseAdapter {
        val (engine, context) = createEngineAndContext()
        val loaded = runBlocking { engine.loadScriptWithGlobals(script, "test_db.lua") }
        return createLuaDatabaseAdapter(
            context = context,
            luaScript = loaded.script,
            luaEngine = engine,
            fileName = "test_db",
        )
    }

    @Test
    fun `metadata and content_type database are extracted properly`() {
        val db = adapter(
            """
            id = "custom_db"
            name = "Custom DB"
            version = "1.2.0"
            baseUrl = "https://db.example.com/"
            language = "id"
            icon = "icon.png"
            content_type = "database"
            referer = "  https://cdn.db.example/  "
            """
        )

        assertEquals("custom_db", db.id)
        assertEquals("Custom DB", db.name)
        assertEquals("https://db.example.com/", db.baseUrl)
        assertEquals("id", db.languageTag)
        assertEquals("https://db.example.com/icon.png", db.iconUrl)
        assertEquals("https://cdn.db.example/", db.referer)
        assertEquals("database", db.extractMetadata().contentType)
    }

    @Test
    fun `getCatalog searchByTitle and searchByFilters convert results and pagination`() = runBlocking {
        val db = adapter(
            """
            id = "db_search"
            name = "DB Search"
            baseUrl = "https://db.example/"
            content_type = "database"

            function getCatalog(index)
                return {
                    items = {
                        { title = "Novel A", url = "https://db.example/a", cover = "https://db.example/a.jpg", description = "Desc A" }
                    },
                    hasNext = index == 0
                }
            end

            function searchByTitle(index, query)
                return {
                    items = {
                        { title = "Found: " .. query, url = "https://db.example/q", cover = "", description = "Page " .. tostring(index) }
                    },
                    hasNext = false
                }
            end

            function searchByFilters(index, included, excluded)
                return {
                    items = {
                        {
                            title = table.concat(included, ",") .. "|" .. table.concat(excluded, ","),
                            url = "https://db.example/f",
                            cover = "",
                            description = "Filtered"
                        }
                    },
                    hasNext = true
                }
            end
            """
        )

        val cat0 = (db.getCatalog(0) as Response.Success).data
        assertEquals(1, cat0.list.size)
        assertEquals("Novel A", cat0.list[0].title)
        assertEquals("Desc A", cat0.list[0].description)
        assertFalse(cat0.isLastPage)

        val cat1 = (db.getCatalog(1) as Response.Success).data
        assertTrue(cat1.isLastPage)

        val searched = (db.searchByTitle(2, "Reincarnated") as Response.Success).data
        assertEquals("Found: Reincarnated", searched.list[0].title)
        assertEquals("Page 2", searched.list[0].description)
        assertTrue(searched.isLastPage)

        val filtered = (db.searchByFilters(0, listOf("1", "2"), listOf("9")) as Response.Success).data
        assertEquals("1,2|9", filtered.list[0].title)
        assertFalse(filtered.isLastPage)
    }

    @Test
    fun `getSearchFilters getBookData and getAuthorData map full structures`() = runBlocking {
        val db = adapter(
            """
            id = "db_full"
            name = "DB Full"
            baseUrl = "https://db.example/"
            content_type = "database"

            function getSearchFilters()
                return {
                    { id = "10", name = "Fantasy" },
                    { id = "20", genreName = "Action" }
                }
            end

            function getBookData(bookUrl)
                return {
                    title = "Sample Novel",
                    description = "Long synopsis",
                    alternativeTitles = { "Alt 1", "Alt 2" },
                    authors = {
                        { name = "Author One", url = "https://db.example/author/1" },
                        { name = "Author Two", url = nil },
                        "Author Three"
                    },
                    tags = { "Magic", "Academy" },
                    genres = {
                        { id = "10", name = "Fantasy" }
                    },
                    bookType = "Web Novel",
                    relatedBooks = {
                        { title = "Sequel", url = "https://db.example/sequel", cover = "" }
                    },
                    similarRecommended = {
                        { title = "Similar", url = "https://db.example/sim", cover = "https://db.example/sim.jpg" }
                    },
                    coverImageUrl = "https://db.example/cover.jpg"
                }
            end

            function getAuthorData(authorUrl)
                return {
                    name = "Author One",
                    coverImageUrl = "https://db.example/a.jpg",
                    description = "Bio",
                    associatedNames = { "Alias" },
                    genres = { "Fantasy" },
                    books = {
                        { title = "Sample Novel", url = "https://db.example/book/1", cover = "" }
                    }
                }
            end
            """
        )

        val filters = (db.getSearchFilters() as Response.Success).data
        assertEquals(listOf(SearchGenre("10", "Fantasy"), SearchGenre("20", "Action")), filters)

        val book = (db.getBookData("https://db.example/book/1") as Response.Success).data
        assertEquals("Sample Novel", book.title)
        assertEquals("Long synopsis", book.description)
        assertEquals(listOf("Alt 1", "Alt 2"), book.alternativeTitles)
        assertEquals(
            listOf(
                DatabaseInterface.AuthorMetadata("Author One", "https://db.example/author/1"),
                DatabaseInterface.AuthorMetadata("Author Two", null),
                DatabaseInterface.AuthorMetadata("Author Three", null),
            ),
            book.authors
        )
        assertEquals(listOf("Magic", "Academy"), book.tags)
        assertEquals(listOf(SearchGenre("10", "Fantasy")), book.genres)
        assertEquals("Web Novel", book.bookType)
        assertEquals("Sequel", book.relatedBooks.single().title)
        assertEquals("Similar", book.similarRecommended.single().title)
        assertEquals("https://db.example/cover.jpg", book.coverImageUrl)

        val author = (db.getAuthorData("https://db.example/author/1") as Response.Success).data
        assertEquals("Author One", author.name)
        assertEquals("https://db.example/a.jpg", author.coverImageUrl)
        assertEquals("Bio", author.description)
        assertEquals(listOf("Alias"), author.associatedNames)
        assertEquals(listOf("Fantasy"), author.genres)
        assertEquals("Sample Novel", author.books.single().title)
    }

    @Test
    fun `show_error propagates plugin error and missing getAuthorData returns error`() = runBlocking {
        val db = adapter(
            """
            id = "db_err"
            name = "DB Err"
            baseUrl = "https://db.example/"
            content_type = "database"

            function getCatalog(index)
                show_error("Auth Required", "Please verify", "https://db.example/login")
                return { items = {}, hasNext = false }
            end
            """
        )

        val err = db.getCatalog(0) as Response.Error
        assertEquals("Auth Required", err.pluginErrorTitle)
        assertEquals("Please verify", err.pluginErrorMessage)
        assertEquals("https://db.example/login", err.pluginAuthUrl)

        val authorErr = db.getAuthorData("https://db.example/author/1")
        assertTrue(authorErr is Response.Error)
        assertNull((authorErr as Response.Error).pluginErrorTitle)
    }
}
