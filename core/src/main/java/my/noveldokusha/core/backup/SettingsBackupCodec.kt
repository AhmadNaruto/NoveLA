package my.noveldokusha.core.backup

import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.appPreferences.NovelPromptData
import my.noveldokusha.core.appPreferences.TranslationLangPair
import my.noveldokusha.core.models.RegexRule
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Shared JSON encoder/decoder for `settings.json` inside backup archives,
 * used by backup creation, auto-backup worker, restore service, and unit tests.
 */
object SettingsBackupCodec {

    fun encodeToJson(appPreferences: AppPreferences): JSONObject = JSONObject().apply {
        put("TRANSLATION_GOOGLE_PA_API_KEYS", appPreferences.TRANSLATION_GOOGLE_PA_API_KEYS.value)
        put("TRANSLATION_GEMINI_API_KEY", appPreferences.TRANSLATION_GEMINI_API_KEY.value)
        put("TRANSLATION_GEMINI_MODEL", appPreferences.TRANSLATION_GEMINI_MODEL.value)
        put("TRANSLATION_OPENAI_BASE_URL", appPreferences.TRANSLATION_OPENAI_BASE_URL.value)
        put("TRANSLATION_OPENAI_API_KEYS", appPreferences.TRANSLATION_OPENAI_API_KEYS.value)
        put("TRANSLATION_OPENAI_MODEL", appPreferences.TRANSLATION_OPENAI_MODEL.value)
        put("LIBRARY_CUSTOM_CATEGORIES", JSONArray(appPreferences.LIBRARY_CUSTOM_CATEGORIES.value))
        put("TRANSLATION_ACTIVE_SYSTEM_PROMPT", appPreferences.TRANSLATION_ACTIVE_SYSTEM_PROMPT.value)
        put("TRANSLATION_PROMPT_PRESETS", JSONArray(
            appPreferences.TRANSLATION_PROMPT_PRESETS.value.map { (name, prompt) ->
                JSONObject().apply {
                    put("name", name)
                    put("prompt", prompt)
                }
            }
        ))
        put("TRANSLATION_NOVEL_PROMPTS", JSONObject().apply {
            appPreferences.TRANSLATION_NOVEL_PROMPTS.value.forEach { (url, data) ->
                put(url, JSONObject().apply {
                    put("title", data.title)
                    put("prompt", data.prompt)
                    put("appendMode", data.appendMode)
                })
            }
        })
        put("TRANSLATION_BOOK_LANG_PAIR", JSONObject().apply {
            appPreferences.TRANSLATION_BOOK_LANG_PAIR.value.forEach { (url, pair) ->
                put(url, JSONObject().apply {
                    put("source", pair.source)
                    put("target", pair.target)
                })
            }
        })
        put("TRANSLATION_BOOK_ENABLED_MAP", JSONObject().apply {
            appPreferences.TRANSLATION_BOOK_ENABLED_MAP.value.forEach { (url, enabled) ->
                put(url, enabled)
            }
        })
        put("TRANSLATION_PLUGIN_ENABLED_MAP", JSONObject().apply {
            appPreferences.TRANSLATION_PLUGIN_ENABLED_MAP.value.forEach { (id, enabled) ->
                put(id, enabled)
            }
        })
        put("TRANSLATION_PLUGIN_LANG_PAIR", JSONObject().apply {
            appPreferences.TRANSLATION_PLUGIN_LANG_PAIR.value.forEach { (id, pair) ->
                put(id, JSONObject().apply {
                    put("source", pair.source)
                    put("target", pair.target)
                })
            }
        })
        put("TRANSLATION_PLUGIN_PROVIDER", JSONObject().apply {
            appPreferences.TRANSLATION_PLUGIN_PROVIDER.value.forEach { (id, provider) ->
                put(id, provider)
            }
        })
        put("TRANSLATION_PLUGIN_MLKIT_TITLES", JSONObject().apply {
            appPreferences.TRANSLATION_PLUGIN_MLKIT_TITLES.value.forEach { (id, enabled) ->
                put(id, enabled)
            }
        })
        put("TRANSLATION_PLUGIN_SCOPE", JSONObject().apply {
            appPreferences.TRANSLATION_PLUGIN_SCOPE.value.forEach { (id, scope) ->
                put(id, scope)
            }
        })
        put("TRANSLATION_PLUGIN_PROMPTS", JSONObject().apply {
            appPreferences.TRANSLATION_PLUGIN_PROMPTS.value.forEach { (id, prompt) ->
                put(id, prompt)
            }
        })
        put("TRANSLATION_FAVORITE_LANGUAGES", JSONArray(appPreferences.TRANSLATION_FAVORITE_LANGUAGES.value))
        put("TRANSLATION_RECENT_PAIRS", JSONArray(
            appPreferences.TRANSLATION_RECENT_PAIRS.value.map { pair ->
                JSONObject().apply {
                    put("source", pair.source)
                    put("target", pair.target)
                }
            }
        ))
        put("TRANSLATION_GLOBAL_MODE", appPreferences.TRANSLATION_GLOBAL_MODE.value)
        put("GLOBAL_TRANSLATION_ENABLED", appPreferences.GLOBAL_TRANSLATION_ENABLED.value)
        put("GLOBAL_TRANSLATION_PREFERRED_SOURCE", appPreferences.GLOBAL_TRANSLATION_PREFERRED_SOURCE.value)
        put("GLOBAL_TRANSLATION_PREFERRED_TARGET", appPreferences.GLOBAL_TRANSLATION_PREFERRED_TARGET.value)
        put("USER_REGEX_CLEANUP_RULES", encodeRegexRules(appPreferences.USER_REGEX_CLEANUP_RULES.value))
        put("USER_REGEX_CLEANUP_RULES_PER_NOVEL", JSONObject().apply {
            appPreferences.USER_REGEX_CLEANUP_RULES_PER_NOVEL.value.forEach { (url, rules) ->
                put(url, encodeRegexRules(rules))
            }
        })
    }

    fun decodeAndMerge(settingsJson: JSONObject, appPreferences: AppPreferences) {
        mergeApiKeyLines(
            settingsJson = settingsJson,
            key = "TRANSLATION_GOOGLE_PA_API_KEYS",
            current = appPreferences.TRANSLATION_GOOGLE_PA_API_KEYS.value,
            update = { appPreferences.TRANSLATION_GOOGLE_PA_API_KEYS.value = it },
        )

        restoreNonEmptyString(settingsJson, "TRANSLATION_GEMINI_API_KEY") {
            appPreferences.TRANSLATION_GEMINI_API_KEY.value = it
        }
        restoreNonEmptyString(settingsJson, "TRANSLATION_GEMINI_MODEL") {
            appPreferences.TRANSLATION_GEMINI_MODEL.value = it
        }
        restoreNonEmptyString(settingsJson, "TRANSLATION_OPENAI_BASE_URL") {
            appPreferences.TRANSLATION_OPENAI_BASE_URL.value = it
        }

        mergeApiKeyLines(
            settingsJson = settingsJson,
            key = "TRANSLATION_OPENAI_API_KEYS",
            current = appPreferences.TRANSLATION_OPENAI_API_KEYS.value,
            update = { appPreferences.TRANSLATION_OPENAI_API_KEYS.value = it },
        )

        restoreNonEmptyString(settingsJson, "TRANSLATION_OPENAI_MODEL") {
            appPreferences.TRANSLATION_OPENAI_MODEL.value = it
        }

        if (settingsJson.has("LIBRARY_CUSTOM_CATEGORIES")) {
            val categoriesArray = settingsJson.getJSONArray("LIBRARY_CUSTOM_CATEGORIES")
            appPreferences.LIBRARY_CUSTOM_CATEGORIES.value =
                (0 until categoriesArray.length()).map { categoriesArray.getString(it) }
        }

        restoreNonEmptyString(settingsJson, "TRANSLATION_ACTIVE_SYSTEM_PROMPT") {
            appPreferences.TRANSLATION_ACTIVE_SYSTEM_PROMPT.value = it
        }

        if (settingsJson.has("TRANSLATION_PROMPT_PRESETS")) {
            val presetsArray = settingsJson.getJSONArray("TRANSLATION_PROMPT_PRESETS")
            appPreferences.TRANSLATION_PROMPT_PRESETS.value = (0 until presetsArray.length()).map { i ->
                val obj = presetsArray.getJSONObject(i)
                obj.getString("name") to obj.getString("prompt")
            }
        }

        if (settingsJson.has("TRANSLATION_NOVEL_PROMPTS")) {
            val promptsObj = settingsJson.getJSONObject("TRANSLATION_NOVEL_PROMPTS")
            val promptsMap = mutableMapOf<String, NovelPromptData>()
            for (key in promptsObj.keys()) {
                val value = promptsObj.get(key)
                promptsMap[key] = when (value) {
                    is String -> NovelPromptData(prompt = value)
                    is JSONObject -> NovelPromptData(
                        title = value.optString("title", ""),
                        prompt = value.optString("prompt", ""),
                        appendMode = value.optBoolean("appendMode", false),
                    )
                    else -> NovelPromptData(prompt = value.toString())
                }
            }
            appPreferences.TRANSLATION_NOVEL_PROMPTS.value = promptsMap
        }

        decodeLangPairMap(settingsJson, "TRANSLATION_BOOK_LANG_PAIR")?.let {
            appPreferences.TRANSLATION_BOOK_LANG_PAIR.value = it
        }
        decodeBooleanMap(settingsJson, "TRANSLATION_BOOK_ENABLED_MAP")?.let {
            appPreferences.TRANSLATION_BOOK_ENABLED_MAP.value = it
        }
        decodeBooleanMap(settingsJson, "TRANSLATION_PLUGIN_ENABLED_MAP")?.let {
            appPreferences.TRANSLATION_PLUGIN_ENABLED_MAP.value = it
        }
        decodeLangPairMap(settingsJson, "TRANSLATION_PLUGIN_LANG_PAIR")?.let {
            appPreferences.TRANSLATION_PLUGIN_LANG_PAIR.value = it
        }
        decodeStringMap(settingsJson, "TRANSLATION_PLUGIN_PROVIDER")?.let {
            appPreferences.TRANSLATION_PLUGIN_PROVIDER.value = it
        }
        decodeBooleanMap(settingsJson, "TRANSLATION_PLUGIN_MLKIT_TITLES")?.let {
            appPreferences.TRANSLATION_PLUGIN_MLKIT_TITLES.value = it
        }
        decodeStringMap(settingsJson, "TRANSLATION_PLUGIN_SCOPE")?.let {
            appPreferences.TRANSLATION_PLUGIN_SCOPE.value = it
        }
        decodeStringMap(settingsJson, "TRANSLATION_PLUGIN_PROMPTS")?.let {
            appPreferences.TRANSLATION_PLUGIN_PROMPTS.value = it
        }

        if (settingsJson.has("TRANSLATION_FAVORITE_LANGUAGES")) {
            val favArray = settingsJson.getJSONArray("TRANSLATION_FAVORITE_LANGUAGES")
            appPreferences.TRANSLATION_FAVORITE_LANGUAGES.value =
                (0 until favArray.length()).map { favArray.getString(it) }
        }

        if (settingsJson.has("TRANSLATION_RECENT_PAIRS")) {
            val pairsArray = settingsJson.getJSONArray("TRANSLATION_RECENT_PAIRS")
            appPreferences.TRANSLATION_RECENT_PAIRS.value = (0 until pairsArray.length()).map { i ->
                val obj = pairsArray.getJSONObject(i)
                TranslationLangPair(
                    source = obj.optString("source", ""),
                    target = obj.optString("target", ""),
                )
            }
        }

        if (settingsJson.has("TRANSLATION_GLOBAL_MODE")) {
            appPreferences.TRANSLATION_GLOBAL_MODE.value = settingsJson.getBoolean("TRANSLATION_GLOBAL_MODE")
        }
        if (settingsJson.has("GLOBAL_TRANSLATION_ENABLED")) {
            appPreferences.GLOBAL_TRANSLATION_ENABLED.value = settingsJson.getBoolean("GLOBAL_TRANSLATION_ENABLED")
        }
        if (settingsJson.has("GLOBAL_TRANSLATION_PREFERRED_SOURCE")) {
            appPreferences.GLOBAL_TRANSLATION_PREFERRED_SOURCE.value =
                settingsJson.getString("GLOBAL_TRANSLATION_PREFERRED_SOURCE")
        }
        if (settingsJson.has("GLOBAL_TRANSLATION_PREFERRED_TARGET")) {
            appPreferences.GLOBAL_TRANSLATION_PREFERRED_TARGET.value =
                settingsJson.getString("GLOBAL_TRANSLATION_PREFERRED_TARGET")
        }

        if (settingsJson.has("USER_REGEX_CLEANUP_RULES")) {
            appPreferences.USER_REGEX_CLEANUP_RULES.value =
                decodeRegexRules(settingsJson.getJSONArray("USER_REGEX_CLEANUP_RULES"))
        }

        if (settingsJson.has("USER_REGEX_CLEANUP_RULES_PER_NOVEL")) {
            val novelObj = settingsJson.getJSONObject("USER_REGEX_CLEANUP_RULES_PER_NOVEL")
            val novelMap = mutableMapOf<String, List<RegexRule>>()
            for (key in novelObj.keys()) {
                novelMap[key] = decodeRegexRules(novelObj.getJSONArray(key))
            }
            appPreferences.USER_REGEX_CLEANUP_RULES_PER_NOVEL.value = novelMap
        }

        Timber.d("SettingsBackupCodec: Settings merge completed")
    }

    private fun mergeApiKeyLines(
        settingsJson: JSONObject,
        key: String,
        current: String,
        update: (String) -> Unit,
    ) {
        if (!settingsJson.has(key)) return
        val backupValue = settingsJson.getString(key)
        if (backupValue.isEmpty()) return
        val currentLines = current
            .split("\n", "\r\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableSet()
        val backupLines = backupValue
            .split("\n", "\r\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        currentLines.addAll(backupLines)
        update(currentLines.joinToString("\n"))
    }

    private inline fun restoreNonEmptyString(
        settingsJson: JSONObject,
        key: String,
        apply: (String) -> Unit,
    ) {
        if (!settingsJson.has(key)) return
        val value = settingsJson.getString(key)
        if (value.isNotEmpty()) apply(value)
    }

    private fun decodeBooleanMap(settingsJson: JSONObject, key: String): Map<String, Boolean>? {
        if (!settingsJson.has(key)) return null
        val obj = settingsJson.getJSONObject(key)
        val result = mutableMapOf<String, Boolean>()
        for (entryKey in obj.keys()) {
            val value = obj.get(entryKey)
            if (value is Boolean) result[entryKey] = value
        }
        return result
    }

    private fun decodeStringMap(settingsJson: JSONObject, key: String): Map<String, String>? {
        if (!settingsJson.has(key)) return null
        val obj = settingsJson.getJSONObject(key)
        val result = mutableMapOf<String, String>()
        for (entryKey in obj.keys()) {
            val value = obj.get(entryKey)
            if (value is String) result[entryKey] = value
        }
        return result
    }

    private fun decodeLangPairMap(settingsJson: JSONObject, key: String): Map<String, TranslationLangPair>? {
        if (!settingsJson.has(key)) return null
        val obj = settingsJson.getJSONObject(key)
        val result = mutableMapOf<String, TranslationLangPair>()
        for (entryKey in obj.keys()) {
            val value = obj.get(entryKey)
            if (value is JSONObject) {
                result[entryKey] = TranslationLangPair(
                    source = value.optString("source", ""),
                    target = value.optString("target", ""),
                )
            }
        }
        return result
    }

    private fun encodeRegexRules(rules: List<RegexRule>): JSONArray = JSONArray(
        rules.map { rule ->
            JSONObject().apply {
                put("pattern", rule.pattern)
                put("replacement", rule.replacement)
                put("isEnabled", rule.isEnabled)
                put("description", rule.description)
                put("wholeWordsOnly", rule.wholeWordsOnly)
            }
        }
    )

    private fun decodeRegexRules(array: JSONArray): List<RegexRule> =
        (0 until array.length()).map { i ->
            val obj = array.getJSONObject(i)
            RegexRule(
                pattern = obj.getString("pattern"),
                replacement = obj.optString("replacement", ""),
                isEnabled = obj.optBoolean("isEnabled", true),
                description = obj.optString("description", ""),
                wholeWordsOnly = obj.optBoolean("wholeWordsOnly", false),
            )
        }
}
