package my.noveldokusha.scraper

import android.content.Context
import androidx.compose.runtime.Composable
import kotlinx.coroutines.CancellationException
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.scraper.configs.SourceMetadata
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import my.noveldokusha.scraper.domain.PluginShowErrorException
import com.github.anaruto.lua.Globals
import com.github.anaruto.lua.LuaValue
import com.github.anaruto.lua.LuaTable
import org.jsoup.nodes.Document
import timber.log.Timber

/**
 * Адаптер для Lua источников, реализующий SourceInterface.Catalog.
 *
 * Иерархия классов:
 *
 *   LuaSourceAdapter                         (базовый)
 *     ├── LuaSourceAdapterConfigurable       (+ getSettingsSchema → Configurable)
 *     ├── LuaSourceAdapterFilterable         (+ getFilterList → FilterableCatalog)
 *     └── LuaSourceAdapterFull               (+ оба → Configurable + FilterableCatalog)
 *           extends LuaSourceAdapterConfigurable
 *
 * Создавать только через фабричный метод createLuaSourceAdapter().
 *
 * Фильтры: список фильтров всегда исходит из Lua — getFilterList() вызывает
 * Lua-функцию каждый раз, без кэширования List<LuaFilter> в адаптере.
 */

interface LuaScriptLease {
    suspend fun <T> withScript(block: suspend (LuaValue) -> T): T
}

/**
 * Фабричный метод — определяет нужный подкласс по наличию функций в Lua-скрипте.
 * Только проверяет isnil() — НЕ вызывает getFilterList() / getSettingsSchema().
 */
fun createLuaSourceAdapter(
    context: Context,
    luaScript: LuaValue,
    luaEngine: LuaEngine,
    iconUrlFromYaml: String? = null,
    fileName: String?,
    scriptLease: LuaScriptLease? = null
): LuaSourceAdapter {
    val hasSettings = !luaScript.get("getSettingsSchema").isnil()
    val hasFilters  = !luaScript.get("getFilterList").isnil()

    // Settings парсятся сразу — они статичны и нужны для UI настроек при открытии экрана
    val schema = if (hasSettings) parseLuaSettingsSchema(luaScript) else null

    return when {
        schema != null && hasFilters ->
            LuaSourceAdapterFull(context, luaScript, luaEngine, iconUrlFromYaml, fileName, schema, scriptLease)
        schema != null ->
            LuaSourceAdapterConfigurable(context, luaScript, luaEngine, iconUrlFromYaml, fileName, schema, scriptLease)
        hasFilters ->
            LuaSourceAdapterFilterable(context, luaScript, luaEngine, iconUrlFromYaml, fileName, scriptLease)
        else ->
            LuaSourceAdapter(context, luaScript, luaEngine, iconUrlFromYaml, fileName, scriptLease)
    }
}

open class LuaSourceAdapter(
    protected val context: Context,
    luaScript: LuaValue,
    protected val luaEngine: LuaEngine,
    protected val iconUrlFromYaml: String? = null,
    protected val fileName: String?,
    private val scriptLease: LuaScriptLease? = null
) : SourceInterface.Catalog {

    private val runtime = LuaPluginRuntime(
        luaScript = luaScript,
        luaEngine = luaEngine,
        iconUrlFromYaml = iconUrlFromYaml,
        fileName = fileName,
        scriptLease = scriptLease,
    )

    private val hasParsePage: Boolean = try { !luaScript.get("parsePage").isnil() } catch (_: Exception) { false }

    override val id: String      = runtime.id
    override val nameStrId: Int  = 0
    override val name: String    = runtime.name
    override val baseUrl: String = runtime.baseUrl
    override val catalogUrl: String = baseUrl
    override val charset: String = runtime.charset
    override val contentType: String get() = runtime.contentType

    // Готовый Referer для картинок (коверов) — глобал referer из скрипта.
    // "" = не указано → авто-рефер от URL картинки.
    override val referer: String = runtime.referer

    override val language: LanguageCode? = runtime.language
    override val languageTag: String? = runtime.languageTag
    override val iconResId: Int? = null
    override val iconUrl: String? = runtime.iconUrl

    init {
        runtime.validateRequiredFunctions(luaScript, requiredLuaFunctions(), "LuaSourceAdapter")
        runtime.registerNetworkOverrides(luaScript)
    }

    protected suspend fun <T> withLuaScript(block: suspend (LuaValue) -> T): T =
        runtime.withLuaScript(block)

    // ── Метаданные ────────────────────────────────────────────────────────────

    internal fun extractMetadata(): SourceMetadata = runtime.metadata

    internal fun requiredLuaFunctions(): List<String> {
        val required = mutableListOf(
            "getCatalogList", "getCatalogSearch", "getBookTitle",
            "getBookCoverImageUrl", "getBookDescription", "getChapterText"
        )
        if (!hasParsePage) required.add("getChapterList")
        return required
    }

    protected fun checkShowError(): Response.Error? = runtime.checkShowError()

    protected fun luaErrorResponse(fnName: String, e: Exception): Response.Error =
        runtime.luaErrorResponse(fnName, e)

    // ── SourceInterface.Catalog ───────────────────────────────────────────────

    override suspend fun getCatalogList(index: Int): Response<PagedList<BookResult>> =
        withLuaScript { script ->
            luaEngine.resetShowError()
            try {
                // Fresh-network scope: lua http_* go with no-cache, past both the
                // memory TTL cache and the OkHttp disk cache. Set/restore happens
                // on this very thread — the lua call below is synchronous.
                val result = luaEngine.withForceNetwork {
                    script.get("getCatalogList").call(LuaValue.valueOf(index))
                }
                checkShowError() ?: convertLuaResultToPagedList(result)
            } catch (e: Exception) {
                checkShowError() ?: luaErrorResponse("getCatalogList", e)
            }
        }

    override suspend fun getCatalogSearch(index: Int, input: String): Response<PagedList<BookResult>> =
        withLuaScript { script ->
            luaEngine.resetShowError()
            try {
                val result = script.get("getCatalogSearch").call(
                    LuaValue.valueOf(index),
                    LuaValue.valueOf(input)
                )
                checkShowError() ?: convertLuaResultToPagedList(result)
            } catch (e: Exception) {
                checkShowError() ?: luaErrorResponse("getCatalogSearch", e)
            }
        }

    override suspend fun getBookTitle(bookUrl: String): Response<String?> =
        withLuaScript { script ->
            try {
                Response.Success(
                    script.get("getBookTitle").call(LuaValue.valueOf(bookUrl)).optjstring(null)
                )
            } catch (e: Exception) {
                luaErrorResponse("getBookTitle", e)
            }
        }

    override suspend fun getBookCoverImageUrl(bookUrl: String): Response<String?> =
        withLuaScript { script ->
            try {
                Response.Success(
                    script.get("getBookCoverImageUrl").call(LuaValue.valueOf(bookUrl)).optjstring(null)
                )
            } catch (e: Exception) {
                luaErrorResponse("getBookCoverImageUrl", e)
            }
        }

    override suspend fun getBookDescription(bookUrl: String): Response<String?> =
        withLuaScript { script ->
            try {
                Response.Success(
                    script.get("getBookDescription").call(LuaValue.valueOf(bookUrl)).optjstring(null)
                )
            } catch (e: Exception) {
                luaErrorResponse("getBookDescription", e)
            }
        }

    override suspend fun getBookGenres(bookUrl: String): Response<List<String>> =
        withLuaScript { script ->
            try {
                val fn = script.get("getBookGenres")
                if (fn.isnil()) return@withLuaScript Response.Success(emptyList())
                val result = fn.call(LuaValue.valueOf(bookUrl))
                if (!result.istable()) return@withLuaScript Response.Success(emptyList())
                val table = result.checktable()
                val genres = mutableListOf<String>()
                for (i in 1..table.length()) {
                    val v = table.get(LuaValue.valueOf(i)).optjstring(null)
                    if (!v.isNullOrBlank()) genres.add(v)
                }
                Response.Success(genres)
            } catch (e: Exception) {
                luaErrorResponse("getBookGenres", e)
            }
        }

    private suspend fun fetchOptionalStringField(fnName: String, bookUrl: String): Response<String?> =
        withLuaScript { script ->
            try {
                val fn = script.get(fnName)
                if (fn.isnil()) return@withLuaScript Response.Success(null)
                val result = fn.call(LuaValue.valueOf(bookUrl))
                val value = when {
                    result.isnil() -> null
                    result.isstring() || result.isnumber() -> result.tojstring().takeIf { it.isNotBlank() }
                    else -> null
                }
                Response.Success(value)
            } catch (e: Exception) {
                luaErrorResponse(fnName, e)
            }
        }

    override suspend fun getBookRating(bookUrl: String): Response<String?> =
        fetchOptionalStringField("getBookRating", bookUrl)

    override suspend fun getBookStatus(bookUrl: String): Response<String?> =
        fetchOptionalStringField("getBookStatus", bookUrl)

    override suspend fun getBookLastUpdate(bookUrl: String): Response<String?> =
        fetchOptionalStringField("getBookLastUpdate", bookUrl)

    override suspend fun getChapterList(bookUrl: String): Response<List<ChapterResult>> =
        withLuaScript { script ->
            luaEngine.resetShowError()
            try {
                val result = script.get("getChapterList").call(LuaValue.valueOf(bookUrl))
                checkShowError() ?: run {
                    val chapters = if (result.istable()) {
                        convertChapterListTable(result.checktable())
                    } else {
                        emptyList()
                    }
                    Response.Success(chapters)
                }
            } catch (e: Exception) {
                checkShowError() ?: luaErrorResponse("getChapterList", e)
            }
        }


    /**
     * Пагинированный парс списка глав. Вызывается движком если плагин объявил parsePage().
     * Возвращает главы страницы + totalPages. null если функция не объявлена в Lua.
     */
    override suspend fun parsePage(
        bookUrl: String,
        page: Int,
    ): Response<SourceInterface.Catalog.PagedChapterResult>? =
        withLuaScript { script ->
            val fn = script.get("parsePage")
            if (fn.isnil()) return@withLuaScript null
            luaEngine.resetShowError()
            try {
                val result = fn.call(LuaValue.valueOf(bookUrl), LuaValue.valueOf(page))
                checkShowError() ?: run {
                    if (!result.istable()) return@withLuaScript Response.Error(
                        "parsePage returned non-table", Exception()
                    )
                    val table = result.checktable()
                    val chaptersTable = table.get("chapters").opttable(null)
                    val chapters = if (chaptersTable != null) {
                        convertChapterListTable(chaptersTable)
                    } else {
                        emptyList()
                    }
                    val totalPages = table.get("totalPages").optint(1)
                    Response.Success(
                        SourceInterface.Catalog.PagedChapterResult(
                            chapters = chapters,
                            totalPages = totalPages,
                        )
                    )
                }
            } catch (e: Exception) {
                checkShowError() ?: luaErrorResponse("parsePage", e)
            }
        }

    override suspend fun getChapterText(html: String, url: String): String? =
        withLuaScript { script ->
            luaEngine.resetShowError()
            Timber.d("LuaSourceAdapter: getChapterText [$id] url='$url'")
            try {
                val result = script.get("getChapterText").call(
                    LuaValue.valueOf(html),
                    LuaValue.valueOf(url)
                )
                luaEngine.getPendingShowError()?.let { (title, message, authUrl) ->
                    throw PluginShowErrorException(title, message, authUrl)
                }
                result.optjstring(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: PluginShowErrorException) {
                throw e
            } catch (e: Exception) {
                luaEngine.getPendingShowError()?.let { (title, message, authUrl) ->
                    throw PluginShowErrorException(title, message, authUrl)
                }
                Timber.e(e, "Lua getChapterText [$id] url=$url")
                val msg = e.message?.takeIf { it.isNotBlank() } ?: "Unknown Lua error"
                throw IllegalStateException("[$id] getChapterText: $msg", e)
            }
        }

    override suspend fun getChapterText(doc: Document): String? =
        getChapterText(doc.outerHtml(), doc.location())

    override suspend fun getChapterListHash(bookUrl: String): Response<String?> =
        withLuaScript { script ->
            try {
                val fn = script.get("getChapterListHash")
                if (fn.isnil()) Response.Success(null)
                else Response.Success(fn.call(LuaValue.valueOf(bookUrl)).optjstring(null))
            } catch (e: Exception) {
                luaErrorResponse("getChapterListHash", e)
            }
        }

    // Shared FilterableCatalog logic reused by LuaSourceAdapterFilterable and LuaSourceAdapterFull.
    protected suspend fun fetchFilterList(): Response<List<LuaFilter>> =
        withLuaScript { script ->
            luaEngine.resetShowError()
            try {
                val fn = script.get("getFilterList")
                if (fn.isnil()) return@withLuaScript Response.Success(emptyList())
                val result = fn.call()
                checkShowError() ?: Response.Success(parseLuaFilterList(result))
            } catch (e: Exception) {
                checkShowError() ?: luaErrorResponse("getFilterList", e)
            }
        }

    protected suspend fun fetchCatalogFiltered(
        index: Int,
        filters: ActiveFilters
    ): Response<PagedList<BookResult>> =
        withLuaScript { script ->
            luaEngine.resetShowError()
            try {
                val luaFilters = filters.toLuaTable(luaEngine)
                // Fresh-network scope: see getCatalogList — lua http_* run on this
                // thread, so the ThreadLocal set here is visible to them.
                val result = luaEngine.withForceNetwork {
                    script.get("getCatalogFiltered").call(
                        LuaValue.valueOf(index),
                        luaFilters
                    )
                }
                checkShowError() ?: convertLuaResultToPagedList(result)
            } catch (e: Exception) {
                checkShowError() ?: luaErrorResponse("getCatalogFiltered", e)
            }
        }

    // ── Конвертация Lua → Kotlin ──────────────────────────────────────────────

    // protected — доступен подклассам FilterableCatalog
    protected fun convertLuaResultToPagedList(luaResult: LuaValue): Response<PagedList<BookResult>> =
        runtime.convertLuaResultToPagedList(luaResult, index = 0, includeDescription = false)

    internal fun convertLuaTableToBookResult(table: LuaTable) =
        runtime.convertBookTable(table, includeDescription = false)

    private fun convertChapterListTable(table: LuaTable): List<ChapterResult> {
        val flat = Globals.extractTableRows(table, CHAPTER_KEYS, CHAPTER_MODES)
        if (flat != null) {
            val count = flat.size / CHAPTER_KEYS.size
            val chapters = ArrayList<ChapterResult>(count)
            var idx = 0
            for (i in 0 until count) {
                chapters.add(
                    ChapterResult(
                        title = flat[idx++] ?: "",
                        url = flat[idx++] ?: "",
                        volume = flat[idx++],
                        uploaded = flat[idx++]?.toLongOrNull(),
                    )
                )
            }
            return chapters
        }
        val chapters = mutableListOf<ChapterResult>()
        for (i in 1..table.length()) {
            val ch = table.get(i)
            if (ch.istable()) chapters.add(convertLuaTableToChapterResult(ch.checktable()))
        }
        return chapters
    }

    private fun convertLuaTableToChapterResult(table: LuaTable) = ChapterResult(
        title  = table.get("title").optjstring(""),
        url    = table.get("url").optjstring(""),
        volume = table.get("volume").optjstring(null),
        uploaded = table.get("uploaded").takeIf { it.isnumber() }?.tolong()
    )
}

private val CHAPTER_KEYS = arrayOf("title", "url", "volume", "uploaded")
private val CHAPTER_MODES = intArrayOf(
    Globals.EXTRACT_MODE_OPT_STRING,
    Globals.EXTRACT_MODE_OPT_STRING,
    Globals.EXTRACT_MODE_OPT_STRING,
    Globals.EXTRACT_MODE_LONG_NUM,
)

// ── Подклассы ─────────────────────────────────────────────────────────────────

/**
 * Плагин с getSettingsSchema() — постоянные настройки.
 * UI подхватывает через `is SourceInterface.Configurable`.
 */
open class LuaSourceAdapterConfigurable(
    context: Context,
    luaScript: LuaValue,
    luaEngine: LuaEngine,
    iconUrlFromYaml: String? = null,
    fileName: String?,
    private val schema: List<LuaSetting>,
    scriptLease: LuaScriptLease? = null
) : LuaSourceAdapter(context, luaScript, luaEngine, iconUrlFromYaml, fileName, scriptLease),
    SourceInterface.Configurable {

    @Composable
    override fun ScreenConfig() {
        LuaSettingsScreen(context, schema, LuaValue.NIL)
    }
}

/**
 * Плагин с getFilterList() — фильтрация каталога.
 * UI подхватывает через `is SourceInterface.FilterableCatalog`.
 *
 * Ключевой принцип: getFilterList() вызывает Lua каждый раз.
 * Нет кэширования List<LuaFilter> в адаптере — только в ViewModel на время сессии.
 */
class LuaSourceAdapterFilterable(
    context: Context,
    luaScript: LuaValue,
    luaEngine: LuaEngine,
    iconUrlFromYaml: String? = null,
    fileName: String?,
    scriptLease: LuaScriptLease? = null
) : LuaSourceAdapter(context, luaScript, luaEngine, iconUrlFromYaml, fileName, scriptLease),
    SourceInterface.FilterableCatalog {

    override suspend fun getFilterList(): Response<List<LuaFilter>> = fetchFilterList()

    override suspend fun getCatalogFiltered(
        index: Int,
        filters: ActiveFilters
    ): Response<PagedList<BookResult>> = fetchCatalogFiltered(index, filters)
}

/**
 * Плагин с обоими: getSettingsSchema() + getFilterList().
 * Реализует и Configurable и FilterableCatalog.
 * Наследует от LuaSourceAdapterConfigurable (Settings), добавляет FilterableCatalog.
 */
class LuaSourceAdapterFull(
    context: Context,
    luaScript: LuaValue,
    luaEngine: LuaEngine,
    iconUrlFromYaml: String? = null,
    fileName: String?,
    schema: List<LuaSetting>,
    scriptLease: LuaScriptLease? = null
) : LuaSourceAdapterConfigurable(context, luaScript, luaEngine, iconUrlFromYaml, fileName, schema, scriptLease),
    SourceInterface.FilterableCatalog {

    override suspend fun getFilterList(): Response<List<LuaFilter>> = fetchFilterList()

    override suspend fun getCatalogFiltered(
        index: Int,
        filters: ActiveFilters
    ): Response<PagedList<BookResult>> = fetchCatalogFiltered(index, filters)
}
