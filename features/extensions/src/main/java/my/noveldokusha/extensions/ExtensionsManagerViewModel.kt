package my.noveldokusha.extensions

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import my.noveldokusha.core.ExtensionManager
import my.noveldokusha.core.isSupportedExtensionContentType
import my.noveldokusha.core.utils.parseJsonObjectMap
import my.noveldokusha.core.utils.parseYamlMap
import my.noveldokusha.core.utils.toJsonString
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.appPreferences.ExtensionInfoCached
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.scraper.LuaSourceLoader
import my.noveldokusha.scraper.LuaSourceProvider
import my.noveldokusha.data.ScraperRepository
import timber.log.Timber
import my.noveldokusha.core.getLanguageDisplayName
import my.noveldokusha.text_translator.domain.TranslationManager
import javax.inject.Inject

@HiltViewModel
class ExtensionsManagerViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val extensionManager: ExtensionManager,
    private val httpClient: NetworkClient,
    private val appPreferences: AppPreferences,
    private val scraperRepository: ScraperRepository,
    private val luaSourceLoader: LuaSourceLoader,          // ← для скачивания .lua
    private val luaSourceProvider: LuaSourceProvider,
    private val translationManager: TranslationManager,
) : ViewModel() {

    private val _state = MutableStateFlow(ExtensionsScreenState())
    val state: StateFlow<ExtensionsScreenState> = _state.asStateFlow()

    // ponytail: реактивный поток для Compose — чтобы иконка переводчика
    // в CatalogList обновлялась при переключении per-plugin toggle.
    val pluginEnabledMap: StateFlow<Map<String, Boolean>> =
        appPreferences.TRANSLATION_PLUGIN_ENABLED_MAP.flow()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), appPreferences.TRANSLATION_PLUGIN_ENABLED_MAP.value)

    /** Сериализует импорт/сохранение/сброс локальных Lua-скриптов,
     *  чтобы параллельные операции не гоняли reload() и запись файлов одновременно. */
    private val localMutex = Mutex()

    private var cachedAvailableExtensions: List<ExtensionInfo>? = null
    private var lastFetchTime: Long = 0
    private val CACHE_DURATION_MS = 5 * 60 * 1000L

    init {
        _state.update {
            it.copy(
                selectedLanguages = appPreferences.EXTENSIONS_LANGUAGES_FILTER.value,
                repositoryUrl = appPreferences.EXTENSIONS_REPOSITORY_URL.value
            )
        }

        // Реактивно синхронизируем список установленных расширений
        viewModelScope.launch {
            extensionManager.getInstalledExtensionsFlow().collectLatest { extensions ->
                _state.update { it.copy(extensions = extensions.filter { ext -> isSupportedExtensionContentType(ext.contentType) }) }
                updateAvailableExtensionsStatus()
            }
        }

        // Загружаем кеш и (при необходимости) актуальные данные из сети — на фоновом потоке
        viewModelScope.launch {
            loadCachedExtensions()        // выставляет cachedAvailableExtensions + lastFetchTime
            loadAllAvailableExtensions()
        }
    }

    fun onEvent(event: ExtensionsScreenEvent) = when (event) {
        is ExtensionsScreenEvent.OnExtensionToggle       -> toggleExtension(event.extensionId, event.enabled)
        is ExtensionsScreenEvent.OnExtensionUninstall    -> uninstallExtension(event.extensionId)
        is ExtensionsScreenEvent.OnExtensionConfigure    -> openTranslationSettings(event.extensionId)
        ExtensionsScreenEvent.OnRefresh                  -> refreshAll()
        ExtensionsScreenEvent.OnShowRepositoryDialog     -> _state.update { it.copy(showRepositoryDialog = true) }
        ExtensionsScreenEvent.OnHideRepositoryDialog     -> _state.update { it.copy(showRepositoryDialog = false) }
        is ExtensionsScreenEvent.OnUpdateRepositoryUrl   -> updateRepositoryUrl(event.url)
        is ExtensionsScreenEvent.OnLanguageFilterToggle  -> toggleLanguageFilter(event.languageCode)
        is ExtensionsScreenEvent.OnLanguageFilterClear   -> clearLanguageFilter(event.languageCode)
        ExtensionsScreenEvent.OnBackPressed              -> Unit
        is ExtensionsScreenEvent.OnExtensionInstall      -> installExtension(event.extensionId)
        ExtensionsScreenEvent.OnUpdateAll                -> updateAllExtensions()
        is ExtensionsScreenEvent.OnExtensionUninstallById -> uninstallExtensionById(event.extensionId)
        is ExtensionsScreenEvent.OnEditLuaClick           -> openLuaEditor(event.extensionId)
        ExtensionsScreenEvent.OnLuaEditorDismiss          -> closeLuaEditor()
        is ExtensionsScreenEvent.OnLuaEditorChange        -> updateLuaEditorText(event.code)
        ExtensionsScreenEvent.OnLuaEditorSave             -> saveLuaEditor()
        is ExtensionsScreenEvent.OnResetLuaClick          -> resetLuaExtension(event.extensionId)
        ExtensionsScreenEvent.OnTranslationSettingsDismiss -> closeTranslationSettings()
    }

    // ── Загрузка доступных расширений из репозитория ─────────────────────────

    private fun loadAllAvailableExtensions(forceRefresh: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedAvailableExtensions != null && now - lastFetchTime < CACHE_DURATION_MS) {
            applyCache()
            return
        }

        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            // Пустой URL репозитория — это не ошибка: работаем только с локально установленными плагинами,
            // поэтому не ходим в сеть и не выставляем state.error.
            val repoUrl = _state.value.repositoryUrl.trim()
            if (repoUrl.isEmpty()) {
                _state.update { it.copy(isLoading = false, error = null) }
                return@launch
            }
            try {
                val noCacheHeaders = if (forceRefresh) mapOf("Cache-Control" to "no-cache") else null
                val responseBody = withContext(Dispatchers.IO) {
                    val response = if (noCacheHeaders != null) {
                        httpClient.getWithHeaders(repoUrl, noCacheHeaders)
                    } else {
                        httpClient.get(repoUrl)
                    }
                    response.body.string()
                }
                val repoIndex = withContext(Dispatchers.Default) {
                    parseYamlMap(responseBody)
                        ?: error("Invalid repository YAML index")
                }

                @Suppress("UNCHECKED_CAST")
                val libraries = (repoIndex["libraries"] as? List<*>)
                    ?.mapNotNull { it as? Map<String, Any> }
                    ?: emptyList()
                if (libraries.isNotEmpty()) {
                    try {
                        luaSourceLoader.syncLibraries(libraries, forceRefresh = forceRefresh)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Failed to sync Lua libraries")
                    }
                }

                @Suppress("UNCHECKED_CAST")
                val languages = (repoIndex["languages"] as? Map<String, Map<String, Any>>).orEmpty()
                val fetchSemaphore = Semaphore(6)
                val langExt = coroutineScope {
                    languages.entries.map { (langCode, langInfo) ->
                        async {
                            fetchSemaphore.withPermit {
                                val list = mutableListOf<ExtensionInfo>()
                                try {
                                    val langUrl = langInfo["url"] as String
                                    val langBody = withContext(Dispatchers.IO) {
                                        val resp = if (noCacheHeaders != null) {
                                            httpClient.getWithHeaders(langUrl, noCacheHeaders)
                                        } else {
                                            httpClient.get(langUrl)
                                        }
                                        resp.body.string()
                                    }
                                    val langData = withContext(Dispatchers.Default) {
                                        parseYamlMap(langBody)
                                            ?: error("Invalid language YAML index")
                                    }

                                    @Suppress("UNCHECKED_CAST")
                                    val sources = (langData["sources"] as? List<Map<String, Any>>).orEmpty()
                                    sources.forEach { src ->
                                        parseRemoteExtensionEntry(
                                            src = src,
                                            defaultLanguage = langCode,
                                            defaultContentType = "",
                                        )?.let(list::add)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Timber.w(e, "Failed to load language $langCode")
                                }
                                list
                            }
                        }
                    }.awaitAll().flatten()
                }

                @Suppress("UNCHECKED_CAST")
                val topLevelDatabases = (repoIndex["databases"] as? List<Map<String, Any>>).orEmpty()
                    .mapNotNull { db ->
                        parseRemoteExtensionEntry(
                            src = db,
                            defaultLanguage = "en",
                            defaultContentType = "database",
                        )
                    }

                val seenIds = HashSet<String>(langExt.size + topLevelDatabases.size)
                val allExt = buildList {
                    for (ext in langExt) {
                        if (seenIds.add(ext.id)) add(ext)
                    }
                    for (db in topLevelDatabases) {
                        if (seenIds.add(db.id)) add(db)
                    }
                }

                cachedAvailableExtensions = allExt
                lastFetchTime = now

                // Сохраняем в кеш для быстрой загрузки при следующем запуске
                saveCachedExtensions(allExt)

                val langList = allExt.groupBy { it.language }
                    .map { (code, list) ->
                        ExtensionLanguage(code, getLanguageDisplayName(code), list.size)
                    }
                    .sortedBy { it.name }

                _state.update {
                    it.copy(
                        availableExtensions = allExt,
                        availableLanguages  = langList,
                        isLoading           = false,
                        error               = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to load extensions repository")
                _state.update { it.copy(isLoading = false, error = context.getString(my.noveldokusha.strings.R.string.ext_failed_to_load, e.message)) }
            }
        }
    }

    private fun applyCache() {
        val cached = cachedAvailableExtensions ?: return
        _state.update { state ->
            state.copy(
                availableExtensions = cached.map { ext ->
                    val installedVer = getInstalledVersion(ext.id)
                    ext.copy(
                        isInstalled       = installedVer != null,
                        isEnabled         = isEnabled(ext.id),
                        version           = installedVer ?: ext.version,
                        isUpdateAvailable = isUpdateAvailable(ext.remoteVersion, installedVer)
                    )
                }
            )
        }
    }

    private suspend fun loadCachedExtensions() {
        // Чтение SharedPrefs и построение списка (десятки записей) — выносим с main-потока,
        // чтобы инициализация экрана расширений не задерживала первый кадр при холодном старте.
        val (extensions, langList) = withContext(Dispatchers.IO) {
            val cachedEntries = appPreferences.EXTENSIONS_AVAILABLE_CACHE.value
            if (cachedEntries.isEmpty()) return@withContext null

            val list = cachedEntries
                .filter { isSupportedExtensionContentType(it.contentType) }
                .map { cached ->
                ExtensionInfo(
                    id = cached.id,
                    name = cached.name,
                    description = cached.description,
                    author = cached.author,
                    version = cached.version,
                    remoteVersion = cached.remoteVersion,
                    codeUrl = cached.codeUrl,
                    iconUrl = cached.iconUrl,
                    language = cached.language,
                    isInstalled = getInstalledVersion(cached.id) != null,
                    isEnabled = isEnabled(cached.id),
                    isUpdateAvailable = isUpdateAvailable(cached.remoteVersion, getInstalledVersion(cached.id)),
                    contentType = cached.contentType
                )
            }
            val langs = list.groupBy { it.language }
                .map { (code, group) ->
                    ExtensionLanguage(code, getLanguageDisplayName(code), group.size)
                }
                .sortedBy { it.name }
            list to langs
        } ?: return

        _state.update {
            it.copy(
                availableExtensions = extensions,
                availableLanguages = langList
            )
        }
        Timber.d("Loaded ${extensions.size} extensions from cache")
        cachedAvailableExtensions = extensions
        lastFetchTime = System.currentTimeMillis()
    }

    private fun saveCachedExtensions(extensions: List<ExtensionInfo>) {
        val cached = extensions.map { ext ->
            ExtensionInfoCached(
                id = ext.id,
                name = ext.name,
                description = ext.description,
                author = ext.author,
                version = ext.version,
                remoteVersion = ext.remoteVersion,
                codeUrl = ext.codeUrl,
                iconUrl = ext.iconUrl,
                language = ext.language,
                contentType = ext.contentType
            )
        }
        appPreferences.EXTENSIONS_AVAILABLE_CACHE.value = cached
        Timber.d("Saved ${cached.size} extensions to cache")
    }

    // ── Установка ─────────────────────────────────────────────────────────────

    /**
     * Процесс установки:
     * 1. Скачать .lua файл на диск через LuaSourceLoader
     * 2. Сохранить запись в БД через ExtensionManager
     *    (codeUrl сохраняется в settings как JSON для последующей загрузки)
     * 3. Scraper перезагрузится реактивно через Flow установленных расширений
     */
    private fun installExtension(extensionId: String) {
        viewModelScope.launch {
            val extInfo = _state.value.availableExtensions.find { it.id == extensionId } ?: return@launch
            setInstalling(extensionId, true)
            try {
                // Шаг 1: Скачать .lua на диск
                val downloaded = luaSourceLoader.downloadAndCacheScript(extensionId, extInfo.codeUrl)
                if (!downloaded) {
                    _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.ext_failed_to_download, extInfo.name)) }
                    return@launch
                }

                // Шаг 2: Записать в БД с НОВОЙ версией
                extensionManager.installExtensionFromInfo(
                    id       = extensionId,
                    name     = extInfo.name,
                    version  = extInfo.remoteVersion, // Используем новую версию!
                    language = extInfo.language,
                    imageUrl = extInfo.iconUrl,
                    codeUrl  = extInfo.codeUrl
                )
                // Шаг 2б: Сохранить codeUrl и content_type в settings как JSON,
                // чтобы LuaSourceLoader знал откуда перескачать при следующем запуске
                val settingsJson = buildJsonObject {
                    put("codeUrl", extInfo.codeUrl)
                    put("content_type", extInfo.contentType)
                }.toString()
                extensionManager.updateExtensionSettings(extensionId, settingsJson)

                Timber.d("Installed extension: ${extInfo.name}")
                // Шаг 3: Scraper обновится реактивно через extensionRepository.getInstalledExtensionsFlow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to install ${extInfo.name}")
                _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.ext_failed_to_install, extInfo.name, e.message)) }
                // Если установка не удалась, удаляем скачанный файл
                luaSourceLoader.removeScript(extensionId)
            } finally {
                setInstalling(extensionId, false)
            }
        }
    }

    private fun updateAllExtensions() {
        viewModelScope.launch {
            val extensionsToUpdate = _state.value.availableExtensions.filter { it.isUpdateAvailable }
            extensionsToUpdate.forEach { ext ->
                installExtension(ext.id)
            }
        }
    }

    // ── Удаление ──────────────────────────────────────────────────────────────

    private fun uninstallExtension(extensionId: String) = uninstallExtensionById(extensionId)

    private fun uninstallExtensionById(extensionId: String) {
        viewModelScope.launch {
            try {
                extensionManager.uninstallExtension(extensionId)
                luaSourceLoader.removeScript(extensionId)
                // Scraper обновится реактивно
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to uninstall $extensionId")
                _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.ext_failed_to_uninstall)) }
            }
        }
    }

    // ── Локальный импорт / редактор Lua ──────────────────────────────────────

    private fun luaField(code: String, key: String, fallback: String = ""): String {
        val regex = Regex("""(?m)^\s*$key\s*=\s*["']([^"']+)["']""")
        return regex.find(code)?.groupValues?.getOrNull(1)?.trim().orEmpty().ifBlank { fallback }
    }

    private suspend fun settingsMap(extensionId: String): Map<String, Any>? {
        val raw = extensionManager.getExtensionSettings(extensionId) ?: return null
        if (raw.isBlank() || raw == "{}") return null
        return try {
            if (raw.startsWith("{")) {
                parseJsonObjectMap(raw)
            } else {
                // Миграция со старого YAML-формата на JSON
                val legacy = parseYamlMap(raw)
                if (legacy != null) {
                    extensionManager.updateExtensionSettings(extensionId, legacy.toJsonString())
                }
                legacy
            }
        } catch (e: Exception) {
            Timber.w(e, "Bad settings for $extensionId: $raw")
            null
        }
    }

    private suspend fun isLocalExtension(extensionId: String): Boolean =
        settingsMap(extensionId)?.get("sourceType")?.toString() == "local"

    private suspend fun getCodeUrl(extensionId: String): String? =
        settingsMap(extensionId)?.get("codeUrl")?.toString()

    /** Уникальный id локального скрипта: префикс + база + 5 случайных символов.
     *  Случайный суффикс гарантирует, что разные импорты не перезаписывают друг друга,
     *  а сгенерированный id один раз запекается в скрипт (см. [withLocalId]), поэтому
     *  повторный импорт того же файла (в т.ч. отредактированного) идемпотентен. */
    private fun localStorageId(baseId: String): String {
        val safe = baseId.replace(Regex("""[^A-Za-z0-9_]"""), "_")
            .takeIf { it.isNotBlank() } ?: "local_source"
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val rand = (1..5).map { alphabet.random() }.joinToString("")
        return "local_${safe}_$rand"
    }

    /** Подставляет в Lua-код поле id = [id]: заменяет существующее или дописывает в начало. */
    private fun withLocalId(code: String, id: String): String {
        val idRegex = Regex("""(?m)^\s*id\s*=\s*["'][^"']*["']""")
        return if (idRegex.containsMatchIn(code)) {
            idRegex.replace(code) { "id = \"$id\"" }
        } else {
            "id = \"$id\"\n$code"
        }
    }

    fun importLuaFromText(fileName: String, code: String) = viewModelScope.launch {
        localMutex.withLock {
            if (code.isBlank()) {
                _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.lua_empty_error)) }
                return@withLock
            }
            val validation = luaSourceLoader.validateScript(code, fileName)
            if (validation.isFailure) {
                _state.update { it.copy(error = formatLuaCompileError(validation.exceptionOrNull())) }
                return@withLock
            }

            val fallbackId = fileName.substringBeforeLast('.').ifBlank { "local_source" }
            val declaredId = luaField(code, "id").trim()
            val baseId = declaredId.ifBlank { fallbackId }
            // id уже в нашем формате (local_...) — переиспользуем как есть (идемпотентный реимпорт).
            // Иначе генерируем уникальный local_<base>_<rand> и запекаем его в скрипт.
            val storageId = if (declaredId.startsWith("local_")) declaredId
                            else localStorageId(baseId)
            val finalCode = if (declaredId.startsWith("local_")) code
                            else withLocalId(code, storageId)

            val name = luaField(finalCode, "name", baseId)
            val version = luaField(finalCode, "version", "1.0.0")
            val language = luaField(finalCode, "language", "en")
            val icon = luaField(finalCode, "icon")
            val contentType = luaField(finalCode, "content_type", "novel")
            if (!isSupportedExtensionContentType(contentType)) {
                _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.ext_only_novel_and_database_supported)) }
                return@withLock
            }

            if (extensionManager.isExtensionInstalled(storageId)) {
                // Идемпотентный реимпорт того же файла — обновляем скрипт без создания дубля.
                luaSourceLoader.saveScript(storageId, finalCode)
                val settingsJson = buildJsonObject {
                    put("sourceType", "local")
                    put("content_type", contentType)
                }.toString()
                extensionManager.updateExtensionSettings(storageId, settingsJson)
                luaSourceProvider.reload()
                return@withLock
            }

            // Защита от двух локальных копий с одинаковым именем.
            val nameClash = _state.value.extensions.find { it.name == name }
            if (nameClash != null && isLocalExtension(nameClash.id)) {
                _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.lua_duplicate_error, name)) }
                return@withLock
            }

            if (!luaSourceLoader.saveScript(storageId, finalCode)) {
                _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.lua_import_error)) }
                return@withLock
            }

            extensionManager.installExtensionFromInfo(
                id = storageId,
                name = name,
                version = version,
                language = language,
                imageUrl = icon.ifBlank { null },
                codeUrl = null
            )
            val localSettings = buildJsonObject {
                put("sourceType", "local")
                put("content_type", contentType)
            }.toString()
            extensionManager.updateExtensionSettings(storageId, localSettings)
            luaSourceProvider.reload()
        }
    }

    fun openLuaEditor(extensionId: String) = viewModelScope.launch {
        val ext = _state.value.extensions.find { it.id == extensionId } ?: return@launch
        val code = luaSourceLoader.readScript(extensionId)
        if (code == null) {
            _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.lua_not_editable)) }
            return@launch
        }
        _state.update {
            it.copy(
                showLuaEditor = true,
                luaEditorExtensionId = extensionId,
                luaEditorTitle = ext.name,
                luaEditorCode = code,
                luaEditorError = null
            )
        }
    }

    fun updateLuaEditorText(code: String) {
        _state.update { it.copy(luaEditorCode = code, luaEditorError = null) }
    }

    fun closeLuaEditor() {
        _state.update {
            it.copy(
                showLuaEditor = false,
                luaEditorExtensionId = null,
                luaEditorTitle = "",
                luaEditorCode = "",
                luaEditorError = null
            )
        }
    }

    fun saveLuaEditor() = viewModelScope.launch {
        val id = _state.value.luaEditorExtensionId ?: return@launch
        val code = _state.value.luaEditorCode
        val validation = luaSourceLoader.validateScript(code, "$id.lua")
        if (validation.isFailure) {
            _state.update { it.copy(luaEditorError = formatLuaCompileError(validation.exceptionOrNull())) }
            return@launch
        }
        val newContentType = luaField(code, "content_type", "novel")
        if (!isSupportedExtensionContentType(newContentType)) {
            _state.update { it.copy(luaEditorError = context.getString(my.noveldokusha.strings.R.string.ext_only_novel_and_database_supported)) }
            return@launch
        }
        if (!luaSourceLoader.saveScript(id, code)) {
            _state.update { it.copy(luaEditorError = context.getString(my.noveldokusha.strings.R.string.lua_save_error)) }
            return@launch
        }

        val newName = luaField(code, "name", _state.value.luaEditorTitle)
            .takeIf { it.isNotBlank() } ?: _state.value.luaEditorTitle
        val newVersion = luaField(code, "version", "1.0.0")
        val newLanguage = luaField(code, "language", "en")
        val newIcon = luaField(code, "icon")
        val existingSettings = settingsMap(id)
        val oldCodeUrl = existingSettings?.get("codeUrl")?.toString()
        val oldSourceType = existingSettings?.get("sourceType")?.toString()
        val oldBundledVersion = existingSettings?.get("bundledVersion")?.toString()

        extensionManager.installExtensionFromInfo(
            id = id,
            name = newName,
            version = newVersion,
            language = newLanguage,
            imageUrl = newIcon.ifBlank { null },
            codeUrl = oldCodeUrl
        )
        val settingsJson = buildJsonObject {
            if (!oldCodeUrl.isNullOrBlank()) put("codeUrl", oldCodeUrl)
            if (!oldSourceType.isNullOrBlank()) put("sourceType", oldSourceType)
            if (!oldBundledVersion.isNullOrBlank()) put("bundledVersion", oldBundledVersion)
            put("content_type", newContentType)
            put("userModified", true)
        }.toString()
        extensionManager.updateExtensionSettings(id, settingsJson)
        luaSourceProvider.reload()
        closeLuaEditor()
    }

    fun resetLuaExtension(extensionId: String) = viewModelScope.launch {
        localMutex.withLock {
            val codeUrl = getCodeUrl(extensionId)
            val isBundled = luaSourceLoader.hasBundledDatabase(extensionId)
            if (codeUrl.isNullOrBlank()) {
                if (isBundled) {
                    if (!luaSourceLoader.restoreBundledDatabase(extensionId)) {
                        _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.lua_restore_error)) }
                        return@withLock
                    }
                    val restoredSettings = buildJsonObject {
                        put("sourceType", "bundled")
                        put("content_type", "database")
                    }.toString()
                    extensionManager.updateExtensionSettings(extensionId, restoredSettings)
                    luaSourceProvider.reload()
                    return@withLock
                }
                luaSourceLoader.removeScript(extensionId)
                if (isLocalExtension(extensionId)) {
                    extensionManager.uninstallExtension(extensionId)
                }
                luaSourceProvider.reload()
                return@withLock
            }

            luaSourceLoader.removeScript(extensionId)
            if (!luaSourceLoader.downloadAndCacheScript(extensionId, codeUrl)) {
                if (isBundled && luaSourceLoader.restoreBundledDatabase(extensionId)) {
                    luaSourceProvider.reload()
                    return@withLock
                }
                _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.lua_restore_error)) }
                return@withLock
            }
            luaSourceProvider.reload()
        }
    }

    // ── Настройки перевода плагина ──────────────────────────────────────────

    /** Открывает диалог настроек перевода для установленного плагина. */
    private fun openTranslationSettings(extensionId: String) {
        _state.update { it.copy(translationSettingsExtensionId = extensionId) }
    }

    private fun closeTranslationSettings() {
        _state.update { it.copy(translationSettingsExtensionId = null) }
    }

    /** Модели языков для выбора пары перевода (из TranslationManager). */
    val translationModels: List<my.noveldokusha.text_translator.domain.TranslationModelState>
        get() = translationManager.models

    /** Глобальный режим перевода активен — настройки плагина не применяются. */
    val translationGlobalMode: Boolean
        get() = appPreferences.TRANSLATION_GLOBAL_MODE.value

    /** Глобальная пара по умолчанию (для fallback-превью, когда у плагина пусто). */
    val globalTranslationSource: String
        get() = appPreferences.GLOBAL_TRANSLATION_PREFERRED_SOURCE.value

    val globalTranslationTarget: String
        get() = appPreferences.GLOBAL_TRANSLATION_PREFERRED_TARGET.value

    // Чтение текущих значений плагина (пустые/дефолтные, если не заданы).
    fun translationEnabled(extensionId: String): Boolean =
        appPreferences.translationEnabledForPlugin(extensionId)

    fun translationPair(extensionId: String): my.noveldokusha.core.appPreferences.TranslationLangPair =
        appPreferences.translationPairForPlugin(extensionId)

    fun translationProvider(extensionId: String): String? =
        appPreferences.translationProviderForPlugin(extensionId)

    fun translationScope(extensionId: String): String =
        appPreferences.translationScopeForPlugin(extensionId)

    fun translationPrompt(extensionId: String): String? =
        appPreferences.translationPromptForPlugin(extensionId)

    // Запись: пишем в AppPreferences сразу (write+rebuild — диалог читает заново).
    fun setTranslationEnabled(extensionId: String, enabled: Boolean) {
        appPreferences.setTranslationEnabledForPlugin(extensionId, enabled)
    }

    fun setTranslationPair(extensionId: String, source: String, target: String) {
        appPreferences.setTranslationPairForPlugin(extensionId, source, target)
    }

    fun setTranslationProvider(extensionId: String, provider: String) {
        appPreferences.setTranslationProviderForPlugin(extensionId, provider)
    }

    fun setTranslationScope(extensionId: String, scope: String) {
        appPreferences.setTranslationScopeForPlugin(extensionId, scope)
    }

    fun setTranslationPrompt(extensionId: String, prompt: String) {
        appPreferences.setTranslationPromptForPlugin(extensionId, prompt)
    }

    // Hide translation toggles (per-plugin, only when scope==FULL)
    fun translationHideLibrary(extensionId: String): Boolean =
        appPreferences.TRANSLATION_PLUGIN_HIDE_LIBRARY.value[extensionId] == true

    fun translationHideHistory(extensionId: String): Boolean =
        appPreferences.TRANSLATION_PLUGIN_HIDE_HISTORY.value[extensionId] == true

    fun translationHideCatalog(extensionId: String): Boolean =
        appPreferences.TRANSLATION_PLUGIN_HIDE_CATALOG.value[extensionId] == true

    fun translationHideSearch(extensionId: String): Boolean =
        appPreferences.TRANSLATION_PLUGIN_HIDE_SEARCH.value[extensionId] == true

    fun setTranslationHideLibrary(extensionId: String, hide: Boolean) {
        appPreferences.setTranslationPluginHideMap(appPreferences.TRANSLATION_PLUGIN_HIDE_LIBRARY, extensionId, hide)
    }

    fun setTranslationHideHistory(extensionId: String, hide: Boolean) {
        appPreferences.setTranslationPluginHideMap(appPreferences.TRANSLATION_PLUGIN_HIDE_HISTORY, extensionId, hide)
    }

    fun setTranslationHideCatalog(extensionId: String, hide: Boolean) {
        appPreferences.setTranslationPluginHideMap(appPreferences.TRANSLATION_PLUGIN_HIDE_CATALOG, extensionId, hide)
    }

    fun setTranslationHideSearch(extensionId: String, hide: Boolean) {
        appPreferences.setTranslationPluginHideMap(appPreferences.TRANSLATION_PLUGIN_HIDE_SEARCH, extensionId, hide)
    }

    // Мост к избранным языкам и последним парам: делегируют напрямую в AppPreferences.
    fun favoriteLanguages(): List<String> = appPreferences.favoriteLanguages()
    fun toggleFavoriteLanguage(code: String) = appPreferences.toggleFavoriteLanguage(code)
    fun recentTranslationPairs() = appPreferences.recentTranslationPairs()
    fun recordRecentTranslationPair(source: String, target: String) = appPreferences.recordRecentTranslationPair(source, target)
    fun removeRecentTranslationPair(pair: my.noveldokusha.core.appPreferences.TranslationLangPair) =
        appPreferences.removeRecentTranslationPair(pair)

    // ── Вкл/выкл ─────────────────────────────────────────────────────────────

    private fun toggleExtension(extensionId: String, enabled: Boolean) {
        viewModelScope.launch {
            try {
                if (enabled) {
                    extensionManager.enableExtension(extensionId)
                } else {
                    extensionManager.disableExtension(extensionId)
                    luaSourceLoader.unloadSource(extensionId)
                }
                // Scraper обновится реактивно
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to toggle extension $extensionId")
                _state.update { it.copy(error = context.getString(my.noveldokusha.strings.R.string.ext_failed_to_toggle)) }
            }
        }
    }

    // ── Фильтры / репозиторий ────────────────────────────────────────────────

    private fun toggleLanguageFilter(code: String) {
        _state.update { state ->
            val updated = if (code in state.selectedLanguages) state.selectedLanguages - code
            else state.selectedLanguages + code
            state.copy(selectedLanguages = updated)
        }
        appPreferences.EXTENSIONS_LANGUAGES_FILTER.value = _state.value.selectedLanguages
    }

    private fun clearLanguageFilter(code: String?) {
        _state.update { it.copy(selectedLanguages = if (code == null) emptySet() else it.selectedLanguages - code) }
        appPreferences.EXTENSIONS_LANGUAGES_FILTER.value = _state.value.selectedLanguages
    }

    private fun refreshAll() = loadAllAvailableExtensions(forceRefresh = true)

    private fun updateRepositoryUrl(url: String) {
        viewModelScope.launch {
            appPreferences.EXTENSIONS_REPOSITORY_URL.value = url
            _state.update { it.copy(repositoryUrl = url, showRepositoryDialog = false) }
            refreshAll()
        }
    }

    // ── Вспомогательные ──────────────────────────────────────────────────────

    private fun parseRemoteExtensionEntry(
        src: Map<String, Any>,
        defaultLanguage: String,
        defaultContentType: String,
    ): ExtensionInfo? {
        val contentType = (src["content_type"] as? String).orEmpty().ifBlank { defaultContentType }
        if (!isSupportedExtensionContentType(contentType)) return null
        val id = src["id"] as? String ?: return null
        val codeUrl = src["url"] as? String ?: return null
        val installedVer = getInstalledVersion(id)
        val remoteVer = src["version"] as? String ?: "1.0.0"
        val language = (src["language"] as? String)?.takeIf { it.isNotBlank() } ?: defaultLanguage
        Timber.d("Processing extension: $id, installed: $installedVer, remote: $remoteVer")
        return ExtensionInfo(
            id                = id,
            name              = src["name"] as? String ?: "Unknown",
            description       = src["description"] as? String ?: "",
            author            = src["author"] as? String ?: "",
            version           = installedVer ?: remoteVer,
            remoteVersion     = remoteVer,
            codeUrl           = codeUrl,
            iconUrl           = (src["icon"] as? String).orEmpty(),
            language          = language,
            isInstalled       = installedVer != null,
            isEnabled         = isEnabled(id),
            isUpdateAvailable = isUpdateAvailable(remoteVer, installedVer),
            contentType       = contentType,
        )
    }

    private fun updateAvailableExtensionsStatus() {
        _state.update { state ->
            state.copy(
                availableExtensions = state.availableExtensions.map { ext ->
                    val installedVer = getInstalledVersion(ext.id)
                ext.copy(
                    isInstalled       = installedVer != null,
                    isEnabled         = isEnabled(ext.id),
                    version           = installedVer ?: ext.version,
                    isUpdateAvailable = isUpdateAvailable(ext.remoteVersion, installedVer)
                )
                }
            )
        }
    }

    private fun setInstalling(id: String, installing: Boolean) {
        _state.update { state ->
            state.copy(availableExtensions = state.availableExtensions.map {
                if (it.id == id) it.copy(isInstalling = installing) else it
            })
        }
    }

    private fun getInstalledVersion(id: String) =
        _state.value.extensions.find { it.id == id }?.version

    private fun isEnabled(id: String) =
        _state.value.extensions.find { it.id == id }?.enabled ?: false

    private fun isUpdateAvailable(available: String, installed: String?): Boolean {
        if (installed == null) return false
        return try {
            val a = available.split(".").map { it.toIntOrNull() ?: 0 }
            val b = installed.split(".").map { it.toIntOrNull() ?: 0 }
            for (i in 0 until maxOf(a.size, b.size)) {
                val av = a.getOrElse(i) { 0 }
                val bv = b.getOrElse(i) { 0 }
                if (av > bv) return true
                if (av < bv) return false
            }
            false
        } catch (e: Exception) { false }
    }

    private fun formatLuaCompileError(error: Throwable?): String {
        val prefix = context.getString(my.noveldokusha.strings.R.string.lua_compile_error)
        val raw = error?.message?.substringBefore("\nstack traceback:")
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?.take(3)
            ?.joinToString(" ")
        return if (!raw.isNullOrBlank()) "$prefix: $raw" else prefix
    }

}
