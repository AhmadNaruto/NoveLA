package my.noveldokusha.scraper

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.encodeToString
import my.noveldokusha.core.utils.AppJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import my.noveldokusha.core.ExtensionManager
import my.noveldokusha.core.atomicWrite
import my.noveldokusha.core.isNovelContentType
import my.noveldokusha.core.isSupportedExtensionContentType
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LuaSourceProviderImpl @Inject constructor(
    private val luaSourceLoader: LuaSourceLoader,
    private val extensionRepository: ExtensionManager,
    @ApplicationContext private val context: Context,
) : LuaSourceProvider {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _sourcesFlow = MutableStateFlow<List<SourceInterface>>(emptyList())
    override val sourcesFlow: Flow<List<SourceInterface>> = _sourcesFlow.asStateFlow()

    private val _loadedSourcesFlow = MutableStateFlow<List<SourceInterface>>(emptyList())
    override val loadedSourcesFlow: StateFlow<List<SourceInterface>> = _loadedSourcesFlow.asStateFlow()

    private val _databasesFlow = MutableStateFlow<List<DatabaseInterface>>(emptyList())
    override val databasesFlow: Flow<List<DatabaseInterface>> = _databasesFlow.asStateFlow()

    private val _loadedDatabasesFlow = MutableStateFlow<List<DatabaseInterface>>(emptyList())
    override val loadedDatabasesFlow: StateFlow<List<DatabaseInterface>> = _loadedDatabasesFlow.asStateFlow()

    private val loadedSignal = CompletableDeferred<Unit>()

    // Сериализует reloadInternal: конкурирующие вызовы не должны гонять
    // сигнатуру и загрузку одновременно.
    private val reloadMutex = Mutex()

    // Сигнатура последней успешной загрузки. Если при повторном reloadInternal
    // (debounce-эмит из getInstalledExtensionsFlow) ничего не изменилось — пропускаем
    // полную перезагрузку Lua-источников. Это убирает второй проход компиляции на старте.
    private var lastSignature: String? = null

    init {
        scope.launch {
            val cachedSources = loadCache()
            if (cachedSources.isNotEmpty()) {
                _sourcesFlow.value = cachedSources
            }
            val cachedDatabases = loadDatabaseCache()
            if (cachedDatabases.isNotEmpty()) {
                _databasesFlow.value = cachedDatabases
            }
            luaSourceLoader.seedBundledDatabases()
            reloadInternal(force = true)
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            extensionRepository.getInstalledExtensionsFlow().debounce(500).collect {
                reloadInternal()
            }
        }
    }

    override suspend fun awaitLoaded() = loadedSignal.await()

    override fun clearCache() {
        luaSourceLoader.clearCache()
        cacheFile().delete()
        databaseCacheFile().delete()
    }

    private fun cacheFile(): File = File(context.filesDir, "source_cache.json")
    private fun databaseCacheFile(): File = File(context.filesDir, "database_cache.json")

    private fun loadCache(): List<SourceInterface> {
        return try {
            val file = cacheFile()
            if (!file.exists()) return emptyList()
            val json = file.readText()
            val entries: List<SourceCacheEntry> = AppJson.decodeFromString(json)
            entries.map {
                CachedSource(
                    id = it.id,
                    name = it.name,
                    nameStrId = it.nameStrId.toIntOrNull() ?: 0,
                    baseUrl = it.baseUrl,
                    language = it.language?.let { lang -> my.noveldokusha.core.LanguageCode.entries.find { it.iso639_1 == lang } },
                    iconUrl = it.iconUrl,
                )
            }
        } catch (e: Exception) {
            Timber.e(e, "LuaSourceProvider: failed to load cache")
            emptyList()
        }
    }

    private fun saveCache(sources: List<SourceInterface>) {
        try {
            val entries = sources.map { it.toCacheEntry() }
            val json = AppJson.encodeToString(entries)
            atomicWrite(cacheFile(), json.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            Timber.e(e, "LuaSourceProvider: failed to save cache")
        }
    }

    private fun loadDatabaseCache(): List<DatabaseInterface> {
        return try {
            val file = databaseCacheFile()
            if (!file.exists()) return emptyList()
            val json = file.readText()
            val entries: List<DatabaseCacheEntry> = AppJson.decodeFromString(json)
            entries.map {
                CachedDatabase(
                    id = it.id,
                    name = it.name.takeIf { n -> n.isNotBlank() },
                    nameStrId = it.nameStrId.toIntOrNull() ?: 0,
                    baseUrl = it.baseUrl,
                    languageTag = it.language,
                    iconUrl = it.iconUrl,
                )
            }
        } catch (e: Exception) {
            Timber.e(e, "LuaSourceProvider: failed to load database cache")
            emptyList()
        }
    }

    private fun saveDatabaseCache(databases: List<DatabaseInterface>) {
        try {
            val entries = databases.map { it.toDatabaseCacheEntry() }
            val json = AppJson.encodeToString(entries)
            atomicWrite(databaseCacheFile(), json.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            Timber.e(e, "LuaSourceProvider: failed to save database cache")
        }
    }

    override suspend fun reload() {
        reloadInternal(force = true)
    }

    private suspend fun reloadInternal(force: Boolean = false) {
        reloadMutex.withLock {
            val signature = computeSignature()
            if (!force && signature == lastSignature) {
                Timber.d("LuaSourceProvider: signature unchanged, skipping reload")
                return
            }
            // Ожидаемое число плагинов — для детекции частичной загрузки.
            // null = не удалось прочитать БД, считаем загрузку полной.
            val expectedCount = runCatching {
                extensionRepository.getEnabledExtensions().count { isSupportedExtensionContentType(it.contentType) }
            }.getOrNull()

            try {
                luaSourceLoader.loadAllPlugins()
                    .onSuccess { plugins ->
                        val novelSources = plugins.sources.filter { isNovelContentType(it.contentType) }
                        val databases = plugins.databases
                        _sourcesFlow.value = novelSources
                        _loadedSourcesFlow.value = novelSources
                        _databasesFlow.value = databases
                        _loadedDatabasesFlow.value = databases
                        saveCache(novelSources)
                        saveDatabaseCache(databases)
                        val loadedCount = novelSources.size + databases.size
                        val complete = expectedCount == null || loadedCount >= expectedCount
                        if (loadedCount > 0 && complete) {
                            lastSignature = computeSignature()
                        } else if (!complete) {
                            Timber.w(
                                "LuaSourceProvider: partial load ($loadedCount/$expectedCount), keeping stale signature for retry"
                            )
                        }
                        if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
                        Timber.d("LuaSourceProvider: loaded ${novelSources.size} sources, ${databases.size} databases")
                    }
                    .onFailure { err ->
                        if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
                        Timber.e(err, "LuaSourceProvider: reload failed")
                    }
            } catch (e: Exception) {
                if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
                Timber.e(e, "LuaSourceProvider: exception during reload")
            }
        }
    }

    /**
     * Хэш состояния, от которого зависит загрузка Lua-источников и баз данных:
     * включённые расширения (id/version), настройки (codeUrl/icon) и файлы .lua на диске.
     * Вычисляется без компиляции — только чтение БД и атрибутов файлов.
     */
    private suspend fun computeSignature(): String {
        val enabled = try {
            extensionRepository.getEnabledExtensions()
                .filter { isSupportedExtensionContentType(it.contentType) }
        } catch (e: Exception) {
            Timber.e(e, "computeSignature: getEnabledExtensions failed")
            // Уникальная строка: сбой чтения БД не должен совпадать с lastSignature,
            // иначе релоад молча пропустится именно в момент, когда уместен ретрай.
            return "signature-error-" + System.nanoTime()
        }
        val parts = enabled
            .sortedBy { it.id }
            .map { ext ->
                val settings = try {
                    extensionRepository.getExtensionSettings(ext.id)
                } catch (e: Exception) {
                    Timber.e(e, "computeSignature: settings failed for ${ext.id}")
                    null
                }
                val file = luaSourceLoader.scriptFile(ext.id)
                "${ext.id}:${ext.version}:${ext.enabled}:${file.lastModified()}:${file.length()}:${settings?.hashCode() ?: 0}"
            }
        return parts.joinToString("|")
    }
}

private fun SourceInterface.toCacheEntry(): SourceCacheEntry =
    SourceCacheEntry(
        id = id,
        name = name ?: "",
        nameStrId = nameStrId.toString(),
        baseUrl = baseUrl,
        language = (this as? SourceInterface.Catalog)?.language?.iso639_1,
        iconUrl = (this as? SourceInterface.Catalog)?.iconUrl,
    )

private fun DatabaseInterface.toDatabaseCacheEntry(): DatabaseCacheEntry =
    DatabaseCacheEntry(
        id = id,
        name = name ?: "",
        nameStrId = nameStrId.toString(),
        baseUrl = baseUrl,
        language = languageTag,
        iconUrl = iconUrl,
    )
