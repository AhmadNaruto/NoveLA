package my.noveldokusha.core.appPreferences

import my.noveldokusha.core.models.RegexRule
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Focused Hilt-injectable preference holders backed by [AppPreferences] so consumers
 * can depend on narrow configuration surfaces rather than the entire god object.
 */

@Singleton
class ReaderPreferences @Inject constructor(
    private val prefs: AppPreferences,
) {
    val fontSize get() = prefs.READER_FONT_SIZE
    val fontFamily get() = prefs.READER_FONT_FAMILY
    val lineHeight get() = prefs.READER_LINE_HEIGHT
    val paragraphSpacing get() = prefs.READER_PARAGRAPH_SPACING
    val letterSpacing get() = prefs.READER_LETTER_SPACING
    val textColor get() = prefs.READER_TEXT_COLOR
    val backgroundImage get() = prefs.READER_BACKGROUND_IMAGE
    val textJustify get() = prefs.READER_TEXT_JUSTIFY
    val textHyphenation get() = prefs.READER_TEXT_HYPHENATION
    val paragraphIndent get() = prefs.READER_PARAGRAPH_INDENT
    val paragraphFirstLetterBold get() = prefs.READER_PARAGRAPH_FIRST_LETTER_BOLD
    val sentenceSplitting get() = prefs.READER_SENTENCE_SPLITTING
    val textBold get() = prefs.READER_TEXT_BOLD
    val textItalic get() = prefs.READER_TEXT_ITALIC
    val textUnderline get() = prefs.READER_TEXT_UNDERLINE
    val textShadow get() = prefs.READER_TEXT_SHADOW
    val textSmooth get() = prefs.READER_TEXT_SMOOTH
    val marginLeft get() = prefs.READER_MARGIN_LEFT
    val marginRight get() = prefs.READER_MARGIN_RIGHT
    val marginTop get() = prefs.READER_MARGIN_TOP
    val marginBottom get() = prefs.READER_MARGIN_BOTTOM
    val selectableText get() = prefs.READER_SELECTABLE_TEXT
    val keepScreenOn get() = prefs.READER_KEEP_SCREEN_ON
    val fullScreen get() = prefs.READER_FULL_SCREEN
    val singleTapToOpenSettings get() = prefs.READER_SINGLE_TAP_TO_OPEN_SETTINGS
    val autoscrollEnabled get() = prefs.READER_AUTOSCROLL_ENABLED
    val autoscrollSpeed get() = prefs.READER_AUTOSCROLL_SPEED
    val manualHighlightEnabled get() = prefs.MANUAL_HIGHLIGHT_ENABLED
    val manualHighlightPosX get() = prefs.MANUAL_HIGHLIGHT_POS_X
    val manualHighlightPosY get() = prefs.MANUAL_HIGHLIGHT_POS_Y
    val globalRegexRules get() = prefs.USER_REGEX_CLEANUP_RULES
    val perNovelRegexRules get() = prefs.USER_REGEX_CLEANUP_RULES_PER_NOVEL

    fun effectiveRegexRules(bookUrl: String): List<RegexRule> = prefs.effectiveRegexRules(bookUrl)
}

@Singleton
class TranslationPreferences @Inject constructor(
    private val prefs: AppPreferences,
) {
    val globalTranslationEnabled get() = prefs.GLOBAL_TRANSLATION_ENABLED
    val globalMode get() = prefs.TRANSLATION_GLOBAL_MODE
    val preferredSource get() = prefs.GLOBAL_TRANSLATION_PREFERRED_SOURCE
    val preferredTarget get() = prefs.GLOBAL_TRANSLATION_PREFERRED_TARGET
    val bookLangPair get() = prefs.TRANSLATION_BOOK_LANG_PAIR
    val bookEnabledMap get() = prefs.TRANSLATION_BOOK_ENABLED_MAP
    val favoriteLanguages get() = prefs.TRANSLATION_FAVORITE_LANGUAGES
    val recentPairs get() = prefs.TRANSLATION_RECENT_PAIRS
    val pluginEnabledMap get() = prefs.TRANSLATION_PLUGIN_ENABLED_MAP
    val pluginLangPair get() = prefs.TRANSLATION_PLUGIN_LANG_PAIR
    val pluginProvider get() = prefs.TRANSLATION_PLUGIN_PROVIDER
    val pluginMlKitTitles get() = prefs.TRANSLATION_PLUGIN_MLKIT_TITLES
    val pluginScope get() = prefs.TRANSLATION_PLUGIN_SCOPE
    val pluginPrompts get() = prefs.TRANSLATION_PLUGIN_PROMPTS
    val pluginHideLibrary get() = prefs.TRANSLATION_PLUGIN_HIDE_LIBRARY
    val pluginHideHistory get() = prefs.TRANSLATION_PLUGIN_HIDE_HISTORY
    val pluginHideCatalog get() = prefs.TRANSLATION_PLUGIN_HIDE_CATALOG
    val pluginHideSearch get() = prefs.TRANSLATION_PLUGIN_HIDE_SEARCH
    val geminiApiKey get() = prefs.TRANSLATION_GEMINI_API_KEY
    val geminiModel get() = prefs.TRANSLATION_GEMINI_MODEL
    val preferOnline get() = prefs.TRANSLATION_PREFER_ONLINE
    val provider get() = prefs.TRANSLATION_PROVIDER
    val googlePaApiKeys get() = prefs.TRANSLATION_GOOGLE_PA_API_KEYS
    val googlePaCachedKey get() = prefs.TRANSLATION_GOOGLE_PA_CACHED_KEY
    val googlePaKeyLastChecked get() = prefs.TRANSLATION_GOOGLE_PA_KEY_LAST_CHECKED
    val openaiBaseUrl get() = prefs.TRANSLATION_OPENAI_BASE_URL
    val openaiApiKeys get() = prefs.TRANSLATION_OPENAI_API_KEYS
    val openaiModel get() = prefs.TRANSLATION_OPENAI_MODEL
    val activeSystemPrompt get() = prefs.TRANSLATION_ACTIVE_SYSTEM_PROMPT
    val promptPresets get() = prefs.TRANSLATION_PROMPT_PRESETS
    val promptUseEnglishLocale get() = prefs.TRANSLATION_PROMPT_USE_ENGLISH_LOCALE
    val novelPrompts get() = prefs.TRANSLATION_NOVEL_PROMPTS
    val parallelEnabled get() = prefs.TRANSLATION_PARALLEL_ENABLED
    val parallelOrder get() = prefs.TRANSLATION_PARALLEL_ORDER
    val batchSize get() = prefs.TRANSLATION_BATCH_SIZE
    val maxOutputTokens get() = prefs.TRANSLATION_MAX_OUTPUT_TOKENS
}

@Singleton
class NetworkPreferences @Inject constructor(
    private val prefs: AppPreferences,
) {
    val scraperUserAgent get() = prefs.SCRAPER_USER_AGENT
    val cloudflareBypassEnabled get() = prefs.CLOUDFLARE_BYPASS_ENABLED
    val ipv4Only get() = prefs.NETWORK_IPV4_ONLY
    val dohMode get() = prefs.NETWORK_DOH_MODE
    val cloudflareChallengeTimeoutSeconds get() = prefs.CLOUDFLARE_CHALLENGE_TIMEOUT_SECONDS
    val massAddDelayMs get() = prefs.MASS_ADD_DELAY_MS
    val downloadDelayMs get() = prefs.DOWNLOAD_DELAY_MS
}

@Singleton
class LibraryPreferences @Inject constructor(
    private val prefs: AppPreferences,
) {
    val filterRead get() = prefs.LIBRARY_FILTER_READ
    val sortConfig get() = prefs.LIBRARY_SORT_CONFIG
    val listLayoutMode get() = prefs.BOOKS_LIST_LAYOUT_MODE
    val gridColumns get() = prefs.BOOKS_GRID_COLUMNS
    val sourceStripPosition get() = prefs.LIBRARY_SOURCE_STRIP_POSITION
    val selectedCategories get() = prefs.LIBRARY_SELECTED_CATEGORIES
    val selectedGenres get() = prefs.LIBRARY_SELECTED_GENRES
    val selectedSources get() = prefs.LIBRARY_SELECTED_SOURCES
    val customCategories get() = prefs.LIBRARY_CUSTOM_CATEGORIES
    val autoUpdateEnabled get() = prefs.GLOBAL_APP_AUTOMATIC_LIBRARY_UPDATES_ENABLED
    val autoUpdateIntervalHours get() = prefs.GLOBAL_APP_AUTOMATIC_LIBRARY_UPDATES_INTERVAL_HOURS
    val autoUpdateLastTimestamp get() = prefs.GLOBAL_APP_AUTOMATIC_LIBRARY_UPDATES_LAST_TIMESTAMP
}

@Singleton
class BackupPreferences @Inject constructor(
    private val prefs: AppPreferences,
) {
    val autoEnabled get() = prefs.BACKUP_AUTO_ENABLED
    val autoDirectoryUri get() = prefs.BACKUP_AUTO_DIRECTORY_URI
    val autoMaxCount get() = prefs.BACKUP_AUTO_MAX_COUNT
    val autoIntervalMinutes get() = prefs.BACKUP_AUTO_INTERVAL_MINUTES
    val autoIncludeImages get() = prefs.BACKUP_AUTO_INCLUDE_IMAGES
    val autoIncludeSettings get() = prefs.BACKUP_AUTO_INCLUDE_SETTINGS
    val autoIncludePlugins get() = prefs.BACKUP_AUTO_INCLUDE_PLUGINS
    val autoLastTimestamp get() = prefs.BACKUP_AUTO_LAST_TIMESTAMP
}
