package my.noveldokusha.features.reader.features

import androidx.compose.runtime.snapshots.SnapshotStateList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.appPreferences.NovelPromptData
import my.noveldokusha.core.appPreferences.TranslationLangPair
import my.noveldokusha.core.appPreferences.TranslationSettingsResolver
import my.noveldokusha.text_translator.domain.TranslationManager
import my.noveldokusha.text_translator.domain.TranslationModelState
import my.noveldokusha.text_translator.domain.TranslatorState
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderLiveTranslationUpdateTest {

    private class FakeTranslationManager(
        private val modelStates: List<TranslationModelState>,
    ) : TranslationManager {
        override val available: Boolean = true
        override val models: SnapshotStateList<TranslationModelState> =
            SnapshotStateList<TranslationModelState>().apply { addAll(modelStates) }

        override suspend fun hasModelDownloaded(language: String): TranslationModelState? =
            modelStates.firstOrNull { it.language == language }

        override fun getTranslator(
            source: String,
            target: String,
            systemPromptOverride: String?,
            provider: String?,
        ): TranslatorState = TranslatorState(source = source, target = target) { it }

        override suspend fun translateBatch(
            texts: List<String>,
            sourceLanguage: String,
            targetLanguage: String,
            systemPromptOverride: String?,
            provider: String?,
        ): Map<String, String> = emptyMap()
    }

    private val models = listOf("en", "ru", "id", "zh").map {
        TranslationModelState(language = it, available = true, downloading = false, downloadingFailed = false)
    }

    private lateinit var prefs: AppPreferences
    private lateinit var resolver: TranslationSettingsResolver
    private var currentPair = TranslationLangPair(source = "en", target = "ru")
    private var currentProvider = "GOOGLE_PA"

    private fun <T> pref(value: T): AppPreferences.Preference<T> =
        mock<AppPreferences.Preference<T>>().also { whenever(it.value).thenReturn(value) }

    @Before
    fun setUp() {
        currentPair = TranslationLangPair(source = "en", target = "ru")
        currentProvider = "GOOGLE_PA"

        val novelPrompts = pref(emptyMap<String, NovelPromptData>())
        val providerPref = mock<AppPreferences.Preference<String>>().also {
            whenever(it.value).thenAnswer { currentProvider }
        }
        val parallelEnabled = pref(false)
        val parallelOrder = pref("")
        val globalMode = pref(false)
        val bookEnabledMap = pref(mapOf("book1" to true))
        val globalEnabled = pref(false)

        prefs = mock()
        whenever(prefs.TRANSLATION_NOVEL_PROMPTS).thenReturn(novelPrompts)
        whenever(prefs.TRANSLATION_PROVIDER).thenReturn(providerPref)
        whenever(prefs.TRANSLATION_PARALLEL_ENABLED).thenReturn(parallelEnabled)
        whenever(prefs.TRANSLATION_PARALLEL_ORDER).thenReturn(parallelOrder)
        whenever(prefs.TRANSLATION_GLOBAL_MODE).thenReturn(globalMode)
        whenever(prefs.TRANSLATION_BOOK_ENABLED_MAP).thenReturn(bookEnabledMap)
        whenever(prefs.GLOBAL_TRANSLATION_ENABLED).thenReturn(globalEnabled)
        whenever(prefs.favoriteLanguages()).thenReturn(emptyList())
        whenever(prefs.recentTranslationPairs()).thenReturn(emptyList())
        whenever(prefs.storedTranslationPairForBook("book1")).thenAnswer { currentPair }

        resolver = mock()
        whenever(resolver.translationEnabledForBook("book1")).thenReturn(true)
        whenever(resolver.translationPairForBook("book1")).thenAnswer { currentPair }
        whenever(resolver.translationProviderForBook("book1")).thenAnswer { currentProvider }
        whenever(resolver.activeTranslatorLevelForBook("book1"))
            .thenReturn(TranslationSettingsResolver.ActiveTranslatorLevel.PER_NOVEL)
        whenever(resolver.pluginDisplayNameForBook("book1")).thenReturn(null)
        whenever(resolver.translationPromptForBook("book1")).thenReturn(null)
    }

    @Test
    fun `changing only target language emits onTranslatorChanged`() = runTest {
        val reader = ReaderLiveTranslation(
            translationManager = FakeTranslationManager(models),
            appPreferences = prefs,
            translationSettingsResolver = resolver,
            bookUrl = "book1",
            scope = this,
        )
        reader.init()

        var emitCount = 0
        val collector = launch { reader.onTranslatorChanged.collect { emitCount++ } }

        currentPair = TranslationLangPair(source = "en", target = "id")
        reader.state.onTargetChange(models.first { it.language == "id" })
        advanceUntilIdle()

        assertEquals(1, emitCount)
        assertEquals("id", reader.translatorState?.target)
        collector.cancel()
    }

    @Test
    fun `changing only source language emits onTranslatorChanged`() = runTest {
        val reader = ReaderLiveTranslation(
            translationManager = FakeTranslationManager(models),
            appPreferences = prefs,
            translationSettingsResolver = resolver,
            bookUrl = "book1",
            scope = this,
        )
        reader.init()

        var emitCount = 0
        val collector = launch { reader.onTranslatorChanged.collect { emitCount++ } }

        currentPair = TranslationLangPair(source = "zh", target = "ru")
        reader.state.onSourceChange(models.first { it.language == "zh" })
        advanceUntilIdle()

        assertEquals(1, emitCount)
        assertEquals("zh", reader.translatorState?.source)
        collector.cancel()
    }

    @Test
    fun `changing provider while pair is unchanged emits onTranslatorChanged`() = runTest {
        val reader = ReaderLiveTranslation(
            translationManager = FakeTranslationManager(models),
            appPreferences = prefs,
            translationSettingsResolver = resolver,
            bookUrl = "book1",
            scope = this,
        )
        reader.init()

        var emitCount = 0
        val collector = launch { reader.onTranslatorChanged.collect { emitCount++ } }

        currentProvider = "GEMINI"
        reader.state.onProviderChange("GEMINI")
        advanceUntilIdle()

        assertEquals(1, emitCount)
        collector.cancel()
    }
}
