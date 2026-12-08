package my.noveldokusha.scraper

import android.content.Context
import com.github.anaruto.lua.LuaTable
import com.github.anaruto.lua.LuaValue
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.scraper.configs.SourceMetadata
import my.noveldokusha.scraper.domain.BookResult

fun createLuaDatabaseAdapter(
    context: Context,
    luaScript: LuaValue,
    luaEngine: LuaEngine,
    iconUrlFromYaml: String? = null,
    fileName: String?,
    scriptLease: LuaScriptLease? = null
): LuaDatabaseAdapter = LuaDatabaseAdapter(
    context = context,
    luaScript = luaScript,
    luaEngine = luaEngine,
    iconUrlFromYaml = iconUrlFromYaml,
    fileName = fileName,
    scriptLease = scriptLease,
)

/**
 * Adapter for Lua database plugins (`content_type = "database"`), implementing [DatabaseInterface].
 *
 * Expected Lua globals:
 * - Metadata: `id`, `name`, `baseUrl`, `version`, `language`, optional `icon`, `referer`, `cf_options`, `getUserAgentPreset`
 * - Functions:
 *   - `getCatalog(index)` -> `{ items = { { title, url, cover, description } }, hasNext }`
 *   - `searchByTitle(index, query)` -> `{ items = ..., hasNext }`
 *   - `searchByFilters(index, includedIds, excludedIds)` -> `{ items = ..., hasNext }`
 *   - `getSearchFilters()` -> `{ { id = "...", name = "..." }, ... }`
 *   - `getBookData(bookUrl)` -> `{ title, description, alternativeTitles, authors, genres, tags, bookType, relatedBooks, similarRecommended, coverImageUrl }`
 *   - `getAuthorData(authorUrl)` (optional) -> `{ name, coverImageUrl, description, associatedNames, genres, books }`
 */
class LuaDatabaseAdapter(
    @Suppress("UNUSED_PARAMETER") private val context: Context,
    luaScript: LuaValue,
    private val luaEngine: LuaEngine,
    iconUrlFromYaml: String? = null,
    fileName: String? = null,
    scriptLease: LuaScriptLease? = null,
) : DatabaseInterface {

    private val runtime = LuaPluginRuntime(
        luaScript = luaScript,
        luaEngine = luaEngine,
        iconUrlFromYaml = iconUrlFromYaml,
        fileName = fileName,
        scriptLease = scriptLease,
    )

    override val id: String = runtime.id
    override val nameStrId: Int = 0
    override val name: String = runtime.name
    override val baseUrl: String = runtime.baseUrl
    override val languageTag: String? = runtime.languageTag
    override val referer: String = runtime.referer
    override val iconUrl: String = runtime.iconUrl
        ?: if (baseUrl.isNotBlank()) "${baseUrl.trimEnd('/')}/favicon.ico" else ""

    init {
        runtime.validateRequiredFunctions(luaScript, REQUIRED_FUNCTIONS, "LuaDatabaseAdapter")
        runtime.registerNetworkOverrides(luaScript)
    }

    internal fun extractMetadata(): SourceMetadata = runtime.metadata

    override suspend fun getCatalog(index: Int): Response<PagedList<BookResult>> =
        callPagedBooks(fnName = "getCatalog", index = index, forceNetwork = true) { script ->
            script.get("getCatalog").call(LuaValue.valueOf(index))
        }

    override suspend fun searchByTitle(index: Int, input: String): Response<PagedList<BookResult>> =
        callPagedBooks(fnName = "searchByTitle", index = index, forceNetwork = false) { script ->
            script.get("searchByTitle").call(LuaValue.valueOf(index), LuaValue.valueOf(input))
        }

    override suspend fun searchByFilters(
        index: Int,
        genresIncludedId: List<String>,
        genresExcludedId: List<String>
    ): Response<PagedList<BookResult>> =
        callPagedBooks(fnName = "searchByFilters", index = index, forceNetwork = true) { script ->
            val includedLua = luaEngine.convertToLua(genresIncludedId)
            val excludedLua = luaEngine.convertToLua(genresExcludedId)
            script.get("searchByFilters").call(
                LuaValue.valueOf(index),
                includedLua,
                excludedLua
            )
        }

    override suspend fun getSearchFilters(): Response<List<SearchGenre>> =
        runtime.withLuaScript { script ->
            luaEngine.resetShowError()
            try {
                val fn = script.get("getSearchFilters")
                if (fn.isnil()) return@withLuaScript Response.Success(emptyList())
                val result = fn.call()
                runtime.checkShowError()
                    ?: Response.Success(convertGenresTable(result.opttable(null)))
            } catch (e: Exception) {
                runtime.checkShowError() ?: runtime.luaErrorResponse("getSearchFilters", e)
            }
        }

    override suspend fun getBookData(bookUrl: String): Response<DatabaseInterface.BookData> =
        runtime.withLuaScript { script ->
            luaEngine.resetShowError()
            try {
                val result = script.get("getBookData").call(LuaValue.valueOf(bookUrl))
                runtime.checkShowError() ?: run {
                    if (!result.istable()) {
                        return@withLuaScript Response.Error(
                            "[$id] getBookData returned non-table",
                            IllegalStateException("getBookData returned ${result.typename()}")
                        )
                    }
                    Response.Success(convertBookData(result.checktable()))
                }
            } catch (e: Exception) {
                runtime.checkShowError() ?: runtime.luaErrorResponse("getBookData", e)
            }
        }

    override suspend fun getAuthorData(authorUrl: String): Response<DatabaseInterface.AuthorData> =
        runtime.withLuaScript { script ->
            luaEngine.resetShowError()
            try {
                val fn = script.get("getAuthorData")
                if (fn.isnil()) {
                    return@withLuaScript Response.Error(
                        "[$id] getAuthorData not implemented",
                        UnsupportedOperationException("getAuthorData not implemented")
                    )
                }
                val result = fn.call(LuaValue.valueOf(authorUrl))
                runtime.checkShowError() ?: run {
                    if (!result.istable()) {
                        return@withLuaScript Response.Error(
                            "[$id] getAuthorData returned non-table",
                            IllegalStateException("getAuthorData returned ${result.typename()}")
                        )
                    }
                    Response.Success(convertAuthorData(result.checktable()))
                }
            } catch (e: Exception) {
                runtime.checkShowError() ?: runtime.luaErrorResponse("getAuthorData", e)
            }
        }

    private suspend fun callPagedBooks(
        fnName: String,
        index: Int,
        forceNetwork: Boolean,
        invoke: (LuaValue) -> LuaValue,
    ): Response<PagedList<BookResult>> = runtime.withLuaScript { script ->
        luaEngine.resetShowError()
        try {
            val result = if (forceNetwork) {
                luaEngine.withForceNetwork { invoke(script) }
            } else {
                invoke(script)
            }
            runtime.checkShowError() ?: runtime.convertLuaResultToPagedList(
                luaResult = result,
                index = index,
                includeDescription = true,
                bookContentType = "",
            )
        } catch (e: Exception) {
            runtime.checkShowError() ?: runtime.luaErrorResponse(fnName, e)
        }
    }

    private fun convertBookData(table: LuaTable): DatabaseInterface.BookData {
        val cover = (table.get("coverImageUrl").optjstring(null)
            ?: table.get("cover").optjstring(null))
            ?.takeIf { it.isNotBlank() }

        return DatabaseInterface.BookData(
            title = table.get("title").optjstring(""),
            description = table.get("description").optjstring(""),
            alternativeTitles = LuaPluginRuntime.readStringList(table.get("alternativeTitles").opttable(null)),
            authors = convertAuthorsTable(table.get("authors").opttable(null)),
            tags = LuaPluginRuntime.readStringList(table.get("tags").opttable(null)),
            genres = convertGenresTable(table.get("genres").opttable(null)),
            bookType = table.get("bookType").optjstring(""),
            relatedBooks = table.get("relatedBooks").opttable(null)?.let {
                runtime.convertBooksTable(it, includeDescription = true, bookContentType = "")
            } ?: emptyList(),
            similarRecommended = table.get("similarRecommended").opttable(null)?.let {
                runtime.convertBooksTable(it, includeDescription = true, bookContentType = "")
            } ?: emptyList(),
            coverImageUrl = cover,
        )
    }

    private fun convertAuthorData(table: LuaTable): DatabaseInterface.AuthorData {
        val cover = (table.get("coverImageUrl").optjstring(null)
            ?: table.get("cover").optjstring(null))
            ?.takeIf { it.isNotBlank() }

        return DatabaseInterface.AuthorData(
            name = table.get("name").optjstring(""),
            coverImageUrl = cover,
            books = table.get("books").opttable(null)?.let {
                runtime.convertBooksTable(it, includeDescription = true, bookContentType = "")
            } ?: emptyList(),
            description = table.get("description").optjstring(""),
            associatedNames = LuaPluginRuntime.readStringList(table.get("associatedNames").opttable(null)),
            genres = LuaPluginRuntime.readStringList(table.get("genres").opttable(null)),
        )
    }

    private fun convertAuthorsTable(table: LuaTable?): List<DatabaseInterface.AuthorMetadata> {
        if (table == null) return emptyList()
        val authors = mutableListOf<DatabaseInterface.AuthorMetadata>()
        for (i in 1..table.length()) {
            val item = table.get(i)
            when {
                item.istable() -> {
                    val t = item.checktable()
                    val authorName = t.get("name").optjstring(null)?.takeIf { it.isNotBlank() } ?: continue
                    val authorUrl = t.get("url").optjstring(null)?.takeIf { it.isNotBlank() }
                    authors.add(DatabaseInterface.AuthorMetadata(name = authorName, url = authorUrl))
                }
                item.isstring() -> {
                    val authorName = item.optjstring(null)?.takeIf { it.isNotBlank() } ?: continue
                    authors.add(DatabaseInterface.AuthorMetadata(name = authorName, url = null))
                }
            }
        }
        return authors
    }

    private fun convertGenresTable(table: LuaTable?): List<SearchGenre> {
        if (table == null) return emptyList()
        val genres = mutableListOf<SearchGenre>()
        for (i in 1..table.length()) {
            val item = table.get(i)
            if (!item.istable()) continue
            val t = item.checktable()
            val genreName = (t.get("name").optjstring(null) ?: t.get("genreName").optjstring(null))
                ?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val genreId = t.get("id").optjstring(null)?.trim()?.takeIf { it.isNotEmpty() } ?: genreName
            genres.add(SearchGenre(id = genreId, genreName = genreName))
        }
        return genres
    }

    companion object {
        private val REQUIRED_FUNCTIONS = listOf(
            "getCatalog",
            "searchByTitle",
            "searchByFilters",
            "getSearchFilters",
            "getBookData",
        )
    }
}
