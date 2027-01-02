package my.noveldokusha.scraper

import android.content.Context
import androidx.compose.runtime.Composable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.interceptors.PluginUARegistry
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

    // LuaJ Globals and runtime execution states (stacks) are not thread-safe.
    // Concurrent calls from multiple coroutines on Dispatchers.IO to the same luaScript
    // can corrupt the VM execution state and trigger random JVM crashes.
    // This mutex serializes all calls to the shared Lua state per source.
    protected val mutex = Mutex()

    // Retains luaScript directly only for ad-hoc/unit-test instances without an LRU VM lease.
    private val directScript: LuaValue? = if (scriptLease == null) luaScript else null
    private val hasParsePage: Boolean = try { !luaScript.get("parsePage").isnil() } catch (_: Exception) { false }

    // Метаданные читаем из Lua один раз при создании
    private val metadata: SourceMetadata = extractMetadataFrom(luaScript)

    override val id: String      = metadata.id
    override val nameStrId: Int  = 0
    override val name: String    = metadata.name.ifEmpty { "Unknown" }
    override val baseUrl: String = metadata.url.ifEmpty {
        try { luaScript.get("baseUrl").optjstring("") } catch (_: Exception) { "" }
    }
    override val catalogUrl: String = baseUrl
    override val charset: String = metadata.charset ?: "UTF-8"
    override val contentType: String get() = metadata.contentType

    // Готовый Referer для картинок (коверов) — глобал referer из скрипта.
    // "" = не указано → авто-рефер от URL картинки.
    override val referer: String = readRefererFrom(luaScript)

    override val language: LanguageCode? = when (metadata.language.lowercase().trim()) {
        "mtl", "multi" -> LanguageCode.MTL
        else -> LanguageCode.entries.find { it.iso639_1.equals(metadata.language, ignoreCase = true) }
            ?: LanguageCode.ENGLISH
    }

    override val languageTag: String? = metadata.language.takeIf { it.isNotBlank() }
    override val iconResId: Int? = null

    override val iconUrl: String? = iconUrlFromYaml
        ?: metadata.icon.takeIf { it.isNotEmpty() }?.let { icon ->
            if (icon.startsWith("http")) icon
            else "${baseUrl.trimEnd('/')}/$icon"
        }

    init {
        validateLuaScript(luaScript)
        registerCfOptions(luaScript)
        registerUAPreset(luaScript)
    }

    private fun registerCfOptions(script: LuaValue) {
        if (baseUrl.isEmpty()) return
        val cfTable = try { script.get("cf_options") } catch (_: Exception) { return }
        if (cfTable.isnil() || !cfTable.istable()) return
        val t = cfTable.checktable()

        val whitelist = t.get("whitelist").optboolean(false)

        val ignoreMarkers = mutableSetOf<String>()
        val markersTable = t.get("ignore_markers").opttable(null)
        if (markersTable != null) {
            for (i in 1..markersTable.length()) {
                val m = markersTable.get(LuaValue.valueOf(i)).optjstring(null)
                if (!m.isNullOrBlank()) ignoreMarkers.add(m)
            }
        }

        val triggerMarkers = mutableSetOf<String>()
        val triggerTable = t.get("trigger_markers").opttable(null)
        if (triggerTable != null) {
            for (i in 1..triggerTable.length()) {
                val m = triggerTable.get(LuaValue.valueOf(i)).optjstring(null)
                if (!m.isNullOrBlank()) triggerMarkers.add(m)
            }
        }

        val host = try {
            java.net.URI(baseUrl).host ?: return
        } catch (_: Exception) { return }

        my.noveldokusha.network.interceptors.LuaCfOptionsRegistry.register(
            host,
            my.noveldokusha.network.interceptors.CfDomainOptions(
                whitelist = whitelist,
                ignoreMarkers = ignoreMarkers,
                triggerMarkers = triggerMarkers
            ),
            sourceId = id
        )
    }

    private fun registerUAPreset(script: LuaValue) {
        val fn = try {
            script.get("getUserAgentPreset")
        } catch (e: Exception) {
            Timber.d(e, "registerUAPreset: get failed id=$id")
            return
        }
        // getUserAgentPreset is optional in Lua plugins; omitting it is normal.
        if (fn.isnil()) return
        if (!fn.isfunction()) {
            Timber.w("registerUAPreset: getUserAgentPreset is not a function id=$id")
            return
        }
        val presetName = try {
            fn.call().optjstring(null)
        } catch (e: Exception) {
            Timber.w(e, "registerUAPreset: call failed id=$id")
            return
        }
        if (presetName.isNullOrBlank()) return
        PluginUARegistry.register(id, presetName)
        if (baseUrl.isNotEmpty()) {
            try {
                val host = java.net.URI(baseUrl).host
                if (host != null) PluginUARegistry.registerHost(host, presetName, sourceId = id)
            } catch (_: Exception) {}
        }
        Timber.i("registerUAPreset: registered id=$id host=$baseUrl presetName=$presetName")
    }

    protected suspend fun <T> withSourceContext(block: suspend () -> T): T =
        withContext(luaEngine.currentSourceId.asContextElement(id)) {
            block()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    protected suspend fun <T> withLuaScript(block: suspend (LuaValue) -> T): T =
        withContext(luaExecutionDispatcher) {
            mutex.withLock {
                withSourceContext {
                    val lease = scriptLease
                    if (lease != null) {
                        lease.withScript(block)
                    } else {
                        block(requireNotNull(directScript))
                    }
                }
            }
        }

    private companion object {
        @OptIn(ExperimentalCoroutinesApi::class)
        val luaExecutionDispatcher = Dispatchers.IO.limitedParallelism(8)
    }

    // ── Метаданные ────────────────────────────────────────────────────────────

    // Чтение глобальной метки типа книги из Lua-скрипта плагина.
    // "" = не указано/новелла; валидация на границе чтения.
    private fun readContentTypeFrom(script: LuaValue): String {
        val raw = try { script.get("content_type").optjstring("") } catch (_: Exception) { "" }
        return raw.lowercase().takeIf { it == "manga" || it == "novel" || it == "video" } ?: ""
    }

    // Чтение глобального Referer для картинок (коверов) из Lua-скрипта плагина.
    // "" = не указано; валидация на границе чтения.
    private fun readRefererFrom(script: LuaValue): String {
        val raw = try { script.get("referer").optjstring("") } catch (_: Exception) { "" }
        return raw.trim()
    }

    private fun extractMetadataFrom(script: LuaValue): SourceMetadata {
        fun s(key: String, def: String = "") = try {
            script.get(key).optjstring(def)
        } catch (_: Exception) { def }

        return SourceMetadata(
            id          = s("id", fileName?.let { "lua_${it}" } ?: "lua_unknown"),
            name        = s("name", "Unknown Source"),
            version     = s("version", "1.0.0"),
            description = s("description"),
            url         = s("baseUrl"),
            icon        = s("icon"),
            language    = s("language", "en"),
            charset     = s("charset").takeIf { it.isNotBlank() },
            contentType = readContentTypeFrom(script)
        )
    }

    internal fun extractMetadata(): SourceMetadata = metadata

    internal fun requiredLuaFunctions(): List<String> {
        val required = mutableListOf(
            "getCatalogList", "getCatalogSearch", "getBookTitle",
            "getBookCoverImageUrl", "getBookDescription", "getChapterText"
        )
        if (!hasParsePage) required.add("getChapterList")
        return required
    }

    private fun validateLuaScript(script: LuaValue) {
        requiredLuaFunctions().forEach { fn ->
            if (script.get(fn).isnil())
                Timber.w("LuaSourceAdapter [${metadata.id}]: missing '$fn'")
        }
    }

    protected fun checkShowError(): Response.Error? {
        val triple = luaEngine.getPendingShowError() ?: return null
        val (title, message, authUrl) = triple
        return Response.Error(
            message = message,
            exception = PluginShowErrorException(title, message, authUrl),
            pluginErrorTitle = title,
            pluginErrorMessage = message,
            pluginAuthUrl = authUrl
        )
    }

    protected fun luaErrorResponse(fnName: String, e: Exception): Response.Error {
        if (e is CancellationException) throw e
        Timber.e(e, "Lua $fnName [${metadata.id}]")
        val msg = e.message?.takeIf { it.isNotBlank() } ?: "Unknown Lua error"
        return Response.Error("[${metadata.id}] $fnName: $msg", e)
    }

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
            Timber.d("LuaSourceAdapter: getChapterText [${metadata.id}] url='$url'")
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
                Timber.e(e, "Lua getChapterText [${metadata.id}] url=$url")
                val msg = e.message?.takeIf { it.isNotBlank() } ?: "Unknown Lua error"
                throw IllegalStateException("[${metadata.id}] getChapterText: $msg", e)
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
    protected fun convertLuaResultToPagedList(luaResult: LuaValue): Response<PagedList<BookResult>> {
        if (!luaResult.istable()) return Response.Success(PagedList(listOf(), 0, true))
        return try {
            val table = luaResult.checktable()
            val itemsTable = table.get("items").opttable(null)
            val items = if (itemsTable != null) {
                convertCatalogItemsTable(itemsTable)
            } else {
                emptyList()
            }
            val hasNext = table.get("hasNext").optboolean(false)
            Response.Success(PagedList(items, 0, !hasNext))
        } catch (e: Exception) {
            Timber.e(e, "convertLuaResultToPagedList failed")
            Response.Error(e.message ?: "Conversion error", e)
        }
    }

    internal fun convertLuaTableToBookResult(table: LuaTable) = BookResult(
        title         = table.get("title").optjstring(""),
        url           = table.get("url").optjstring(""),
        coverImageUrl = table.get("cover").optjstring(""),
        // rating: string | number | nil. Числа (например 4.6) конвертируются в строку.
        rating        = table.get("rating").let { v ->
            when {
                v.isnil() -> null
                v.isstring() || v.isnumber() -> v.tojstring().takeIf { it.isNotBlank() }
                else -> null
            }
        },
        // МОСТ: contentType — свойство источника (глобальная метка скрипта),
        // а не поле таблицы книги. Используется кэшированное значение из SourceMetadata.
        contentType   = contentType
    )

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

    private fun convertCatalogItemsTable(table: LuaTable): List<BookResult> {
        val flat = Globals.extractTableRows(table, BOOK_KEYS, BOOK_MODES)
        if (flat != null) {
            val count = flat.size / BOOK_KEYS.size
            val items = ArrayList<BookResult>(count)
            var idx = 0
            for (i in 0 until count) {
                items.add(
                    BookResult(
                        title = flat[idx++] ?: "",
                        url = flat[idx++] ?: "",
                        coverImageUrl = flat[idx++] ?: "",
                        rating = flat[idx++]?.takeIf { it.isNotBlank() },
                        contentType = contentType,
                    )
                )
            }
            return items
        }
        val items = mutableListOf<BookResult>()
        for (i in 1..table.length()) {
            val item = table.get(i)
            if (item.istable()) items.add(convertLuaTableToBookResult(item.checktable()))
        }
        return items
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
private val BOOK_KEYS = arrayOf("title", "url", "cover", "rating")
private val BOOK_MODES = intArrayOf(
    Globals.EXTRACT_MODE_OPT_STRING,
    Globals.EXTRACT_MODE_OPT_STRING,
    Globals.EXTRACT_MODE_OPT_STRING,
    Globals.EXTRACT_MODE_STR_OR_NUM,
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
