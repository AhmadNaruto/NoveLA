package my.noveldokusha.text_translator

import com.google.mlkit.nl.translate.TranslateLanguage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranslationManagerMlKitTest {

    @Test
    fun `mapToMlKitLanguage normalizes chinese, indonesian, hebrew, regional tags and auto`() {
        assertEquals(TranslateLanguage.CHINESE, TranslationManagerMlKit.mapToMlKitLanguage("zh"))
        assertEquals(TranslateLanguage.CHINESE, TranslationManagerMlKit.mapToMlKitLanguage("zh-CN"))
        assertEquals(TranslateLanguage.CHINESE, TranslationManagerMlKit.mapToMlKitLanguage("zh-TW"))
        assertEquals(TranslateLanguage.CHINESE, TranslationManagerMlKit.mapToMlKitLanguage("zh-Hans"))
        assertEquals(TranslateLanguage.CHINESE, TranslationManagerMlKit.mapToMlKitLanguage("zh-Hant"))
        assertEquals(TranslateLanguage.INDONESIAN, TranslationManagerMlKit.mapToMlKitLanguage("id"))
        assertEquals(TranslateLanguage.INDONESIAN, TranslationManagerMlKit.mapToMlKitLanguage("in"))
        assertEquals(TranslateLanguage.HEBREW, TranslationManagerMlKit.mapToMlKitLanguage("he"))
        assertEquals(TranslateLanguage.HEBREW, TranslationManagerMlKit.mapToMlKitLanguage("iw"))
        assertEquals(TranslateLanguage.ENGLISH, TranslationManagerMlKit.mapToMlKitLanguage("en"))
        assertEquals(TranslateLanguage.PORTUGUESE, TranslationManagerMlKit.mapToMlKitLanguage("pt-BR"))
        assertNull(TranslationManagerMlKit.mapToMlKitLanguage("auto"))
        assertNull(TranslationManagerMlKit.mapToMlKitLanguage(""))
        assertNull(TranslationManagerMlKit.mapToMlKitLanguage("jv"))
    }

    @Test
    fun `translateTitle caches model readiness per pair and translates single title`() = runBlocking {
        var downloadCalls = 0
        val fakeRunner = object : TranslationManagerMlKit.MlKitTranslateRunner {
            override suspend fun ensureModelDownloaded(sourceLang: String, targetLang: String) {
                downloadCalls++
            }

            override suspend fun translate(sourceLang: String, targetLang: String, text: String): String {
                return "Translated:$text"
            }
        }
        val manager = TranslationManagerMlKit(fakeRunner)

        val first = manager.translateTitle("凡人修仙传", "zh-CN", "id")
        val second = manager.translateTitle("斗破苍穹", "zh-TW", "id")

        assertEquals("Translated:凡人修仙传", first)
        assertEquals("Translated:斗破苍穹", second)
        assertEquals(1, downloadCalls)
    }

    @Test
    fun `translateBatch skips unsupported languages and translates distinct non-blank titles`() = runBlocking {
        val fakeRunner = object : TranslationManagerMlKit.MlKitTranslateRunner {
            override suspend fun ensureModelDownloaded(sourceLang: String, targetLang: String) = Unit
            override suspend fun translate(sourceLang: String, targetLang: String, text: String): String {
                return "EN:$text"
            }
        }
        val manager = TranslationManagerMlKit(fakeRunner)

        assertNull(manager.translateBatch(listOf("Halo"), "jv", "en"))

        val batch = manager.translateBatch(listOf("书一", " ", "书一", "书二"), "zh", "en")
        assertEquals(mapOf("书一" to "EN:书一", "书二" to "EN:书二"), batch)
    }
}
