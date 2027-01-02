package my.noveldokusha.tooling.backup_restore

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.appPreferences.TranslationLangPair
import my.noveldokusha.core.backup.SettingsBackupCodec
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Round-trip contract tests for per-plugin and book translation settings via
 * production [SettingsBackupCodec] (`encodeToJson` / `decodeAndMerge`) used by
 * [BackupArchiveCreator], [AutoBackupWorker], and [RestoreDataService].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RestoreDataServicePluginSettingsRoundTripTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: AppPreferences

    @Before
    fun setUp() {
        prefs = AppPreferences(context)
        prefs.TRANSLATION_PLUGIN_ENABLED_MAP.value = emptyMap()
        prefs.TRANSLATION_PLUGIN_LANG_PAIR.value = emptyMap()
        prefs.TRANSLATION_PLUGIN_PROVIDER.value = emptyMap()
        prefs.TRANSLATION_PLUGIN_MLKIT_TITLES.value = emptyMap()
        prefs.TRANSLATION_PLUGIN_SCOPE.value = emptyMap()
        prefs.TRANSLATION_PLUGIN_PROMPTS.value = emptyMap()
    }

    @After
    fun tearDown() {
        context.getSharedPreferences("default", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `happy - five plugin maps round-trip unchanged through SettingsBackupCodec`() {
        prefs.TRANSLATION_PLUGIN_ENABLED_MAP.value = mapOf("lua_a" to true, "lua_b" to false)
        prefs.TRANSLATION_PLUGIN_LANG_PAIR.value = mapOf(
            "lua_a" to TranslationLangPair("zh", "ru"),
            "lua_b" to TranslationLangPair("en", "de"),
        )
        prefs.TRANSLATION_PLUGIN_PROVIDER.value = mapOf("lua_a" to "GOOGLE_FREE", "lua_b" to "GEMINI")
        prefs.TRANSLATION_PLUGIN_MLKIT_TITLES.value = mapOf("lua_a" to true)
        prefs.TRANSLATION_PLUGIN_SCOPE.value = mapOf("lua_a" to "FULL", "lua_b" to "STANDARD")
        prefs.TRANSLATION_PLUGIN_PROMPTS.value = mapOf(
            "lua_a" to "Переведи в стиле классики",
            "lua_b" to "Кратко и по делу",
        )

        val encoded = SettingsBackupCodec.encodeToJson(prefs)

        prefs.TRANSLATION_PLUGIN_ENABLED_MAP.value = emptyMap()
        prefs.TRANSLATION_PLUGIN_LANG_PAIR.value = emptyMap()
        prefs.TRANSLATION_PLUGIN_PROVIDER.value = emptyMap()
        prefs.TRANSLATION_PLUGIN_MLKIT_TITLES.value = emptyMap()
        prefs.TRANSLATION_PLUGIN_SCOPE.value = emptyMap()
        prefs.TRANSLATION_PLUGIN_PROMPTS.value = emptyMap()

        SettingsBackupCodec.decodeAndMerge(encoded, prefs)

        assertEquals(mapOf("lua_a" to true, "lua_b" to false), prefs.TRANSLATION_PLUGIN_ENABLED_MAP.value)
        assertEquals(
            mapOf("lua_a" to TranslationLangPair("zh", "ru"), "lua_b" to TranslationLangPair("en", "de")),
            prefs.TRANSLATION_PLUGIN_LANG_PAIR.value,
        )
        assertEquals(mapOf("lua_a" to "GOOGLE_FREE", "lua_b" to "GEMINI"), prefs.TRANSLATION_PLUGIN_PROVIDER.value)
        assertEquals(mapOf("lua_a" to true), prefs.TRANSLATION_PLUGIN_MLKIT_TITLES.value)
        assertEquals(mapOf("lua_a" to "FULL", "lua_b" to "STANDARD"), prefs.TRANSLATION_PLUGIN_SCOPE.value)
        assertEquals(
            mapOf("lua_a" to "Переведи в стиле классики", "lua_b" to "Кратко и по делу"),
            prefs.TRANSLATION_PLUGIN_PROMPTS.value,
        )
    }

    @Test
    fun `failure - one corrupted entry is skipped, other four keys restore intact`() {
        val settings = JSONObject().apply {
            put("TRANSLATION_PLUGIN_ENABLED_MAP", JSONObject().apply {
                put("lua_a", true)
                put("lua_b", false)
            })
            put("TRANSLATION_PLUGIN_LANG_PAIR", JSONObject().apply {
                put("lua_a", JSONObject().apply {
                    put("source", "zh")
                    put("target", "ru")
                })
                put("lua_b", "corrupted-not-an-object")
            })
            put("TRANSLATION_PLUGIN_PROVIDER", JSONObject().apply {
                put("lua_a", "GOOGLE_FREE")
                put("lua_b", "GEMINI")
            })
            put("TRANSLATION_PLUGIN_MLKIT_TITLES", JSONObject().apply {
                put("lua_a", true)
            })
            put("TRANSLATION_PLUGIN_SCOPE", JSONObject().apply {
                put("lua_a", "FULL")
                put("lua_b", "STANDARD")
            })
            put("TRANSLATION_PLUGIN_PROMPTS", JSONObject().apply {
                put("lua_a", "Переведи в стиле классики")
                put("lua_b", "Кратко и по делу")
            })
        }

        SettingsBackupCodec.decodeAndMerge(settings, prefs)

        assertEquals(
            mapOf("lua_a" to TranslationLangPair("zh", "ru")),
            prefs.TRANSLATION_PLUGIN_LANG_PAIR.value,
        )
        assertEquals(mapOf("lua_a" to true, "lua_b" to false), prefs.TRANSLATION_PLUGIN_ENABLED_MAP.value)
        assertEquals(mapOf("lua_a" to "GOOGLE_FREE", "lua_b" to "GEMINI"), prefs.TRANSLATION_PLUGIN_PROVIDER.value)
        assertEquals(mapOf("lua_a" to true), prefs.TRANSLATION_PLUGIN_MLKIT_TITLES.value)
        assertEquals(mapOf("lua_a" to "FULL", "lua_b" to "STANDARD"), prefs.TRANSLATION_PLUGIN_SCOPE.value)
        assertEquals(
            mapOf("lua_a" to "Переведи в стиле классики", "lua_b" to "Кратко и по делу"),
            prefs.TRANSLATION_PLUGIN_PROMPTS.value,
        )
    }

    @Test
    fun `failure - corrupted provider entry is skipped, enabled and pair still restore`() {
        val settings = JSONObject().apply {
            put("TRANSLATION_PLUGIN_ENABLED_MAP", JSONObject().apply {
                put("lua_a", true)
            })
            put("TRANSLATION_PLUGIN_LANG_PAIR", JSONObject().apply {
                put("lua_a", JSONObject().apply {
                    put("source", "zh")
                    put("target", "ru")
                })
            })
            put("TRANSLATION_PLUGIN_PROVIDER", JSONObject().apply {
                put("lua_a", "GOOGLE_FREE")
                put("lua_b", org.json.JSONArray(listOf("GEMINI", "OPENAI")))
            })
            put("TRANSLATION_PLUGIN_SCOPE", JSONObject().apply {
                put("lua_a", "FULL")
            })
            put("TRANSLATION_PLUGIN_PROMPTS", JSONObject().apply {
                put("lua_a", "Переведи в стиле классики")
            })
        }

        SettingsBackupCodec.decodeAndMerge(settings, prefs)

        assertEquals(mapOf("lua_a" to "GOOGLE_FREE"), prefs.TRANSLATION_PLUGIN_PROVIDER.value)
        assertEquals(mapOf("lua_a" to true), prefs.TRANSLATION_PLUGIN_ENABLED_MAP.value)
        assertEquals(mapOf("lua_a" to TranslationLangPair("zh", "ru")), prefs.TRANSLATION_PLUGIN_LANG_PAIR.value)
        assertEquals(mapOf("lua_a" to "FULL"), prefs.TRANSLATION_PLUGIN_SCOPE.value)
        assertEquals(mapOf("lua_a" to "Переведи в стиле классики"), prefs.TRANSLATION_PLUGIN_PROMPTS.value)
    }

    @Test
    fun `round-trip TRANSLATION_BOOK_ENABLED_MAP`() {
        val bookEnabled = mapOf(
            "https://example.com/book/1" to true,
            "https://example.com/book/2" to false,
            "https://another.com/novel/x" to true,
        )
        prefs.TRANSLATION_BOOK_ENABLED_MAP.value = bookEnabled

        val json = SettingsBackupCodec.encodeToJson(prefs)
        prefs.TRANSLATION_BOOK_ENABLED_MAP.value = emptyMap()

        SettingsBackupCodec.decodeAndMerge(json, prefs)

        assertEquals(bookEnabled, prefs.TRANSLATION_BOOK_ENABLED_MAP.value)
        assertEquals(true, prefs.TRANSLATION_BOOK_ENABLED_MAP.value["https://example.com/book/1"])
        assertEquals(false, prefs.TRANSLATION_BOOK_ENABLED_MAP.value["https://example.com/book/2"])
        assertEquals(true, prefs.TRANSLATION_BOOK_ENABLED_MAP.value["https://another.com/novel/x"])
    }
}
