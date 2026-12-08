package my.noveldokusha.scraper

import com.github.anaruto.lua.Globals
import com.github.anaruto.lua.LuaTable
import com.github.anaruto.lua.LuaValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.interceptors.CfDomainOptions
import my.noveldokusha.network.interceptors.LuaCfOptionsRegistry
import my.noveldokusha.network.interceptors.PluginUARegistry
import my.noveldokusha.scraper.configs.SourceMetadata
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.PluginShowErrorException
import timber.log.Timber
import java.net.URI

/**
 * Shared runtime support for Lua plugin adapters ([LuaSourceAdapter] and [LuaDatabaseAdapter]).
 * Centralizes metadata extraction, CF/UA registration, serialized Lua VM access,
 * error translation, and fast JNI-assisted book list conversion.
 */
internal class LuaPluginRuntime(
    luaScript: LuaValue,
    val luaEngine: LuaEngine,
    iconUrlFromYaml: String? = null,
    fileName: String?,
    private val scriptLease: LuaScriptLease? = null,
) {
    private val mutex = Mutex()
    private val directScript: LuaValue? = if (scriptLease == null) luaScript else null

    val metadata: SourceMetadata = extractMetadataFrom(luaScript, fileName)
    val id: String = metadata.id
    val name: String = metadata.name.ifEmpty { "Unknown" }
    val baseUrl: String = metadata.url
    val charset: String = metadata.charset ?: "UTF-8"
    val contentType: String = metadata.contentType
    val referer: String = readRefererFrom(luaScript)
    val languageTag: String? = metadata.language.takeIf { it.isNotBlank() }

    val language: LanguageCode? = when (metadata.language.lowercase().trim()) {
        "mtl", "multi" -> LanguageCode.MTL
        else -> LanguageCode.entries.find { it.iso639_1.equals(metadata.language, ignoreCase = true) }
            ?: LanguageCode.ENGLISH
    }

    val iconUrl: String? = iconUrlFromYaml?.takeIf { it.isNotBlank() }
        ?: metadata.icon.takeIf { it.isNotEmpty() }?.let { icon ->
            if (icon.startsWith("http")) icon
            else "${baseUrl.trimEnd('/')}/$icon"
        }

    fun registerNetworkOverrides(script: LuaValue) {
        registerCfOptions(script)
        registerUAPreset(script)
    }

    fun validateRequiredFunctions(script: LuaValue, required: List<String>, ownerTag: String) {
        required.forEach { fn ->
            if (script.get(fn).isnil()) {
                Timber.w("$ownerTag [$id]: missing '$fn'")
            }
        }
    }

    suspend fun <T> withLuaScript(block: suspend (LuaValue) -> T): T =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                luaEngine.currentSourceId.set(id)
                try {
                    val lease = scriptLease
                    if (lease != null) {
                        lease.withScript(block)
                    } else {
                        block(requireNotNull(directScript))
                    }
                } finally {
                    luaEngine.currentSourceId.set(null)
                }
            }
        }

    fun checkShowError(): Response.Error? {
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

    fun luaErrorResponse(fnName: String, e: Exception): Response.Error {
        if (e is CancellationException) throw e
        Timber.e(e, "Lua $fnName [$id]")
        val msg = e.message?.takeIf { it.isNotBlank() } ?: "Unknown Lua error"
        return Response.Error("[$id] $fnName: $msg", e)
    }

    fun convertLuaResultToPagedList(
        luaResult: LuaValue,
        index: Int = 0,
        includeDescription: Boolean = false,
        bookContentType: String = contentType,
    ): Response<PagedList<BookResult>> {
        if (!luaResult.istable()) return Response.Success(PagedList(listOf(), index, true))
        return try {
            val table = luaResult.checktable()
            val itemsTable = table.get("items").opttable(null)
            val items = if (itemsTable != null) {
                convertBooksTable(
                    table = itemsTable,
                    includeDescription = includeDescription,
                    bookContentType = bookContentType,
                )
            } else {
                emptyList()
            }
            val hasNext = table.get("hasNext").optboolean(false)
            Response.Success(PagedList(items, index, !hasNext))
        } catch (e: Exception) {
            Timber.e(e, "convertLuaResultToPagedList failed")
            Response.Error(e.message ?: "Conversion error", e)
        }
    }

    fun convertBooksTable(
        table: LuaTable,
        includeDescription: Boolean = false,
        bookContentType: String = contentType,
    ): List<BookResult> {
        val keys = if (includeDescription) DB_BOOK_KEYS else SOURCE_BOOK_KEYS
        val modes = if (includeDescription) DB_BOOK_MODES else SOURCE_BOOK_MODES
        val flat = Globals.extractTableRows(table, keys, modes)
        if (flat != null) {
            val stride = keys.size
            val count = flat.size / stride
            val items = ArrayList<BookResult>(count)
            var idx = 0
            for (i in 0 until count) {
                val title = flat[idx++] ?: ""
                val url = flat[idx++] ?: ""
                val cover = flat[idx++] ?: ""
                val fourth = flat[idx++]
                items.add(
                    if (includeDescription) {
                        BookResult(
                            title = title,
                            url = url,
                            coverImageUrl = cover,
                            description = fourth ?: "",
                            contentType = bookContentType,
                        )
                    } else {
                        BookResult(
                            title = title,
                            url = url,
                            coverImageUrl = cover,
                            rating = fourth?.takeIf { it.isNotBlank() },
                            contentType = bookContentType,
                        )
                    }
                )
            }
            return items
        }

        val items = mutableListOf<BookResult>()
        for (i in 1..table.length()) {
            val item = table.get(i)
            if (item.istable()) {
                items.add(convertBookTable(item.checktable(), includeDescription, bookContentType))
            }
        }
        return items
    }

    fun convertBookTable(
        table: LuaTable,
        includeDescription: Boolean = false,
        bookContentType: String = contentType,
    ): BookResult = BookResult(
        title = table.get("title").optjstring(""),
        url = table.get("url").optjstring(""),
        coverImageUrl = table.get("cover").optjstring(""),
        description = if (includeDescription) table.get("description").optjstring("") else "",
        rating = if (includeDescription) {
            null
        } else {
            table.get("rating").let { v ->
                when {
                    v.isnil() -> null
                    v.isstring() || v.isnumber() -> v.tojstring().takeIf { it.isNotBlank() }
                    else -> null
                }
            }
        },
        contentType = bookContentType,
    )

    private fun registerCfOptions(script: LuaValue) {
        if (baseUrl.isEmpty()) return
        val cfTable = try { script.get("cf_options") } catch (_: Exception) { return }
        if (cfTable.isnil() || !cfTable.istable()) return
        val t = cfTable.checktable()

        val whitelist = t.get("whitelist").optboolean(false)
        val ignoreMarkers = readStringArray(t.get("ignore_markers").opttable(null))
        val triggerMarkers = readStringArray(t.get("trigger_markers").opttable(null))

        val host = try {
            URI(baseUrl).host ?: return
        } catch (_: Exception) { return }

        LuaCfOptionsRegistry.register(
            host,
            CfDomainOptions(
                whitelist = whitelist,
                ignoreMarkers = ignoreMarkers,
                triggerMarkers = triggerMarkers
            ),
            sourceId = id
        )
    }

    private fun registerUAPreset(script: LuaValue) {
        val fn = try { script.get("getUserAgentPreset") } catch (_: Exception) {
            Timber.w("registerUAPreset: get failed id=$id")
            return
        }
        if (fn.isnil()) return
        val presetName = fn.call().optjstring(null) ?: return
        if (presetName.isBlank()) return
        PluginUARegistry.register(id, presetName)
        if (baseUrl.isNotEmpty()) {
            try {
                val host = URI(baseUrl).host
                if (host != null) PluginUARegistry.registerHost(host, presetName, sourceId = id)
            } catch (_: Exception) {}
        }
        Timber.i("registerUAPreset: registered id=$id host=$baseUrl presetName=$presetName")
    }

    companion object {
        private val SOURCE_BOOK_KEYS = arrayOf("title", "url", "cover", "rating")
        private val SOURCE_BOOK_MODES = intArrayOf(
            Globals.EXTRACT_MODE_OPT_STRING,
            Globals.EXTRACT_MODE_OPT_STRING,
            Globals.EXTRACT_MODE_OPT_STRING,
            Globals.EXTRACT_MODE_STR_OR_NUM,
        )
        private val DB_BOOK_KEYS = arrayOf("title", "url", "cover", "description")
        private val DB_BOOK_MODES = intArrayOf(
            Globals.EXTRACT_MODE_OPT_STRING,
            Globals.EXTRACT_MODE_OPT_STRING,
            Globals.EXTRACT_MODE_OPT_STRING,
            Globals.EXTRACT_MODE_OPT_STRING,
        )

        fun readContentTypeFrom(script: LuaValue): String {
            val raw = try { script.get("content_type").optjstring("") } catch (_: Exception) { "" }
            return raw.lowercase()
                .takeIf { it == "manga" || it == "novel" || it == "video" || it == "database" }
                ?: ""
        }

        fun readRefererFrom(script: LuaValue): String {
            val raw = try { script.get("referer").optjstring("") } catch (_: Exception) { "" }
            return raw.trim()
        }

        fun extractMetadataFrom(script: LuaValue, fileName: String?): SourceMetadata {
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

        fun readStringList(table: LuaTable?): List<String> {
            if (table == null) return emptyList()
            val list = mutableListOf<String>()
            for (i in 1..table.length()) {
                val v = table.get(LuaValue.valueOf(i)).optjstring(null)
                if (!v.isNullOrBlank()) list.add(v)
            }
            return list
        }

        private fun readStringArray(table: LuaTable?): Set<String> {
            if (table == null) return emptySet()
            return readStringList(table).toSet()
        }
    }
}
