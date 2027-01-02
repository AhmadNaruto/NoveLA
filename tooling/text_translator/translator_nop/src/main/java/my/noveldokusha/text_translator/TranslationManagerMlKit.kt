package my.noveldokusha.text_translator

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * On-device Google ML Kit translator for short titles (novel titles and chapter titles).
 *
 * Clients are lazily constructed and cached per `(source, target)` ML Kit language pair.
 * Models (~30 MB per language) are downloaded automatically on first use without requiring
 * Wi-Fi so browsing on mobile data still works; concurrent downloads for the same pair
 * are serialized via a per-pair [Mutex].
 */
class TranslationManagerMlKit(
    private val translateRunner: MlKitTranslateRunner = DefaultMlKitTranslateRunner(),
) {

    interface MlKitTranslateRunner {
        suspend fun ensureModelDownloaded(sourceLang: String, targetLang: String)
        suspend fun translate(sourceLang: String, targetLang: String, text: String): String
    }

    private val downloadMutexes = ConcurrentHashMap<Pair<String, String>, Mutex>()
    private val readyPairs = ConcurrentHashMap.newKeySet<Pair<String, String>>()

    /**
     * Translates a single non-blank title.
     * Returns `null` if either language is unsupported by ML Kit, source == target,
     * or the output matches the input / is blank. Throws if model download or inference fails
     * so callers can fall back to an online translator.
     */
    suspend fun translateTitle(
        title: String,
        sourceLanguage: String,
        targetLanguage: String,
    ): String? = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext null
        val (mlSource, mlTarget) = resolvePair(sourceLanguage, targetLanguage) ?: return@withContext null
        ensureReady(mlSource, mlTarget)
        val translated = translateWithRetry(mlSource, mlTarget, title).trim()
        translated.takeIf { it.isNotBlank() && it != title }
    }

    /**
     * Translates a list of titles sequentially through ML Kit on [Dispatchers.IO].
     * Returns `null` if the language pair is unsupported by ML Kit (signaling caller fallback).
     */
    suspend fun translateBatch(
        titles: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
    ): Map<String, String>? = withContext(Dispatchers.IO) {
        if (titles.isEmpty()) return@withContext emptyMap()
        val (mlSource, mlTarget) = resolvePair(sourceLanguage, targetLanguage) ?: return@withContext null
        ensureReady(mlSource, mlTarget)

        val uniqueTitles = titles.asSequence().filter { it.isNotBlank() }.distinct().toList()
        if (uniqueTitles.isEmpty()) return@withContext emptyMap()

        val result = LinkedHashMap<String, String>(uniqueTitles.size)
        for (title in uniqueTitles) {
            try {
                val translated = translateWithRetry(mlSource, mlTarget, title).trim()
                if (translated.isNotBlank() && translated != title) {
                    result[title] = translated
                }
            } catch (e: Exception) {
                Timber.w(e, "ML Kit title translation failed for a batch item")
                if (result.isEmpty()) throw e
            }
        }
        result
    }

    private fun resolvePair(sourceLanguage: String, targetLanguage: String): Pair<String, String>? {
        val mlSource = mapToMlKitLanguage(sourceLanguage)
        val mlTarget = mapToMlKitLanguage(targetLanguage)
        if (mlSource == null || mlTarget == null) {
            Timber.d("ML Kit unsupported pair: %s -> %s", sourceLanguage, targetLanguage)
            return null
        }
        if (mlSource == mlTarget) return null
        return mlSource to mlTarget
    }

    private suspend fun ensureReady(mlSource: String, mlTarget: String) {
        val key = mlSource to mlTarget
        if (key in readyPairs) return
        val mutex = downloadMutexes.computeIfAbsent(key) { Mutex() }
        mutex.withLock {
            if (key in readyPairs) return
            translateRunner.ensureModelDownloaded(mlSource, mlTarget)
            readyPairs.add(key)
        }
    }

    private suspend fun translateWithRetry(mlSource: String, mlTarget: String, text: String): String {
        return try {
            translateRunner.translate(mlSource, mlTarget, text)
        } catch (e: Exception) {
            // Re-verify model availability once if the model was evicted from storage.
            readyPairs.remove(mlSource to mlTarget)
            throw e
        }
    }

    companion object {
        /**
         * Maps NoveLA BCP-47 / legacy language tags to ML Kit [TranslateLanguage] codes,
         * or returns `null` when the language is `"auto"` or unsupported by ML Kit.
         */
        internal fun mapToMlKitLanguage(lang: String): String? {
            val trimmed = lang.trim()
            if (trimmed.isBlank() || trimmed.equals("auto", ignoreCase = true)) return null
            val canonical = when (trimmed.lowercase()) {
                "zh", "zh-cn", "zh-hans", "zh-sg", "zh-tw", "zh-hant", "zh-hk", "zh-mo" ->
                    TranslateLanguage.CHINESE
                "in", "id" -> TranslateLanguage.INDONESIAN
                "iw", "he" -> TranslateLanguage.HEBREW
                "no", "nb", "nn" -> TranslateLanguage.NORWEGIAN
                else -> trimmed
            }
            return TranslateLanguage.fromLanguageTag(canonical)
                ?: canonical.substringBefore('-').substringBefore('_')
                    .takeIf { it != canonical }
                    ?.let { TranslateLanguage.fromLanguageTag(it) }
        }
    }

    private class DefaultMlKitTranslateRunner : MlKitTranslateRunner {
        private val clients = ConcurrentHashMap<Pair<String, String>, Translator>()

        private fun clientFor(sourceLang: String, targetLang: String): Translator =
            clients.computeIfAbsent(sourceLang to targetLang) { (src, dst) ->
                val options = TranslatorOptions.Builder()
                    .setSourceLanguage(src)
                    .setTargetLanguage(dst)
                    .build()
                Translation.getClient(options)
            }

        override suspend fun ensureModelDownloaded(sourceLang: String, targetLang: String) {
            val conditions = DownloadConditions.Builder().build()
            clientFor(sourceLang, targetLang).downloadModelIfNeeded(conditions).await()
        }

        override suspend fun translate(sourceLang: String, targetLang: String, text: String): String =
            clientFor(sourceLang, targetLang).translate(text).await()
    }
}
