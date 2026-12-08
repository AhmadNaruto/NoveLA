package my.noveldokusha.scraper

import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.utils.refererFor
import my.noveldokusha.network.NetworkClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class Scraper @Inject constructor(
    @Suppress("UNUSED_PARAMETER") networkClient: NetworkClient,
    @Suppress("UNUSED_PARAMETER") appPreferences: AppPreferences,
    // Интерфейс вместо LuaSourceLoader — нет зависимости от Android Context
    private val luaSourceProvider: LuaSourceProvider
) {
    private val scraperScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _luaSources = MutableStateFlow<Set<SourceInterface>>(emptySet())
    val luaSources: StateFlow<Set<SourceInterface>> = _luaSources.asStateFlow()

    private val _luaDatabases = MutableStateFlow<List<DatabaseInterface>>(emptyList())
    val databasesFlow: StateFlow<List<DatabaseInterface>> = _luaDatabases.asStateFlow()

    init {
        scraperScope.launch {
            launch {
                luaSourceProvider.sourcesFlow.collect { sources ->
                    _luaSources.value = sources.toSet()
                    Timber.d("Lua sources updated: ${sources.size}")
                }
            }
            launch {
                // Guard against unstubbed Mockito mocks in unit tests
                @Suppress("USELESS_ELVIS")
                val dbFlow: Flow<List<DatabaseInterface>> = luaSourceProvider.databasesFlow ?: return@launch
                dbFlow.collect { databases ->
                    _luaDatabases.value = databases
                    Timber.d("Lua databases updated: ${databases.size}")
                }
            }
        }
    }

    suspend fun awaitLoaded() = luaSourceProvider.awaitLoaded()

    fun clearCache() = luaSourceProvider.clearCache()

    /** Все источники включая CachedSource заглушки (для UI) */
    val sourcesList: Set<SourceInterface>
        get() = _luaSources.value

    /** Только загруженные реальные Lua-источники (для data-операций) */
    val loadedSourcesList: Set<SourceInterface>
        get() = luaSourceProvider.loadedSourcesFlow.value.toSet()

    /** All databases including CachedDatabase placeholders (for UI) */
    val databasesList: Set<DatabaseInterface>
        get() = _luaDatabases.value.toSet()

    /** Only loaded real Lua database adapters (for data operations) */
    val loadedDatabasesList: List<DatabaseInterface>
        get() = @Suppress("USELESS_ELVIS") (luaSourceProvider.loadedDatabasesFlow?.value ?: emptyList())

    val sourcesCatalogListFlow: kotlinx.coroutines.flow.Flow<List<SourceInterface.Catalog>> =
        _luaSources.map { lua ->
            lua.filterIsInstance<SourceInterface.Catalog>()
        }

    val sourcesLanguagesListFlow: kotlinx.coroutines.flow.Flow<List<my.noveldokusha.core.LanguageCode>> =
        sourcesCatalogListFlow.map { catalogs ->
            catalogs.mapNotNull { it.language }.distinct()
        }

    private fun String.isCompatibleWithBaseUrl(baseUrl: String): Boolean {
        if (baseUrl.isBlank()) return false
        val a = if (endsWith("/")) this else "$this/"
        val b = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        return a.startsWith(b)
    }

    fun getCompatibleSource(url: String): SourceInterface? =
        loadedSourcesList.find { url.isCompatibleWithBaseUrl(it.baseUrl) }

    /** Referer для картинок книги/каталога: глобал плагина, иначе хост страницы. */
    fun coverReferer(pageUrl: String): String {
        val custom = getCompatibleSource(pageUrl)?.referer?.trim().orEmpty()
            .ifEmpty { getCompatibleDatabase(pageUrl)?.referer?.trim().orEmpty() }
        if (custom.isNotEmpty()) return custom
        return refererFor(pageUrl)
    }

    fun getCompatibleSourceCatalog(url: String): SourceInterface.Catalog? =
        loadedSourcesList.filterIsInstance<SourceInterface.Catalog>()
            .find { url.isCompatibleWithBaseUrl(it.baseUrl) }

    fun getCompatibleDatabase(url: String): DatabaseInterface? =
        loadedDatabasesList.find { url.isCompatibleWithBaseUrl(it.baseUrl) }

    fun getCompatibleDatabaseDisplay(url: String): DatabaseInterface? =
        getCompatibleDatabase(url) ?: databasesList.find { url.isCompatibleWithBaseUrl(it.baseUrl) }

    fun isUrlSupported(url: String) = sourcesList.find { url.isCompatibleWithBaseUrl(it.baseUrl) } != null

    fun getSourceId(url: String): String? = sourcesList.find { url.isCompatibleWithBaseUrl(it.baseUrl) }?.id
}
