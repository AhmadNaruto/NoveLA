@file:Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")

package my.noveldokusha.scraper

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import my.noveldokusha.core.AppCacheConfig
import my.noveldokusha.core.ExtensionManager
import my.noveldokusha.core.isDatabaseContentType
import my.noveldokusha.core.isNovelContentType
import my.noveldokusha.core.isSupportedExtensionContentType
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.postRequest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl.Companion.toHttpUrl
import com.github.anaruto.lua.*
import androidx.core.os.ConfigurationCompat
import timber.log.Timber
import my.noveldokusha.core.atomicWrite
import my.noveldokusha.core.utils.parseJsonObjectMap
import my.noveldokusha.core.utils.parseYamlMap
import my.noveldokusha.core.utils.toJsonString
import java.io.File
import java.net.URI
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import android.util.LruCache
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import my.noveldokusha.network.LuaSsrfTag
import my.noveldokusha.network.SsrfGuard
import my.noveldokusha.network.getRequest
import my.noveldokusha.network.interceptors.LuaCfOptionsRegistry
import my.noveldokusha.network.interceptors.PluginUARegistry


// =============================================================================
// LuaEngine
// =============================================================================

@Singleton
class LuaEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val networkClient: NetworkClient
) {
    private val luaPrefs by lazy { context.getSharedPreferences("lua_preferences", Context.MODE_PRIVATE) }
    val currentSourceId = ThreadLocal<String?>()

    // Catalog freshness: while getCatalogList/getCatalogFiltered runs, http_get/http_post/
    // http_get_batch skip the memory TTL cache and send Cache-Control: no-cache, which forces
    // OkHttp to bypass its disk cache (CacheStrategy checks request.noCache()).
    // Same ThreadLocal mechanics as currentSourceId: set and read on the lua execution thread.
    private val forceNetworkFlag = ThreadLocal.withInitial { false }

    /**
     * Runs [block] with fresh-network mode on: Lua http_* calls inside skip the memory
     * TTL cache and add `Cache-Control: no-cache` to the request. Set/restore happens on
     * the caller thread — the same thread where lua executes (see withSourceContext in
     * LuaSourceAdapter); ThreadLocal does not survive dispatcher switches.
     */
    fun <T> withForceNetwork(block: () -> T): T {
        forceNetworkFlag.set(true)
        try { return block() } finally { forceNetworkFlag.set(false) }
    }

    private val pendingShowError = ThreadLocal<Triple<String, String, String?>?>()

    fun getPendingShowError(): Triple<String, String, String?>? = pendingShowError.get()

    fun resetShowError() { pendingShowError.set(null) }

    internal fun setPendingShowError(title: String, message: String, authUrl: String? = null) {
        pendingShowError.set(Triple(title, message, authUrl))
    }

    // TTL-кэш ответов http_get: геттеры метаданных одной страницы книги делят один сетевой запрос.
    // Ключ = url|charset|sourceId. Кэшируется ТОЛЬКО успешный ответ (2xx): не кешируем
    // 4xx/5xx и CF-челленджи — иначе просроченная/ложно-негативная 403 отдаётся из кеша
    // повторным http_get вместо реального ретрая, и cookie cf_clearance никогда не дойдёт
    // до сети через CloudFareVerificationInterceptor.
    // На hit responseTable пересоздаётся из примитивов — общая LuaTable наружу не отдаётся.
    private val httpGetCache = ConcurrentHashMap<String, HttpGetCacheEntry>()

    // Тестовый seam: 2 секунд покрывают все геттеры одной страницы, не задерживая повторные заходы.
    internal var httpGetCacheTtlMs: Long = AppCacheConfig.LUA_HTTP_GET_CACHE_TTL_MS

    private data class HttpGetCacheEntry(
        val body: String,
        val success: Boolean,
        val code: Int,
        val headers: Map<String, List<String>>,
        val storedAt: Long
    )

    /**
     * Ленивая эвикция без фоновых потоков: на каждом put чистим просроченные записи,
     * затем сбрасываем весь кэш при превышении лимита записей или суммарной длины тел.
     */
    private fun putHttpGetCache(key: String, entry: HttpGetCacheEntry) {
        val now = System.currentTimeMillis()
        httpGetCache.entries.removeAll { now - it.value.storedAt >= httpGetCacheTtlMs }
        httpGetCache[key] = entry
        if (httpGetCache.size > AppCacheConfig.LUA_HTTP_GET_CACHE_MAX_ENTRIES ||
            httpGetCache.values.sumOf { it.body.length } > AppCacheConfig.LUA_HTTP_GET_CACHE_MAX_BODY_BYTES
        ) {
            httpGetCache.clear()
        }
    }

    /**
     * Каталог кэша скомпилированного байткода. Загрузка .lbc вместо текстовой
     * компиляции — главный выигрыш холодного старта: ~1.5-2с на все плагины
     * превращаются в чтение десятков КБ с диска.
     */
    private val bytecodeDir: File
        get() = File(context.filesDir, LUA_BYTECODE_DIR)

    // .lbc-файлы, задействованные в текущем цикле загрузки. Используется
    // pruneBytecodeCache() для удаления сирот — старых версий скриптов, чьи хэши
    // больше не актуальны. Потокобезопасность: loadScriptChunk вызывается с
    // ограниченного пула (Dispatchers.IO.limitedParallelism(4)).
    private val usedBytecodeCache = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    internal data class LoadedLuaScript(
        val globals: Globals,
        val script: LuaValue,
    )

    private fun createSandboxGlobals(): Globals = createLuaSandboxGlobals()

    private fun wrapScriptResult(globals: Globals, result: LuaValue): LuaValue {
        // Если скрипт вернул таблицу (return { ... }) — используем её и привязываем __index к живому _G,
        // иначе — функции объявлены как глобальные (function name() ... end)
        if (!result.istable()) return globals
        val t = result.checktable()
        globals.attachGlobalIndexMetatable(t)
        return t
    }

    internal suspend fun loadScriptWithGlobals(
        luaCode: String,
        chunkName: String = SCRIPT_CHUNK_NAME,
    ): LoadedLuaScript = withContext(Dispatchers.IO) {
        val globals = createSandboxGlobals()
        val resolvedChunk = normalizeChunkName(chunkName)
        try {
            registerApi(globals)
            val result = withTimeout(10_000) { loadScriptChunk(globals, luaCode, resolvedChunk).call() }
            LoadedLuaScript(globals, wrapScriptResult(globals, result))
        } catch (t: Throwable) {
            runCatching { globals.close() }
            throw t
        }
    }

    suspend fun loadScript(luaCode: String): LuaValue =
        loadScriptWithGlobals(luaCode, SCRIPT_CHUNK_NAME).script

    /** Compiles and runs [luaCode] to verify syntax/init, closing its temporary VM immediately. */
    internal suspend fun validateChunk(luaCode: String, fileName: String) {
        val loaded = loadScriptWithGlobals(luaCode, fileName)
        runCatching { loaded.globals.close() }
    }

    /**
     * Возвращает chunk-функцию скрипта, предпочитая скомпилированный байткод с диска.
     * Ключ кэша = sha256(chunkName + исходник) + тег версии Lua, поэтому изменение скрипта,
     * имени чанка или апгрейд движка автоматически инвалидируют кэш.
     */
    private fun loadScriptChunk(
        globals: Globals,
        luaCode: String,
        chunkName: String = SCRIPT_CHUNK_NAME,
    ): LuaValue {
        val resolvedChunk = normalizeChunkName(chunkName)
        val cacheFile = bytecodeCacheFile(luaCode, resolvedChunk)
        if (cacheFile.exists()) {
            try {
                val bytes = cacheFile.readBytes()
                usedBytecodeCache.add(cacheFile.name)
                return loadLuaBytecodeChunk(globals, bytes, resolvedChunk)
            } catch (e: Exception) {
                Timber.w(e, "Corrupt Lua bytecode cache, recompiling: ${cacheFile.name}")
                cacheFile.delete()
            }
        }
        val chunk = globals.load(luaCode, resolvedChunk)
        try {
            val bytes = globals.dump(chunk)
            cacheFile.parentFile?.mkdirs()
            atomicWrite(cacheFile, bytes)
            usedBytecodeCache.add(cacheFile.name)
        } catch (e: Exception) {
            Timber.w(e, "Failed to save Lua bytecode cache: ${cacheFile.name}")
        }
        return chunk
    }

    private fun bytecodeCacheFile(luaCode: String, chunkName: String): File {
        val hash = sha256Hex("$chunkName\n$luaCode".toByteArray(Charsets.UTF_8))
        return File(bytecodeDir, "$hash-$LUAC_TAG.lbc")
    }

    /**
     * Удаляет .lbc-файлы, не задействованные в последней загрузке (старые версии
     * скриптов). Вызывается после полного loadAllSources, когда usedBytecodeCache
     * содержит только актуальные хэши.
     */
    fun pruneBytecodeCache() {
        bytecodeDir.listFiles()?.forEach { file ->
            if (file.extension == "lbc" && !usedBytecodeCache.contains(file.name)) {
                Timber.d("Pruning orphan Lua bytecode: ${file.name}")
                file.delete()
            }
        }
    }

    /**
     * Начинает новый цикл байткод-кэша: обнуляет usedBytecodeCache, чтобы
     * pruneBytecodeCache() после загрузки удалял .lbc расширений, которые были
     * удалены/переименованы в рамках текущей сессии, а не только после рестарта.
     * Вызывается до loadInstalledSources: в этот момент ни один loadScriptChunk
     * ещё не регистрировал файлы нового цикла.
     */
    fun beginBytecodeCacheCycle() {
        usedBytecodeCache.clear()
    }

    fun clearBytecodeCache() {
        usedBytecodeCache.clear()
        bytecodeDir.deleteRecursively()
    }

    suspend fun loadFromScript(scriptContent: String, iconUrl: String? = null): SourceInterface.Catalog {
        val loaded = loadScriptWithGlobals(scriptContent, SCRIPT_CHUNK_NAME)
        return try {
            createLuaSourceAdapter(context, loaded.script, this, iconUrl, null)
        } catch (t: Throwable) {
            runCatching { loaded.globals.close() }
            throw t
        }
    }

    suspend fun loadFromScriptWithFileName(scriptContent: String, fileName: String, iconUrl: String? = null): SourceInterface.Catalog {
        val loaded = loadScriptWithGlobals(scriptContent, fileName)
        return try {
            createLuaSourceAdapter(context, loaded.script, this, iconUrl, fileName)
        } catch (t: Throwable) {
            runCatching { loaded.globals.close() }
            throw t
        }
    }

    private fun registerApi(g: Globals) {
        // HTTP
        g.set("http_get",               HttpGetFunction(g)              as LuaValue)
        g.set("http_post",              HttpPostFunction(g)             as LuaValue)
        g.set("http_get_batch",         HttpGetBatchFunction(g)         as LuaValue)
        // Cookies & Prefs
        g.set("get_cookies",            GetCookiesFunction()           as LuaValue)
        g.set("set_cookies",            SetCookiesFunction()           as LuaValue)
        g.set("get_preference",         GetPreferenceFunction()        as LuaValue)
        g.set("set_preference",         SetPreferenceFunction()        as LuaValue)
        g.set("get_localStorage",       GetLocalStorageFunction()      as LuaValue)
        // URL & Unicode helpers that require JVM Charset / Normalizer tables on native engine
        g.set("url_resolve",            UrlResolveFunction()           as LuaValue)
        g.set("url_encode_charset",     UrlEncodeCharsetFunction()     as LuaValue)
        g.set("string_normalize",       StringNormalizeFunction()      as LuaValue)
        g.set("string_clean",           StringCleanFunction()          as LuaValue)
        // Modules & v2 crypto/unpack APIs (native C json, regex, html, detect_pagination, util preloaded by linit.c)
        g.set("require_lib",            RequireLibFunction(g)          as LuaValue)
        registerLuaCryptoAndUnpackApis(g)
        // Misc
        g.set("sleep",                  SleepFunction()                as LuaValue)
        g.set("log_info",               LogInfoFunction()              as LuaValue)
        g.set("log_error",              LogErrorFunction()             as LuaValue)
        g.set("os_time",                OsTimeFunction()               as LuaValue)
        // Plugin error signaling
        g.set("show_error", object : ThreeArgFunction() {
            override fun call(titleArg: LuaValue, messageArg: LuaValue, authArg: LuaValue): LuaValue {
                val title = titleArg.toString()
                val message = messageArg.toString()
                val authUrl = authArg.optjstring(null)
                pendingShowError.set(Triple(title, message, authUrl))
                Timber.d("Lua show_error: title=%s message=%s authUrl=%s", title, message, authUrl)
                return LuaValue.NIL
            }
        })
    }


    // ── HTTP ──────────────────────────────────────────────────────────────────

    /** Parameters of a single GET request — shared input of http_get and http_get_batch. */
    private data class HttpGetParams(
        val url: String,
        /** Config headers, merged over defaultHeaders(url). */
        val pluginHeaders: Map<String, String>,
        val charset: String,
        val binary: Boolean,
        val followRedirects: Boolean,
        /** "GET" or "HEAD", already normalized by checkHttpMethod. */
        val method: String,
        /** Explicit request budget in ms; null — plain client path. */
        val timeoutMs: Long?,
        /** Prefix of Timber messages: "http_get" or "http_get_batch". */
        val logTag: String,
    )

    /** GET or HEAD only; anything else is a plugin bug and must fail before any network call. */
    private fun checkHttpMethod(fnName: String, rawMethod: String): String {
        val method = rawMethod.uppercase(Locale.ROOT)
        if (method != "GET" && method != "HEAD") {
            throw IllegalArgumentException("$fnName: unsupported method \"$rawMethod\", allowed: GET, HEAD")
        }
        return method
    }

    /** Thread-safe raw HTTP payload materialized as Lua tables on the calling Lua thread. */
    private class RawHttpResponse(
        val success: Boolean,
        val code: Int,
        val body: String? = null,
        val binaryBody: ByteArray? = null,
        val headers: Map<String, List<String>> = emptyMap(),
        val requestUrl: String? = null,
    ) {
        companion object {
            fun error(e: Exception) = RawHttpResponse(
                success = false,
                code = -1,
                body = e.message ?: "Unknown error",
            )

            fun ssrfError(url: String) = RawHttpResponse(
                success = false,
                code = -1,
                body = "SSRF blocked: private/loopback address not allowed ($url)",
            )
        }
    }

    /**
     * Shared executor behind http_get and http_get_batch: header merge (defaultHeaders +
     * config headers), SSRF gate, `source:$sourceId` tag, force-network Cache-Control,
     * method/HEAD (empty body, cache never written), timeout → callWithTimeout, TTL cache
     * read/write with the same rules, body decoded by charset (binary stays bytes).
     * Returns raw payload so parallel IO batches never mutate Lua state across threads.
     */
    private suspend fun executeHttpGet(params: HttpGetParams, sourceId: String?, forceNetwork: Boolean): RawHttpResponse {
        val isHead  = params.method == "HEAD"
        val headers = defaultHeaders(params.url) + params.pluginHeaders
        // Бинарь и forceNetwork кэш пропускают — флаги в AppCacheConfig.
        // Бинарь обычно большой и одноразовый; forceNetwork (каталог) обязан
        // быть свежим. Правила читаются отдельно от самого if.
        // HEAD кэш пропускает всегда: тело у него пустое, и запись под тем же
        // ключом отравила бы последующий GET внутри TTL.
        val cacheReadable = !isHead &&
            (!params.binary || AppCacheConfig.LUA_CACHE_BINARY) &&
            (!forceNetwork || !AppCacheConfig.LUA_FORCE_NETWORK_BYPASS)
        val cacheKey = "${params.url}|${params.charset}|${sourceId ?: "default"}|${headers.toString().hashCode()}"
        if (cacheReadable) {
            httpGetCache[cacheKey]?.let { entry ->
                if (System.currentTimeMillis() - entry.storedAt < httpGetCacheTtlMs) {
                    Timber.d("${params.logTag} cache hit: ${params.url}")
                    return RawHttpResponse(
                        success = entry.success,
                        code = entry.code,
                        body = entry.body,
                        headers = entry.headers,
                        requestUrl = params.url,
                    )
                }
            }
        }
        if (!isSsrfSafe(params.url)) return RawHttpResponse.ssrfError(params.url)
        return withContext(Dispatchers.IO) {
            val builder = getRequest(params.url)
            builder.tag(LuaSsrfTag::class.java, LuaSsrfTag)
            headers.forEach { (k, v) -> builder.header(k, v) }
            // head() меняет только метод/тело запроса, заголовки те же.
            // no-cache обязателен для пробы живости: без него OkHttp может
            // ответить свежим закэшированным 200 и не проверить ссылку.
            if (isHead) {
                builder.head()
                builder.header("Cache-Control", "no-cache")
            }
            // Applied after plugin headers: catalog freshness overrides any
            // Cache-Control set by the plugin (getRequest default: max-age=600).
            if (forceNetwork) builder.header("Cache-Control", "no-cache")
            sourceId?.let { sid -> if (sid.isNotBlank()) builder.tag(String::class.java, "source:$sid") }
            // timeoutMs задан → запрос с бюджетом (одна попытка, без ретраев);
            // иначе — обычный путь клиента, как и раньше.
            val response = if (params.timeoutMs != null) {
                networkClient.callWithTimeout(builder, params.timeoutMs, followRedirects = params.followRedirects)
            } else {
                networkClient.call(builder, followRedirects = params.followRedirects)
            }
            response.use { r ->
                val finalUrl = r.request.url.toString()
                val initialHost = try { URI(params.url).host } catch (_: Exception) { null }
                if (r.request.url.host != initialHost && !isSsrfSafe(finalUrl)) {
                    return@withContext RawHttpResponse.ssrfError(finalUrl)
                }
                // OkHttp и так не отдаёт тело у HEAD, но читать его не нужно
                // и здесь: проба живости возвращает пустой body по определению.
                val bytes = if (isHead) ByteArray(0) else r.body.bytes()
                if (params.binary) {
                    RawHttpResponse(
                        success = r.code in 200..299,
                        code = r.code,
                        binaryBody = bytes,
                        headers = r.headers.toMultimap(),
                        requestUrl = params.url,
                    )
                } else {
                    val body = String(bytes, java.nio.charset.Charset.forName(params.charset))
                    if (!isHead && AppCacheConfig.isCacheableStatus(r.code)) {
                        putHttpGetCache(cacheKey, HttpGetCacheEntry(body, true, r.code, r.headers.toMultimap(), System.currentTimeMillis()))
                    }
                    RawHttpResponse(
                        success = r.isSuccessful,
                        code = r.code,
                        body = body,
                        headers = r.headers.toMultimap(),
                        requestUrl = params.url,
                    )
                }
            }
        }
    }

    /**
     * http_get(url [, config])
     * config = { headers = {}, charset = "UTF-8", binary = false, followRedirects = true,
     *            timeout = 0, method = "GET" }
     * returns { success, body, code, headers } with `:toHtml([baseUrl])` / `:to_html([baseUrl])`.
     */
    private inner class HttpGetFunction(private val globals: Globals) : TwoArgFunction() {
        override fun call(a1: LuaValue, a2: LuaValue): LuaValue {
            val url           = a1.checkjstring()
            val config        = if (a2.istable()) a2.checktable() else LuaTable()
            val pluginHeaders = convertHeaders(config.get("headers").opttable(LuaTable()))
            val charset       = config.get("charset").optjstring("UTF-8")
            val binary        = config.get("binary").optboolean(false)
            val followRedirects = config.get("followRedirects").optboolean(true)
            val method        = checkHttpMethod("http_get", config.get("method").optjstring("GET"))
            val timeoutMs     = config.get("timeout").optlong(0L).takeIf { it > 0 }
            // sourceId читается на вызывающем потоке: ThreadLocal не переживает переключение диспетчера.
            val sourceId      = currentSourceId.get()
            // Force-network flag is captured here for the same reason, before withContext(IO).
            val forceNetwork  = forceNetworkFlag.get() == true
            val params = HttpGetParams(
                url = url,
                pluginHeaders = pluginHeaders,
                charset = charset,
                binary = binary,
                followRedirects = followRedirects,
                method = method,
                timeoutMs = timeoutMs,
                logTag = "http_get",
            )
            val raw = runBlocking {
                try {
                    executeHttpGet(params, sourceId, forceNetwork)
                } catch (e: CancellationException) {
                    Timber.e(e, "http_get cancelled: $url")
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "http_get failed: $url")
                    RawHttpResponse.error(e)
                }
            }
            return buildResponseTable(globals, raw)
        }
    }

    /**
     * http_post(url, body [, config])
     * config = { headers = {}, charset = "UTF-8" }
     * returns { success, body, code, headers } with `:toHtml([baseUrl])` / `:to_html([baseUrl])`.
     */
    private inner class HttpPostFunction(private val globals: Globals) : ThreeArgFunction() {
        override fun call(a1: LuaValue, a2: LuaValue, a3: LuaValue): LuaValue {
            val url           = a1.checkjstring()
            if (!isSsrfSafe(url)) return buildResponseTable(globals, RawHttpResponse.ssrfError(url))
            val bodyStr       = a2.checkjstring()
            val config        = if (a3.istable()) a3.checktable() else LuaTable()
            val pluginHeaders = convertHeaders(config.get("headers").opttable(LuaTable()))
            val charset       = config.get("charset").optjstring("UTF-8")
            val headers       = defaultHeaders(url) + pluginHeaders
            val sourceId      = currentSourceId.get()
            // Force-network flag is captured here for the same reason, before withContext(IO).
            val forceNetwork  = forceNetworkFlag.get() == true
            val raw = runBlocking {
                try {
                    withContext(Dispatchers.IO) {
                        val mediaType = (headers["Content-Type"] ?: detectContentType(bodyStr)).toMediaType()
                        val body = bodyStr.toRequestBody(mediaType)
                        val builder = postRequest(url, body = body, headers = headers.toHeaders())
                        builder.tag(LuaSsrfTag::class.java, LuaSsrfTag)
                        if (forceNetwork) builder.header("Cache-Control", "no-cache")
                        sourceId?.let { sid -> if (sid.isNotBlank()) builder.tag(String::class.java, "source:$sid") }
                        networkClient.call(builder).use { r ->
                            val finalUrl = r.request.url.toString()
                            val initialHost = try { URI(url).host } catch (_: Exception) { null }
                            if (r.request.url.host != initialHost && !isSsrfSafe(finalUrl)) {
                                return@withContext RawHttpResponse.ssrfError(finalUrl)
                            }
                            val bytes = r.body.bytes()
                            val s     = String(bytes, java.nio.charset.Charset.forName(charset))
                            RawHttpResponse(
                                success = r.isSuccessful,
                                code = r.code,
                                body = s,
                                headers = r.headers.toMultimap(),
                                requestUrl = url,
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    Timber.e(e, "http_post cancelled: $url")
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "http_post failed: $url")
                    RawHttpResponse.error(e)
                }
            }
            return buildResponseTable(globals, raw)
        }
    }

    /** Materializes [raw] as a Lua response table with headers and `:toHtml()`/`:to_html()` via a single JNI call. */
    private fun buildResponseTable(globals: Globals, raw: RawHttpResponse): LuaTable =
        globals.buildResponseTable(
            success = raw.success,
            code = raw.code,
            bodyText = if (raw.binaryBody == null) (raw.body ?: "") else null,
            bodyBytes = raw.binaryBody,
            requestUrl = raw.requestUrl,
            headers = raw.headers,
        )

    // ── Дефолтные заголовки для Lua HTTP-функций ─────────────────────────────

    /**
     * Referer = scheme://host/ — минимальный Referer который не раскрывает путь
     * но достаточен для обхода anti-scraping проверок большинства сайтов.
     */
    private fun refererFromUrl(url: String): String = try {
        val uri = URI(url)
        "${uri.scheme}://${uri.host}/"
    } catch (_: Exception) { url }

    /**
     * Accept-Language из системных локалей устройства.
     * Пример: "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7"
     */
    private fun systemAcceptLanguage(): String {
        val locales = ConfigurationCompat.getLocales(context.resources.configuration)
        return buildString {
            for (i in 0 until locales.size()) {
                val locale = locales.get(i) ?: continue
                if (isNotEmpty()) append(',')
                append(locale.toLanguageTag())
                if (i > 0) {
                    val q = maxOf(0.1, 1.0 - i * 0.1)
                    append(";q=%.1f".format(q))
                }
            }
        }.ifEmpty { Locale.getDefault().toLanguageTag() }
    }

    /**
     * Дефолтные заголовки для всех Lua HTTP-запросов.
     * Плагин переопределяет нужные через свой config.headers — остальные берутся отсюда.
     */
    private fun defaultHeaders(url: String): Map<String, String> = mapOf(
        "Accept-Language" to systemAcceptLanguage(),
        "Referer"         to refererFromUrl(url),
    )

    /**
     * Блокирует SSRF: запрещает обращаться к loopback / приватным / link-local / CGNAT / ULA
     * адресам и не-HTTP(S) схемам. Делегирует проверку в общий SsrfGuard.
     */
    private fun isSsrfSafe(url: String): Boolean = SsrfGuard.isSafeUrl(url)

    /** SSRF errors carry the same payload shape as network errors. */

    /**
     * Определяет Content-Type по телу запроса если плагин его не указал.
     * JSON-тело (начинается с { или [) → application/json
     * Иначе → application/x-www-form-urlencoded
     */
    private fun detectContentType(body: String): String =
        if (body.trimStart().firstOrNull() in listOf('{', '[')) "application/json"
        else "application/x-www-form-urlencoded"

    private fun convertHeaders(table: LuaTable): Map<String, String> {
        val map = mutableMapOf<String, String>()
        table.keys().forEach { map[it.tojstring()] = table.get(it).tojstring() }
        return map
    }

    /**
     * http_get_batch(items [, config]) → array of { success, body, code, headers },
     * same length and order as items.
     *
     * items: array where each element is a URL string, or a table
     * { url = "...", headers = {}, charset = "UTF-8", binary = false,
     *   followRedirects = true, timeout = 0, method = "GET" }.
     *
     * config holds the batch-wide defaults { headers, binary, charset, timeout,
     * followRedirects, method }; per-URL keys override them one by one, and per-URL
     * headers are merged OVER the global ones (so a fixed Referer for the whole batch
     * can still be replaced per hoster). defaultHeaders(url) always comes first.
     *
     * Requests run in parallel (Dispatchers.IO), every element keeps http_get semantics:
     * same TTL cache rules (HEAD/binary/forceNetwork bypass it), method = "HEAD" returns an
     * empty body and writes no cache, timeout goes to callWithTimeout, followRedirects to
     * the second call() argument.
     *
     * success is honest: text → r.isSuccessful, binary → code in 200..299. A failure of one
     * URL (network error, expired timeout, SSRF block) yields { success = false, code = -1,
     * body = message, headers = {} } for that element only — the rest of the batch still
     * succeeds.
     *
     * Malformed items (non-string/non-table element, missing url, unsupported method) throw
     * IllegalArgumentException before any request is sent.
     */
    private inner class HttpGetBatchFunction(private val globals: Globals) : TwoArgFunction() {
        override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
            val itemsTable = arg1.checktable()
            val config = arg2.opttable(LuaTable())
            // Batch-wide defaults: every per-URL key below overrides its own one.
            val globalHeaders = convertHeaders(config.get("headers").opttable(LuaTable()))
            val globalBinary = config.get("binary").optboolean(false)
            val globalCharset = config.get("charset").optjstring("UTF-8")
            val globalTimeoutMs = config.get("timeout").optlong(0L).takeIf { it > 0 }
            val globalFollowRedirects = config.get("followRedirects").optboolean(true)
            val globalMethod = checkHttpMethod("http_get_batch", config.get("method").optjstring("GET"))

            // Validation runs up-front: a broken item fails loudly instead of being skipped.
            val items = (1..itemsTable.length()).map { index ->
                parseBatchItem(
                    value = itemsTable.get(index),
                    index = index,
                    globalHeaders = globalHeaders,
                    globalBinary = globalBinary,
                    globalCharset = globalCharset,
                    globalTimeoutMs = globalTimeoutMs,
                    globalFollowRedirects = globalFollowRedirects,
                    globalMethod = globalMethod,
                )
            }

            val sourceId = currentSourceId.get()
            // Force-network flag: captured before async(Dispatchers.IO) hops threads.
            val forceNetwork = forceNetworkFlag.get() == true

            val results = runBlocking {
                items.map { params ->
                    async(Dispatchers.IO) {
                        try {
                            executeHttpGet(params, sourceId, forceNetwork)
                        } catch (e: TimeoutCancellationException) {
                            // TCE extends CancellationException but means THIS slot's own budget
                            // expired (NetworkClient.call caps its retry loop in withTimeout), not
                            // an external cancel. It must be caught BEFORE CancellationException:
                            // rethrowing it escapes async → awaitAll → runBlocking and kills the
                            // whole batch instead of just this slot (see KDoc above).
                            Timber.e(e, "http_get_batch timeout: ${params.url}")
                            RawHttpResponse.error(e)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // One dead URL must not sink the batch: error table for this slot only.
                            Timber.e(e, "http_get_batch failed: ${params.url}")
                            RawHttpResponse.error(e)
                        }
                    }
                }.awaitAll()
            }
            return LuaTable().also { out ->
                results.forEachIndexed { i, raw ->
                    out.set(i + 1, buildResponseTable(globals, raw))
                }
            }
        }

        /** A plain URL string, or a table overriding the batch-wide defaults. */
        private fun parseBatchItem(
            value: LuaValue,
            index: Int,
            globalHeaders: Map<String, String>,
            globalBinary: Boolean,
            globalCharset: String,
            globalTimeoutMs: Long?,
            globalFollowRedirects: Boolean,
            globalMethod: String,
        ): HttpGetParams {
            // type() (not isstring()): LuaJ reports LuaNumber.isstring() == true,
            // and a bare number must be rejected as an item, not coerced to a URL.
            if (value.type() == LuaValue.TSTRING) {
                return HttpGetParams(
                    url = value.checkjstring(),
                    pluginHeaders = globalHeaders,
                    charset = globalCharset,
                    binary = globalBinary,
                    followRedirects = globalFollowRedirects,
                    method = globalMethod,
                    timeoutMs = globalTimeoutMs,
                    logTag = "http_get_batch",
                )
            }
            if (!value.istable()) {
                throw IllegalArgumentException(
                    "http_get_batch: item #$index must be a string URL or a table with \"url\", " +
                        "got ${value.typename()}"
                )
            }
            val table = value.checktable()
            val url = table.get("url").optjstring(null) ?: throw IllegalArgumentException(
                "http_get_batch: item #$index is missing the required \"url\" field"
            )
            return HttpGetParams(
                url = url,
                pluginHeaders = globalHeaders + convertHeaders(table.get("headers").opttable(LuaTable())),
                charset = table.get("charset").optjstring(globalCharset),
                binary = table.get("binary").optboolean(globalBinary),
                followRedirects = table.get("followRedirects").optboolean(globalFollowRedirects),
                method = checkHttpMethod("http_get_batch", table.get("method").optjstring(globalMethod)),
                timeoutMs = if (table.get("timeout").isnil()) globalTimeoutMs
                            else table.get("timeout").optlong(0L).takeIf { it > 0 },
                logTag = "http_get_batch",
            )
        }

    }

    // ── Preferences ───────────────────────────────────────────────────────────

    private inner class GetPreferenceFunction : OneArgFunction() {
        override fun call(arg: LuaValue): LuaValue {
            return LuaValue.valueOf(luaPrefs.getString(arg.checkjstring(), "") ?: "")
        }
    }

    private inner class SetPreferenceFunction : TwoArgFunction() {
        override fun call(a1: LuaValue, a2: LuaValue): LuaValue {
            luaPrefs.edit().putString(a1.checkjstring(), a2.tojstring()).apply()
            return LuaValue.NIL
        }
    }

    // ── Cookies ───────────────────────────────────────────────────────────────

    private inner class GetCookiesFunction : OneArgFunction() {
        override fun call(arg: LuaValue): LuaValue {
            val httpUrl = arg.checkjstring().toHttpUrl()
            return LuaTable().also { t ->
                networkClient.cookieJar.loadForRequest(httpUrl)
                    .forEach { c -> t.set(c.name, c.value) }
            }
        }
    }

    private inner class SetCookiesFunction : TwoArgFunction() {
        override fun call(a1: LuaValue, a2: LuaValue): LuaValue {
            val httpUrl      = a1.checkjstring().toHttpUrl()
            val cookiesTable = a2.checktable()
            val cookies = cookiesTable.keys().map { key ->
                okhttp3.Cookie.Builder()
                    .domain(httpUrl.host)
                    .name(key.tojstring())
                    .value(cookiesTable.get(key).tojstring())
                    .build()
            }
            networkClient.cookieJar.saveFromResponse(httpUrl, cookies)
            return LuaValue.NIL
        }
    }

    private inner class GetLocalStorageFunction : TwoArgFunction() {
        override fun call(a1: LuaValue, a2: LuaValue): LuaValue {
            val host = a1.checkjstring().let { url ->
                try { java.net.URI(url).host ?: url } catch (_: Exception) { url }
            }
            val key = a2.checkjstring()
            val prefs = context.getSharedPreferences("lua_localStorage", Context.MODE_PRIVATE)
            val json = prefs.getString(host, null) ?: return LuaValue.NIL
            return try {
                val map = parseJsonObjectMap(json) ?: return LuaValue.NIL
                val value = map[key] as? String ?: return LuaValue.NIL
                LuaValue.valueOf(value)
            } catch (_: Exception) { LuaValue.NIL }
        }
    }

    // ── URL & Unicode helpers ─────────────────────────────────────────────────

    // string_clean(str) — normalize Unicode + collapse whitespace + trim
    // Эквивалент Kotlin: Clean() = normalizeUnicode().regexReplace("""\s+""", " ").trim()
    private inner class StringCleanFunction : OneArgFunction() {
        override fun call(arg: LuaValue): LuaValue {
            val s = arg.optjstring("")
            val normalized = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
            val collapsed  = normalized.replace(Regex("""\s+"""), " ").trim()
            return LuaValue.valueOf(collapsed)
        }
    }

    /**
     * url_encode_charset(str, charset) → encoded string
     * Нужен для GBK-поиска (Shuba69, PiaoTia)
     */
    private inner class UrlEncodeCharsetFunction : TwoArgFunction() {
        override fun call(a1: LuaValue, a2: LuaValue): LuaValue = try {
            val charset = a2.optjstring("UTF-8").ifBlank { "UTF-8" }
            LuaValue.valueOf(java.net.URLEncoder.encode(a1.checkjstring(), charset))
        } catch (_: Exception) { LuaValue.NIL }
    }

    private inner class UrlResolveFunction : TwoArgFunction() {
        override fun call(a1: LuaValue, a2: LuaValue): LuaValue = try {
            LuaValue.valueOf(URI(a1.checkjstring()).resolve(a2.checkjstring()).toString())
        } catch (_: Exception) { a2 }
    }

    private inner class StringNormalizeFunction : OneArgFunction() {
        override fun call(arg: LuaValue): LuaValue = try {
            LuaValue.valueOf(java.text.Normalizer.normalize(arg.checkjstring(), java.text.Normalizer.Form.NFKC))
        } catch (_: Exception) { arg }
    }

    // ── Misc ──────────────────────────────────────────────────────────────────

    /**
     * sleep(milliseconds) — задержка между запросами
     * Используется в Jaomix и WtrLab для избежания rate-limit
     */
    private inner class SleepFunction : OneArgFunction() {
        override fun call(arg: LuaValue): LuaValue {
            val ms = arg.optlong(500)
            Thread.sleep(ms)
            return LuaValue.NIL
        }
    }

    private inner class LogInfoFunction  : OneArgFunction() {
        override fun call(arg: LuaValue): LuaValue { Timber.i("Lua: ${arg.optjstring("")}"); return LuaValue.NIL }
    }
    private inner class LogErrorFunction : OneArgFunction() {
        override fun call(arg: LuaValue): LuaValue { Timber.e("Lua: ${arg.optjstring("")}"); return LuaValue.NIL }
    }

    // ── Shared Lua libraries (require_lib) ────────────────────────────────────

    private data class CachedLuaLib(
        val table: LuaTable,
        val lastModified: Long,
        val size: Long,
    )

    private inner class RequireLibFunction(private val globals: Globals) : OneArgFunction() {
        private val cache = HashMap<String, CachedLuaLib>()
        private val loading = HashSet<String>()

        override fun call(arg: LuaValue): LuaValue {
            val id = checkLuaText(arg, "require_lib", 1)
            if (!isValidLibraryId(id)) {
                throw LuaError("require_lib: invalid library id '$id'")
            }
            return synchronized(globals) {
                val file = luaLibFile(context, id)
                if (!file.isFile) {
                    cache.remove(id)
                    throw LuaError("require_lib: library '$id' not found")
                }
                if (!loading.add(id)) {
                    throw LuaError("require_lib: cyclic dependency detected for '$id'")
                }
                try {
                    val mtime = file.lastModified()
                    val size = file.length()
                    cache[id]?.let { entry ->
                        if (entry.lastModified == mtime && entry.size == size) {
                            return@synchronized entry.table
                        }
                    }
                    val code = file.readText(Charsets.UTF_8)
                    val chunk = globals.loadIsolated(code, "@lib/$id.lua")
                    val result = chunk.call()
                    if (!result.istable()) {
                        throw LuaError("require_lib: library '$id' must return a table, got ${result.typename()}")
                    }
                    val table = result.checktable()
                    cache[id] = CachedLuaLib(table, mtime, size)
                    table
                } finally {
                    loading.remove(id)
                }
            }
        }
    }

    // ── Java ↔ Lua ────────────────────────────────────────────────────────────

    fun convertToLua(obj: Any?): LuaValue = when (obj) {
        null        -> LuaValue.NIL
        is String   -> LuaValue.valueOf(obj)
        is Boolean  -> LuaValue.valueOf(obj)
        is Int      -> LuaValue.valueOf(obj)
        is Long     -> LuaValue.valueOf(obj.toDouble())
        is Double   -> LuaValue.valueOf(obj)
        is Float    -> LuaValue.valueOf(obj.toDouble())
        is Number   -> LuaValue.valueOf(obj.toDouble())
        is Map<*,*> -> LuaTable().also { t ->
            obj.forEach { (k, v) -> t.set(LuaValue.valueOf(k.toString()), convertToLua(v)) }
        }
        is List<*>  -> LuaTable().also { t ->
            obj.forEachIndexed { i, v -> t.set(i + 1, convertToLua(v)) }
        }
        else        -> LuaValue.valueOf(obj.toString())
    }

    companion object {
        private const val LUA_BYTECODE_DIR = "lua_bytecode"
        private const val SCRIPT_CHUNK_NAME = "script.lua"

        // Тег версии Lua in .lbc filename: engine upgrade invalidates old bytecode automatically.
        private const val LUAC_TAG = "5.5.1-native-v2"

        private fun normalizeChunkName(rawName: String): String {
            val trimmed = rawName.trim()
            return when {
                trimmed.isEmpty() -> "@$SCRIPT_CHUNK_NAME"
                trimmed.startsWith("@") || trimmed.startsWith("=") -> trimmed
                else -> "@$trimmed"
            }
        }
    }
}

private val VALID_LIBRARY_ID_REGEX = Regex("^[a-z0-9_]+$")

internal fun isValidLibraryId(id: String): Boolean = VALID_LIBRARY_ID_REGEX.matches(id)

internal fun luaLibDir(context: Context): File = File(context.filesDir, "lua_extensions/lib")

internal fun luaLibFile(context: Context, id: String): File = File(luaLibDir(context), "$id.lua")

// ── Песочница и байткод-утилиты (top-level internal для unit-тестов) ─────────

/**
 * Проверяет, что id расширения безопасен для использования в пути к файлу.
 * Отклоняет разделители пути и `..`, не давая выйти за пределы lua_extensions.
 */
fun isValidExtensionId(id: String): Boolean =
    id.isNotBlank() && !id.contains('/') && !id.contains('\\') && !id.contains("..")

/**
 * Создаёт globals с минимально необходимым набором библиотек.
 * Удаляет глобалы, дающие RCE / доступ к файловой системе / загрузку произвольного кода,
 * чтобы внешние Lua-плагины не могли выйти из песочницы.
 */
internal fun createLuaSandboxGlobals(): Globals {
    val globals = JsePlatform.standardGlobals()
    globals.sanitizeSandbox()
    return globals
}

/** Компилирует Lua-текст в сериализованный байткод (тело .lbc-кэша). */
internal fun compileLuaBytecode(globals: Globals, luaCode: String, chunkName: String): ByteArray =
    globals.compileBytecode(luaCode, chunkName)

/** Загружает сериализованный байткод как chunk-функцию (режим "b"). */
internal fun loadLuaBytecodeChunk(globals: Globals, bytes: ByteArray, chunkName: String): LuaValue =
    globals.load(bytes, chunkName)


// =============================================================================
// LuaSourceLoader
// =============================================================================

@Singleton
class LuaSourceLoader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val networkClient: NetworkClient,
    private val luaEngine: LuaEngine,
    private val extensionRepository: ExtensionManager
) {
    // Reference-counted handle around a cached native Lua VM so LRU eviction closes
    // Globals deterministically once all in-flight calls on that VM complete.
    private class LuaVmHandle(
        val id: String,
        val globals: Globals,
        val script: LuaValue,
    ) {
        private var refCount = 0
        private var retired = false

        @Synchronized
        fun acquire(): LuaValue? {
            if (retired || globals.isClosed) return null
            refCount++
            return script
        }

        @Synchronized
        fun release() {
            refCount--
            if (retired && refCount <= 0) {
                globals.close()
            }
        }

        @Synchronized
        fun retire() {
            retired = true
            if (refCount <= 0) {
                globals.close()
            }
        }
    }

    // LRU cache with fixed max size: evicts least recently used VMs and closes their
    // native Lua states deterministically to keep native heap bounded.
    private val vmCache = object : LruCache<String, LuaVmHandle>(MAX_CACHED_SOURCES) {
        override fun entryRemoved(
            evicted: Boolean,
            key: String,
            oldValue: LuaVmHandle,
            newValue: LuaVmHandle?
        ) {
            if (evicted) Timber.d("Evicted Lua VM from LRU cache: $key")
            oldValue.retire()
        }
    }
    private val vmLoadMutexes = ConcurrentHashMap<String, Mutex>()
    private val diskIdToSourceId = ConcurrentHashMap<String, String>()
    private val seedMutex = Mutex()

    data class LoadedLuaPlugins(
        val sources: List<SourceInterface>,
        val databases: List<DatabaseInterface>,
    )

    private sealed interface LoadedLuaPlugin {
        val id: String
        data class Source(val source: SourceInterface) : LoadedLuaPlugin {
            override val id: String get() = source.id
        }
        data class Database(val database: DatabaseInterface) : LoadedLuaPlugin {
            override val id: String get() = database.id
        }
    }

    private fun vmMutexFor(id: String): Mutex = vmLoadMutexes.computeIfAbsent(id) { Mutex() }

    private val luaDir: File
        get() = File(context.filesDir, "lua_extensions").also { it.mkdirs() }

    /** Retires any cached native VM for [id] and removes its global CF/UA overrides. */
    fun unloadSource(id: String) {
        vmCache.remove(id)
        val sourceId = diskIdToSourceId.remove(id)
        LuaCfOptionsRegistry.unregisterSource(id)
        PluginUARegistry.unregister(id)
        if (sourceId != null && sourceId != id) {
            LuaCfOptionsRegistry.unregisterSource(sourceId)
            PluginUARegistry.unregister(sourceId)
        }
    }

    fun clearCache() {
        vmCache.evictAll()
        diskIdToSourceId.clear()
        luaEngine.clearBytecodeCache()
        LuaCfOptionsRegistry.clearAll()
        PluginUARegistry.clear()
        Timber.d("Lua source cache cleared")
    }

    fun scriptFile(id: String): File = luaFile(id)

    fun hasScript(id: String): Boolean = scriptFile(id).exists()

    fun readScript(id: String): String? = scriptFile(id)
        .takeIf { it.exists() }
        ?.readText(Charsets.UTF_8)

    suspend fun saveScript(id: String, code: String): Boolean = withContext(Dispatchers.IO) {
        try {
            check(isValidExtensionId(id)) { "Invalid extension id: $id" }
            atomicWrite(scriptFile(id), code.toByteArray(Charsets.UTF_8))
            vmCache.remove(id)
            Timber.d("Saved $id.lua")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "saveScript failed for $id")
            false
        }
    }

    suspend fun validateScript(code: String, fileName: String = "local.lua"): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                luaEngine.validateChunk(code, fileName)
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    fun hasBundledDatabase(id: String): Boolean = BundledDatabases.findById(id) != null

    suspend fun restoreBundledDatabase(id: String): Boolean = withContext(Dispatchers.IO) {
        val spec = BundledDatabases.findById(id) ?: return@withContext false
        val code = BundledDatabases.readAssetCode(context, spec) ?: return@withContext false
        atomicWrite(luaFile(id), code.toByteArray(Charsets.UTF_8))
        vmCache.remove(id)
        Timber.d("Restored bundled database $id.lua")
        true
    }

    suspend fun seedBundledDatabases() = withContext(Dispatchers.IO) {
        seedMutex.withLock {
            val existingById = try {
                extensionRepository.getAllExtensions().associateBy { it.id }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "seedBundledDatabases: failed to read existing extensions")
                return@withLock
            }

            for (spec in BundledDatabases.entries) {
                try {
                    val existing = existingById[spec.id]
                    if (existing == null) {
                        val code = BundledDatabases.readAssetCode(context, spec) ?: continue
                        atomicWrite(luaFile(spec.id), code.toByteArray(Charsets.UTF_8))
                        extensionRepository.installExtensionFromInfo(
                            id = spec.id,
                            name = spec.name,
                            version = spec.version,
                            language = spec.language,
                            imageUrl = spec.iconUrl,
                            codeUrl = null
                        )
                        extensionRepository.updateExtensionSettings(
                            spec.id,
                            bundledDatabaseSettingsJson(spec.version)
                        )
                        Timber.i("Seeded bundled database ${spec.id} v${spec.version}")
                    } else if (existing.installed) {
                        val settings = getExtensionSettingsMap(existing)
                        val hasCodeUrl = !settings?.get("codeUrl")?.toString().isNullOrBlank()
                        val isBundled = settings?.get("sourceType")?.toString() == "bundled"
                        val userModified = settings?.get("userModified") == true
                        val missingFile = !luaFile(spec.id).exists()
                        val shouldUpgrade = isBundled && !userModified && !hasCodeUrl &&
                            isVersionNewer(spec.version, existing.version)

                        if ((missingFile && !hasCodeUrl) || shouldUpgrade) {
                            val code = BundledDatabases.readAssetCode(context, spec) ?: continue
                            atomicWrite(luaFile(spec.id), code.toByteArray(Charsets.UTF_8))
                            vmCache.remove(spec.id)
                            if (shouldUpgrade) {
                                extensionRepository.installExtensionFromInfo(
                                    id = spec.id,
                                    name = spec.name,
                                    version = spec.version,
                                    language = spec.language,
                                    imageUrl = spec.iconUrl,
                                    codeUrl = null
                                )
                                extensionRepository.updateExtensionSettings(
                                    spec.id,
                                    bundledDatabaseSettingsJson(spec.version)
                                )
                            }
                            Timber.i("Updated/healed bundled database ${spec.id} (upgrade=$shouldUpgrade)")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "seedBundledDatabases: failed for ${spec.id}")
                }
            }
        }
    }

    suspend fun loadAllSources(): Result<List<SourceInterface>> =
        loadAllPlugins().map { it.sources }

    suspend fun loadAllPlugins(): Result<LoadedLuaPlugins> = withContext(Dispatchers.IO) {
        try {
            luaEngine.beginBytecodeCacheCycle()
            val (plugins, enabledDiskIds) = loadInstalledPluginsResult()
            if (enabledDiskIds != null) {
                vmCache.snapshot().keys.forEach { cachedId ->
                    if (cachedId !in enabledDiskIds) vmCache.remove(cachedId)
                }
                diskIdToSourceId.keys.toList().forEach { diskId ->
                    if (diskId !in enabledDiskIds) diskIdToSourceId.remove(diskId)
                }
                val activeSourceIds = buildSet {
                    addAll(enabledDiskIds)
                    plugins.forEach { add(it.id) }
                }
                LuaCfOptionsRegistry.retainOnlySources(activeSourceIds)
                PluginUARegistry.retainOnlySources(activeSourceIds)
                // Только после успешного чтения getEnabledExtensions() чистим .lbc-сироты;
                // при транзиентном сбое БД enabledDiskIds == null, чтобы не сбросить кэш.
                luaEngine.pruneBytecodeCache()
            }
            val sources = plugins.filterIsInstance<LoadedLuaPlugin.Source>().map { it.source }
            val databases = plugins.filterIsInstance<LoadedLuaPlugin.Database>().map { it.database }
            Timber.d("Loaded ${sources.size} Lua sources and ${databases.size} Lua databases (active cached VMs: ${vmCache.size()})")
            Result.success(LoadedLuaPlugins(sources = sources, databases = databases))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun syncLibraries(
        libraries: List<Map<String, Any>>,
        forceRefresh: Boolean = false
    ) = withContext(Dispatchers.IO) {
        if (libraries.isEmpty()) return@withContext
        val libDir = luaLibDir(context).also { it.mkdirs() }
        val expectedIds = libraries.mapNotNull { entry ->
            (entry["id"] as? String)?.trim()?.takeIf(::isValidLibraryId)
        }.toSet()
        val pool = Dispatchers.IO.limitedParallelism(4)
        coroutineScope {
            libraries.map { entry ->
                async(pool) {
                    syncSingleLibrary(entry, libDir, forceRefresh)
                }
            }.awaitAll()
        }
        if (expectedIds.isNotEmpty()) {
            libDir.listFiles()?.forEach { file ->
                if (file.isFile && file.extension == "lua" && file.nameWithoutExtension !in expectedIds) {
                    Timber.d("Pruning orphan Lua library: ${file.name}")
                    file.delete()
                }
            }
        }
    }

    private suspend fun syncSingleLibrary(
        entry: Map<String, Any>,
        libDir: File,
        forceRefresh: Boolean
    ) {
        val id = (entry["id"] as? String)?.trim() ?: return
        if (!isValidLibraryId(id)) {
            Timber.w("syncLibraries: rejected invalid library id '$id'")
            return
        }
        val url = (entry["url"] as? String)?.trim()?.takeIf { it.isNotBlank() } ?: return
        if (!SsrfGuard.isSafeUrl(url)) {
            Timber.w("syncLibraries: blocked unsafe url for '$id': $url")
            return
        }
        val expectedSha = (entry["sha256"] as? String)?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            ?: run {
                Timber.w("syncLibraries: missing/invalid sha256 for '$id'")
                return
            }

        val targetFile = File(libDir, "$id.lua")
        val existingSha = targetFile.takeIf { it.isFile }?.let { sha256Hex(it.readBytes()) }
        if (!forceRefresh && existingSha == expectedSha) {
            return
        }

        try {
            val builder = getRequest(url).apply {
                tag(LuaSsrfTag::class.java, LuaSsrfTag)
                if (forceRefresh) header("Cache-Control", "no-cache")
            }
            val bytes = networkClient.call(builder).use { response ->
                val finalUrl = response.request.url.toString()
                if (!SsrfGuard.isSafeUrl(finalUrl)) {
                    Timber.w("syncLibraries: blocked unsafe redirect for '$id': $finalUrl")
                    return
                }
                if (!response.isSuccessful) {
                    Timber.w("syncLibraries: download failed for '$id': HTTP ${response.code}")
                    return
                }
                response.body.bytes()
            }
            if (bytes.isEmpty()) {
                Timber.w("syncLibraries: empty response for '$id'")
                return
            }
            val actualSha = sha256Hex(bytes)
            if (actualSha != expectedSha) {
                Timber.w("syncLibraries: sha256 mismatch for '$id' (expected=$expectedSha, actual=$actualSha)")
                return
            }
            if (existingSha != actualSha) {
                atomicWrite(targetFile, bytes)
                Timber.d("Synced Lua library $id.lua")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "syncLibraries: failed to sync '$id'")
        }
    }

    suspend fun downloadAndCacheScript(id: String, codeUrl: String): Boolean = withContext(Dispatchers.IO) {
        try {
            check(isValidExtensionId(id)) { "Invalid extension id: $id" }
            val response = networkClient.get(codeUrl)
            if (!response.isSuccessful) {
                Timber.e("Download failed $id: HTTP ${response.code}")
                return@withContext false
            }
            val code = response.body.string().ifBlank {
                Timber.e("Empty body for $id")
                return@withContext false
            }
            atomicWrite(luaFile(id), code.toByteArray(Charsets.UTF_8))
            vmCache.remove(id)
            Timber.d("Saved $id.lua")
            true
        } catch (e: Exception) {
            Timber.e(e, "downloadAndCacheScript failed for $id")
            false
        }
    }

    fun removeScript(id: String) {
        if (!isValidExtensionId(id)) {
            Timber.w("removeScript: invalid id $id")
            return
        }
        luaFile(id).delete()
        unloadSource(id)
    }

    // ── Private ───────────────────────────────────────────────────────────────

    private suspend fun <T> withCachedVm(id: String, block: suspend (LuaValue) -> T): T {
        vmCache.get(id)?.let { existing ->
            existing.acquire()?.let { script ->
                return try {
                    block(script)
                } finally {
                    existing.release()
                }
            }
        }
        val (handle, script) = vmMutexFor(id).withLock {
            vmCache.get(id)?.let { existing ->
                existing.acquire()?.let { return@withLock existing to it }
            }
            val file = luaFile(id)
            check(file.exists()) { "Lua script file missing for source: $id" }
            val code = file.readText(Charsets.UTF_8)
            val loaded = luaEngine.loadScriptWithGlobals(code, "$id.lua")
            val newHandle = LuaVmHandle(id, loaded.globals, loaded.script)
            val acquired = newHandle.acquire() ?: run {
                runCatching { loaded.globals.close() }
                error("Failed to acquire newly loaded Lua VM: $id")
            }
            try {
                vmCache.put(id, newHandle)
            } catch (t: Throwable) {
                newHandle.retire()
                newHandle.release()
                throw t
            }
            newHandle to acquired
        }
        return try {
            block(script)
        } finally {
            handle.release()
        }
    }

    private suspend fun loadInstalledPluginsResult(): Pair<List<LoadedLuaPlugin>, Set<String>?> {
        val enabled = try {
            extensionRepository.getEnabledExtensions()
                .filter { isSupportedExtensionContentType(it.contentType) }
        } catch (e: Exception) {
            Timber.e(e, "getEnabledExtensions failed")
            return emptyList<LoadedLuaPlugin>() to null
        }
        val enabledIds = enabled.mapTo(mutableSetOf()) { it.id }
        val plugins = coroutineScope {
            enabled.map { ext ->
                async(Dispatchers.IO.limitedParallelism(4)) {
                    try {
                        val iconUrl = extractIconUrl(ext) ?: ext.iconUrl
                        loadFromDisk(ext.id, iconUrl) ?: run {
                            val codeUrl = extractCodeUrl(ext)
                            val recovered = when {
                                codeUrl != null -> downloadAndCacheScript(ext.id, codeUrl)
                                hasBundledDatabase(ext.id) -> restoreBundledDatabase(ext.id)
                                else -> false
                            }
                            if (recovered) {
                                loadFromDisk(ext.id, iconUrl)
                            } else {
                                Timber.w("Cannot load ${ext.id}: no .lua and no recovery source")
                                null
                            }
                        }
                    } catch (e: Exception) {
                        Timber.e(e, "Failed to load ${ext.id}")
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }
        return plugins to enabledIds
    }

    private suspend fun loadFromDisk(id: String, iconUrl: String? = null): LoadedLuaPlugin? {
        val file = luaFile(id)
        if (!file.exists()) return null
        val loaded = try {
            luaEngine.loadScriptWithGlobals(file.readText(Charsets.UTF_8), "$id.lua")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Compile error for $id")
            return null
        }
        return try {
            val lease = object : LuaScriptLease {
                override suspend fun <T> withScript(block: suspend (LuaValue) -> T): T =
                    withCachedVm(id, block)
            }
            val contentType = LuaPluginRuntime.readContentTypeFrom(loaded.script)
            val plugin: LoadedLuaPlugin? = when {
                isDatabaseContentType(contentType) -> {
                    val adapter = createLuaDatabaseAdapter(context, loaded.script, luaEngine, iconUrl, id, scriptLease = lease)
                    diskIdToSourceId[id] = adapter.id
                    LoadedLuaPlugin.Database(adapter)
                }
                isNovelContentType(contentType) -> {
                    val adapter = createLuaSourceAdapter(context, loaded.script, luaEngine, iconUrl, id, scriptLease = lease)
                    diskIdToSourceId[id] = adapter.id
                    LoadedLuaPlugin.Source(adapter)
                }
                else -> {
                    Timber.d("Skipped unsupported Lua plugin [$id] ($contentType)")
                    unloadSource(id)
                    null
                }
            }
            // Закрываем временную VM сразу после извлечения метаданных: реальные вызовы
            // лениво открывают и кэшируют VM по требованию через scriptLease/withCachedVm.
            runCatching { loaded.globals.close() }
            if (plugin != null) {
                Timber.d("Loaded metadata from disk (lazy VM): $id ($contentType)")
            }
            plugin
        } catch (e: CancellationException) {
            runCatching { loaded.globals.close() }
            throw e
        } catch (e: Exception) {
            runCatching { loaded.globals.close() }
            Timber.e(e, "Init error for $id")
            null
        }
    }

    private fun bundledDatabaseSettingsJson(version: String): String =
        mapOf(
            "sourceType" to "bundled",
            "content_type" to "database",
            "bundledVersion" to version,
        ).toJsonString()

    private fun isVersionNewer(candidate: String, current: String): Boolean {
        val a = candidate.split(".").map { it.toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av > bv) return true
            if (av < bv) return false
        }
        return false
    }

    private suspend fun getExtensionSettingsMap(ext: my.noveldokusha.core.Extension): Map<String, Any>? {
        val raw = try {
            extensionRepository.getExtensionSettings(ext.id)
        } catch (e: Exception) {
            Timber.w(e, "Failed to get settings for ${ext.id}")
            return null
        }
        if (raw.isNullOrBlank() || raw == "{}") return null
        return try {
            if (raw.startsWith("{")) {
                parseJsonObjectMap(raw)
            } else {
                // Миграция со старого YAML-формата на JSON
                val legacy = parseYamlMap(raw)
                if (legacy != null) {
                    extensionRepository.updateExtensionSettings(ext.id, legacy.toJsonString())
                }
                legacy
            }
        } catch (e: Exception) {
            Timber.w(e, "Bad settings for ${ext.id}: $raw")
            null
        }
    }

    private suspend fun extractCodeUrl(ext: my.noveldokusha.core.Extension): String? =
        getExtensionSettingsMap(ext)?.get("codeUrl")?.toString()

    private suspend fun extractIconUrl(ext: my.noveldokusha.core.Extension): String? {
        // Читаем из YAML settings: icon / iconUrl / icon_url
        val map = getExtensionSettingsMap(ext) ?: return null
        return (map["icon"] ?: map["iconUrl"] ?: map["icon_url"])?.toString()
    }

    private fun luaFile(id: String) = File(luaDir, "$id.lua")

    companion object {
        private const val MAX_CACHED_SOURCES = AppCacheConfig.LUA_MAX_CACHED_SOURCES
    }
}

// os_time — Unix timestamp в миллисекундах (для cache-busting в URL)
private class OsTimeFunction : ZeroArgFunction() {
    override fun call(): LuaValue = LuaValue.valueOf(System.currentTimeMillis().toDouble())
}
