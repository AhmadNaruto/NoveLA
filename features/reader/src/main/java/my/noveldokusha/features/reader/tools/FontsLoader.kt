package my.noveldokusha.features.reader.tools

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.res.ResourcesCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import my.noveldokusha.reader.R
import java.io.File

internal class FontsLoader(
    private val context: Context
) {
    companion object {
        // applicationContext — процесс-синглтон, статическое хранение утечки не создаёт.
        // Нужен статическому resolveFile, т.к. кэши и резолвер общие для всех экземпляров.
        private lateinit var appContext: Context

        val systemFonts = listOf(
            "inter",
            "lora",
            "merriweather",
            "source-sans-pro",
            "casual",
            "cursive",
            "monospace",
            "sans-serif",
            "sans-serif-black",
            "sans-serif-condensed",
            "sans-serif-condensed-light",
            "sans-serif-light",
            "sans-serif-medium",
            "sans-serif-smallcaps",
            "sans-serif-thin",
            "serif",
            "serif-monospace"
        )

        /** Единый реактивный источник списка шрифтов для дропдауна и читалки. */
        val availableFonts: MutableState<List<String>> = mutableStateOf(systemFonts)

        // Кэши статические: FontsLoader создаётся в двух местах (ReaderActivity и
        // StyleSettingDialog), импорт/удаление шрифта происходит на одном экземпляре,
        // а рендер — на другом. Статика — корневой фикс рассинхронизации.
        private const val MAX_CACHED_FONTS = 12
        private val typeFaceNORMALCache = boundedLruMap<String, Typeface>(MAX_CACHED_FONTS)
        private val typeFaceBOLDCache = boundedLruMap<String, Typeface>(MAX_CACHED_FONTS)
        private val fontFamilyCache = boundedLruMap<String, FontFamily>(MAX_CACHED_FONTS)

        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val importMutex = Mutex()
        @Volatile
        private var initialScanCompleted = false
        @Volatile
        private var importedFontFilesByName: Map<String, File> = emptyMap()

        /** Инвалидирует кэши для ВСЕХ экземпляров FontsLoader. */
        fun resetCaches() {
            synchronized(typeFaceNORMALCache) { typeFaceNORMALCache.clear() }
            synchronized(typeFaceBOLDCache) { typeFaceBOLDCache.clear() }
            synchronized(fontFamilyCache) { fontFamilyCache.clear() }
        }

        // --- Чистые хелперы (без Android-зависимостей, тестируются на JVM) ---

        /** true, если значение — импортированный файл шрифта. */
        internal fun isImported(value: String): Boolean = value.startsWith("font_file:")

        /** Имя файла на диске для импортированного значения, иначе null. */
        internal fun parsePrefValue(value: String): String? =
            if (isImported(value)) value.removePrefix("font_file:") else null

        /** Оставляет только [A-Za-z0-9._-], схлопывает ".."; пусто -> fallback-имя. */
        internal fun sanitizeFileName(raw: String): String {
            val safe = raw.filter {
                it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' ||
                    it == '.' || it == '_' || it == '-'
            }.replace(Regex("\\.{2,}"), ".")
            return safe.ifEmpty { "font_${System.currentTimeMillis()}" }
        }

        /** Отображаемое имя: без префикса и расширения, с суффиксом при коллизии. */
        internal fun displayName(value: String, systemFonts: Set<String>): String {
            val fileName = parsePrefValue(value) ?: return value
            val base = fileName.substringBeforeLast('.')
            return if (base in systemFonts) "$base (imported)" else base
        }

        /** true, если имя файла оканчивается на распознаваемое расширение шрифта (.ttf/.otf). */
        internal fun isValidFontExtension(name: String): Boolean {
            val lower = name.lowercase()
            return lower.endsWith(".ttf") || lower.endsWith(".otf")
        }

        /** Единый резолвер файла импортированного шрифта (используется NORMAL и BOLD). */
        private fun resolveFile(name: String): File? {
            val fileName = parsePrefValue(name) ?: return null
            importedFontFilesByName[fileName]?.let { return it }
            if (initialScanCompleted || !::appContext.isInitialized) return null
            return File(fontsDir(), fileName).takeIf { it.exists() }
        }

        /** Директория импортированных шрифтов (зеркалит паттерн AppFileResolver `File(filesDir,"books")`). */
        private fun fontsDir(): File = File(appContext.filesDir, "fonts")

        /** Список импортированных файлов шрифтов, отсортированный по имени. */
        private fun scanImportedFiles(): List<File> =
            fontsDir().listFiles()?.toList().orEmpty()
                .filter { it.isFile }
                .sortedBy { it.name }

        /** Список импортированных шрифтов в виде `font_file:`-значений, отсортированный по имени. */
        fun scanImported(): List<String> =
            scanImportedFiles().map { "font_file:" + it.name }

        /** Сканирует директорию на IO и публикует актуальный список шрифтов. */
        private suspend fun refreshAvailableFontsAsync(clearTypefaceCaches: Boolean) {
            val files = withContext(Dispatchers.IO) { scanImportedFiles() }
            val byName = files.associateBy { it.name }
            val importedNames = files.map { "font_file:" + it.name }
            withContext(Dispatchers.Main.immediate) {
                importedFontFilesByName = byName
                initialScanCompleted = true
                if (clearTypefaceCaches) {
                    resetCaches()
                }
                availableFonts.value = systemFonts + importedNames
            }
        }

        /** Инициализирует статический appContext и запускает фоновое сканирование fontsDir. */
        private fun initAppContext(context: Context) {
            if (!::appContext.isInitialized) {
                appContext = context.applicationContext
                ioScope.launch {
                    refreshAvailableFontsAsync(clearTypefaceCaches = false)
                }
            }
        }

        // Мягкий лимит ~100MB на импортируемый файл шрифта.
        private const val MAX_IMPORT_BYTES = 100 * 1024 * 1024
    }

    init {
        initAppContext(context)
    }

    private fun customTypeface(name: String): Typeface? = when (name) {
        "inter" -> ResourcesCompat.getFont(context, R.font.inter_regular)
        "lora" -> ResourcesCompat.getFont(context, R.font.lora_regular)
        "merriweather" -> ResourcesCompat.getFont(context, R.font.merriweather_regular)
        "source-sans-pro" -> ResourcesCompat.getFont(context, R.font.source_sans_pro_regular)
        else -> null
    }

    fun getTypeFaceNORMAL(name: String): Typeface {
        synchronized(typeFaceNORMALCache) {
            typeFaceNORMALCache[name]?.let { return it }
        }
        val created = if (isImported(name)) {
            resolveFile(name)?.let { file ->
                runCatching { Typeface.createFromFile(file) }.getOrNull()
            } ?: Typeface.create("serif", Typeface.NORMAL)
        } else {
            customTypeface(name) ?: Typeface.create(name, Typeface.NORMAL)
        }
        synchronized(typeFaceNORMALCache) {
            typeFaceNORMALCache[name] = created
        }
        return created
    }

    fun getTypeFaceBOLD(name: String): Typeface {
        synchronized(typeFaceBOLDCache) {
            typeFaceBOLDCache[name]?.let { return it }
        }
        val created = if (isImported(name)) {
            resolveFile(name)?.let { file ->
                runCatching { Typeface.createFromFile(file) }.getOrNull()
                    ?.let { Typeface.create(it, Typeface.BOLD) }
            } ?: Typeface.create("serif", Typeface.BOLD)
        } else {
            customTypeface(name)?.let { Typeface.create(it, Typeface.BOLD) }
                ?: Typeface.create(name, Typeface.BOLD)
        }
        synchronized(typeFaceBOLDCache) {
            typeFaceBOLDCache[name] = created
        }
        return created
    }

    fun getFontFamily(name: String): FontFamily {
        synchronized(fontFamilyCache) {
            fontFamilyCache[name]?.let { return it }
        }
        val created = FontFamily(getTypeFaceNORMAL(name))
        synchronized(fontFamilyCache) {
            fontFamilyCache[name] = created
        }
        return created
    }

    /** Импортирует шрифт из content-URI: потоково копирует файл, валидирует, обновляет список. */
    suspend fun importFont(uri: Uri): Result<Unit> {
        // Копирование и валидация — на IO; обновление кэшей/списка — на Main после завершения.
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val rawName = queryUriDisplayName(context, uri, fallback = "font")

                var fileName = sanitizeFileName(rawName)
                // Расширение — рекомендательное: реальный гейт — createFromFile ниже.
                if (!isValidFontExtension(fileName)) fileName += ".ttf"

                importMutex.withLock {
                    val dir = fontsDir().apply { mkdirs() }
                    val file = File(dir, fileName)

                    when (copyUriStreamWithLimit(context, uri, file, MAX_IMPORT_BYTES)) {
                        CopyStreamResult.Success -> Unit
                        CopyStreamResult.OpenFailed ->
                            return@runCatching error("Не удалось открыть поток для $uri")
                        CopyStreamResult.SizeExceeded ->
                            return@runCatching error("Файл шрифта превышает лимит $MAX_IMPORT_BYTES байт")
                    }

                    // Валидация: повреждённый/не-шрифт файл удаляем и сообщаем об ошибке.
                    runCatching { Typeface.createFromFile(file) }.getOrElse {
                        file.delete()
                        return@runCatching error("Файл не является валидным шрифтом: $fileName")
                    }
                }

                Unit
            }
        }
        if (result.isSuccess) refreshAvailableFontsAsync(clearTypefaceCaches = true)
        return result
    }

    /** Удаляет импортированный шрифт на IO; системные/встроенные значения не трогает. */
    suspend fun deleteFont(value: String): Boolean {
        if (!isImported(value)) return false
        val fileName = parsePrefValue(value) ?: return false
        val deleted = withContext(Dispatchers.IO + NonCancellable) {
            val file = File(fontsDir(), fileName)
            file.delete() || !file.exists()
        }
        if (deleted) {
            withContext(NonCancellable) {
                refreshAvailableFontsAsync(clearTypefaceCaches = true)
            }
        }
        return deleted
    }
}