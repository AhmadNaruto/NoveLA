package my.noveldokusha.scraper

import kotlinx.serialization.Serializable
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.scraper.domain.BookResult

@Serializable
data class DatabaseCacheEntry(
    val id: String,
    val name: String,
    val nameStrId: String,
    val baseUrl: String,
    val language: String? = null,
    val iconUrl: String = "",
)

/**
 * Lightweight placeholder [DatabaseInterface] reconstructed from disk cache for instant
 * Browse UI rendering while Lua scripts finish loading in the background.
 */
class CachedDatabase(
    override val id: String,
    override val nameStrId: Int,
    override val name: String?,
    override val baseUrl: String,
    override val languageTag: String? = null,
    override val iconUrl: String = "",
) : DatabaseInterface {

    override suspend fun getCatalog(index: Int): Response<PagedList<BookResult>> =
        notLoadedError()

    override suspend fun searchByTitle(index: Int, input: String): Response<PagedList<BookResult>> =
        notLoadedError()

    override suspend fun searchByFilters(
        index: Int,
        genresIncludedId: List<String>,
        genresExcludedId: List<String>
    ): Response<PagedList<BookResult>> = notLoadedError()

    override suspend fun getSearchFilters(): Response<List<SearchGenre>> =
        notLoadedError()

    override suspend fun getBookData(bookUrl: String): Response<DatabaseInterface.BookData> =
        notLoadedError()

    override suspend fun getAuthorData(authorUrl: String): Response<DatabaseInterface.AuthorData> =
        notLoadedError()

    private fun notLoadedError(): Response.Error =
        Response.Error(
            "Cached database: not loaded",
            IllegalStateException("Cached database: wait for Lua database plugin to load")
        )
}
