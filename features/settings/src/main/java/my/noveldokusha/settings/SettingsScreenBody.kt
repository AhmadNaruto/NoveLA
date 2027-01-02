package my.noveldokusha.settings

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.BorderStroke

import my.noveldokusha.coreui.theme.AppTheme
import my.noveldokusha.coreui.theme.DarkMode
import my.noveldokusha.coreui.theme.InternalTheme
import my.noveldokusha.coreui.theme.PreviewThemes
import my.noveldokusha.core.appPreferences.AppLanguage
import my.noveldokusha.core.appPreferences.AppLanguageProvider
import my.noveldokusha.core.appPreferences.NovelPromptData
import my.noveldokusha.settings.sections.AppUpdates
import my.noveldokusha.settings.sections.LibraryAutoUpdate
import my.noveldokusha.settings.sections.SettingsBackup
import my.noveldokusha.settings.sections.SettingsData
import my.noveldokusha.settings.sections.SettingsGeminiTranslation
import my.noveldokusha.settings.sections.SettingsLanguage
import my.noveldokusha.settings.sections.SettingsNovelPromptsDialog
import my.noveldokusha.settings.sections.SettingsNetwork
import my.noveldokusha.settings.sections.SettingsTheme
import my.noveldokusha.settings.sections.SettingsRegexCleanup
import my.noveldokusha.settings.sections.SettingsSupport
import my.noveldokusha.settings.sections.SettingsAbout
import my.noveldokusha.settings.sections.SettingsLogsDialog
import my.noveldokusha.strings.R

@Composable
internal fun SettingsScreenBody(
    state: SettingsScreenState,
    modifier: Modifier = Modifier,
    onRefreshSizes: () -> Unit,
    onAppThemeSelected: (AppTheme) -> Unit,
    onDarkModeSelected: (DarkMode) -> Unit,
    onRequestCleanDatabase: () -> Unit,
    onRequestCleanImageFolder: () -> Unit,
    onRequestCleanNovelCache: () -> Unit,
    onConfirmClean: () -> Unit,
    onDismissClean: () -> Unit,
    onMassAddDelayChange: (Long) -> Unit,
    onDownloadDelayChange: (Long) -> Unit,
    onClearNetworkCache: () -> Unit = {},
    onBackupData: () -> Unit,
    onRestoreData: () -> Unit,
    onCheckForUpdatesManual: () -> Unit,
    onGeminiApiKeyChange: (String) -> Unit,
    onGeminiModelChange: (String) -> Unit,
    onTranslationProviderChange: (String) -> Unit,
    onTranslationGlobalModeChange: (Boolean) -> Unit,
    onGooglePaApiKeysChange: (String) -> Unit,
    onOpenAiBaseUrlChange: (String) -> Unit,
    onOpenAiApiKeysChange: (String) -> Unit,
    onOpenAiModelChange: (String) -> Unit,
    onActiveSystemPromptChange: (String) -> Unit,
    onPromptUseEnglishLocaleChange: (Boolean) -> Unit,
    onSavePreset: (name: String, prompt: String) -> Unit,
    onDeletePreset: (name: String) -> Unit,
    onLlmBatchSizeChange: (Int) -> Unit,
    onLlmMaxOutputTokensChange: (Int) -> Unit,
    onLanguageChange: (AppLanguage) -> Unit,
    onNavigateToRegexCleanup: () -> Unit,
    onDeleteNovelPrompt: (String) -> Unit,
    // Auto Backup
    onAutoBackupEnabledChange: (Boolean) -> Unit,
    onAutoBackupSelectDirectory: () -> Unit,
    onAutoBackupMaxCountChange: (Int) -> Unit,
    onAutoBackupIntervalMinutesChange: (Long) -> Unit,
    onAutoBackupIncludeImagesChange: (Boolean) -> Unit,
    onAutoBackupIncludeSettingsChange: (Boolean) -> Unit,
    onAutoBackupIncludePluginsChange: (Boolean) -> Unit,
    onViewLogs: () -> Unit = {},
    onDismissLogs: () -> Unit = {},
    onRefreshLogs: () -> Unit = {},
    onCopyLogs: (Int) -> Unit = {},
    onExportLogs: () -> Unit = {},
    onRequestCleanLogs: () -> Unit = {},
) {
    // Refresh size displays every time the user navigates to this screen
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                onRefreshSizes()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val showNovelPromptsDialog = remember { mutableStateOf(false) }
    val context = LocalContext.current

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "language_and_theme", contentType = "settings_section") {
            val currentLanguageObj = remember(state.currentLanguage.value) {
                AppLanguageProvider.fromCode(state.currentLanguage.value)
                    ?: AppLanguageProvider.supportedLanguages.first()
            }
            SettingsSectionCard {
                SettingsLanguage(
                    currentLanguage = currentLanguageObj,
                    onLanguageChange = onLanguageChange,
                )
                SettingsTheme(
                    currentAppTheme = state.currentAppTheme.value,
                    currentDarkMode = state.currentDarkMode.value,
                    onAppThemeChange = onAppThemeSelected,
                    onDarkModeChange = onDarkModeSelected,
                )
            }
        }

        item(key = "data", contentType = "settings_section") {
            SettingsSectionCard {
                SettingsData(
                    databaseSize = state.databaseSize.value,
                    imagesFolderSize = state.imageFolderSize.value,
                    novelCacheSize = state.novelCacheSize.value,
                    isCleaningDatabase = state.isCleaningDatabase.value,
                    isCleaningImages = state.isCleaningImages.value,
                    isCleaningNovelCache = state.isCleaningNovelCache.value,
                    onRequestCleanDatabase = onRequestCleanDatabase,
                    onRequestCleanImageFolder = onRequestCleanImageFolder,
                    onRequestCleanNovelCache = onRequestCleanNovelCache,
                )
            }
        }

        item(key = "network", contentType = "settings_section") {
            SettingsSectionCard {
                SettingsNetwork(
                    context = context,
                    scraperUserAgent = state.scraperUserAgent,
                    cloudflareBypassEnabled = state.cloudflareBypassEnabled,
                    cloudflareChallengeTimeoutSeconds = state.cloudflareChallengeTimeoutSeconds,
                    ipv4Only = state.ipv4Only,
                    dohMode = state.dohMode,
                    massAddDelayMs = state.massAddDelayMs,
                    onMassAddDelayChange = onMassAddDelayChange,
                    downloadDelayMs = state.downloadDelayMs,
                    onDownloadDelayChange = onDownloadDelayChange,
                    onClearNetworkCache = onClearNetworkCache,
                )
            }
        }

        item(key = "backup", contentType = "settings_section") {
            SettingsSectionCard {
                SettingsBackup(
                    onBackupData = onBackupData,
                    onRestoreData = onRestoreData,
                    autoBackupEnabled = state.autoBackupEnabled.value,
                    onAutoBackupEnabledChange = onAutoBackupEnabledChange,
                    autoBackupDirectoryUri = state.autoBackupDirectoryUri.value,
                    autoBackupDirectoryDisplayName = state.autoBackupDirectoryDisplayName.value,
                    onAutoBackupSelectDirectory = onAutoBackupSelectDirectory,
                    autoBackupMaxCount = state.autoBackupMaxCount.value,
                    onAutoBackupMaxCountChange = onAutoBackupMaxCountChange,
                    autoBackupIntervalMinutes = state.autoBackupIntervalMinutes.value,
                    onAutoBackupIntervalMinutesChange = onAutoBackupIntervalMinutesChange,
                    autoBackupIncludeImages = state.autoBackupIncludeImages.value,
                    onAutoBackupIncludeImagesChange = onAutoBackupIncludeImagesChange,
                    autoBackupIncludeSettings = state.autoBackupIncludeSettings.value,
                    onAutoBackupIncludeSettingsChange = onAutoBackupIncludeSettingsChange,
                    autoBackupIncludePlugins = state.autoBackupIncludePlugins.value,
                    onAutoBackupIncludePluginsChange = onAutoBackupIncludePluginsChange,
                    autoBackupLastTimestamp = state.autoBackupLastTimestamp.value,
                )
            }
        }

        item(key = "translation_and_cleanup", contentType = "settings_section") {
            SettingsSectionCard {
                SettingsGeminiTranslation(
                    translationProvider = state.translationProvider.value,
                    onTranslationProviderChange = onTranslationProviderChange,
                    translationGlobalMode = state.translationGlobalMode.value,
                    onTranslationGlobalModeChange = onTranslationGlobalModeChange,
                    hasGlobalPair = state.hasGlobalPair.value,
                    geminiApiKey = state.geminiApiKey.value,
                    geminiModel = state.geminiModel.value,
                    googlePaApiKeys = state.googlePaApiKeys.value,
                    openAiBaseUrl = state.openAiBaseUrl.value,
                    openAiApiKeys = state.openAiApiKeys.value,
                    openAiModel = state.openAiModel.value,
                    activeSystemPrompt = state.activeSystemPrompt.value,
                    promptPresets = state.promptPresets.value,
                    promptUseEnglishLocale = state.promptUseEnglishLocale.value,
                    onGeminiApiKeyChange = onGeminiApiKeyChange,
                    onGeminiModelChange = onGeminiModelChange,
                    onGooglePaApiKeysChange = onGooglePaApiKeysChange,
                    onOpenAiBaseUrlChange = onOpenAiBaseUrlChange,
                    onOpenAiApiKeysChange = onOpenAiApiKeysChange,
                    onOpenAiModelChange = onOpenAiModelChange,
                    onActiveSystemPromptChange = onActiveSystemPromptChange,
                    onPromptUseEnglishLocaleChange = onPromptUseEnglishLocaleChange,
                    onSavePreset = onSavePreset,
                    onDeletePreset = onDeletePreset,
                    llmBatchSize = state.llmBatchSize.value,
                    llmMaxOutputTokens = state.llmMaxOutputTokens.value,
                    onLlmBatchSizeChange = onLlmBatchSizeChange,
                    onLlmMaxOutputTokensChange = onLlmMaxOutputTokensChange,
                    novelPromptCount = state.translationNovelPrompts.value.size,
                    onNovelPromptsClick = { showNovelPromptsDialog.value = true },
                )
                SettingsRegexCleanup(
                    onNavigateToRegexCleanup = onNavigateToRegexCleanup
                )
            }
        }

        item(key = "updates", contentType = "settings_section") {
            SettingsSectionCard {
                LibraryAutoUpdate(state = state.libraryAutoUpdate)
                AppUpdates(
                    state = state.updateAppSetting,
                    onCheckForUpdatesManual = onCheckForUpdatesManual
                )
            }
        }

        item(key = "support_and_about", contentType = "settings_section") {
            SettingsSectionCard {
                SettingsSupport(
                    logsSize = state.logsSize.value,
                    isCleaningLogs = state.isCleaningLogs.value,
                    onViewLogs = onViewLogs,
                    onExportLogs = onExportLogs,
                    onRequestCleanLogs = onRequestCleanLogs,
                )
                SettingsAbout(
                    appVersion = state.appVersion,
                )
            }
        }

        item(key = "footer", contentType = "settings_footer") {
            Text(
                text = "(°.°)",
                modifier = Modifier
                    .padding(vertical = 12.dp)
                    .fillMaxWidth(),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
                textAlign = TextAlign.Center
            )
        }
    }

    if (showNovelPromptsDialog.value) {
        SettingsNovelPromptsDialog(
            novelPrompts = state.translationNovelPrompts.value,
            onDeleteNovelPrompt = onDeleteNovelPrompt,
            onDismiss = { showNovelPromptsDialog.value = false },
        )
    }

    if (state.showLogsDialog.value) {
        SettingsLogsDialog(
            entries = state.logEntries.value,
            isLoading = state.isLoadingLogs.value,
            isCleaningLogs = state.isCleaningLogs.value,
            logsSize = state.logsSize.value,
            onRefresh = onRefreshLogs,
            onCopy = onCopyLogs,
            onExport = onExportLogs,
            onClearLogs = onRequestCleanLogs,
            onDismiss = onDismissLogs,
        )
    }

    val confirmationType = state.cleanConfirmationType.value
    if (confirmationType != null) {
        val titleRes = when (confirmationType) {
            CleanConfirmationType.DATABASE -> R.string.clean_database
            CleanConfirmationType.IMAGES_FOLDER -> R.string.clean_images_folder
            CleanConfirmationType.NOVEL_CACHE -> R.string.clean_novel_cache
            CleanConfirmationType.LOGS -> R.string.clear_logs
        }
        val textRes = when (confirmationType) {
            CleanConfirmationType.DATABASE -> R.string.clean_database_confirmation
            CleanConfirmationType.IMAGES_FOLDER -> R.string.clean_images_folder_confirmation
            CleanConfirmationType.NOVEL_CACHE -> R.string.clean_novel_cache_confirmation
            CleanConfirmationType.LOGS -> R.string.clear_logs_confirmation
        }
        AlertDialog(
            onDismissRequest = onDismissClean,
            title = {
                Text(
                    text = stringResource(id = titleRes),
                    color = MaterialTheme.colorScheme.onSurface
                )
            },
            text = {
                Text(
                    text = stringResource(id = textRes),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                OutlinedButton(
                    onClick = onConfirmClean,
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(id = android.R.string.ok))
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = onDismissClean,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                ) {
                    Text(stringResource(id = R.string.cancel))
                }
            }
        )
    }
}


@Composable
private fun SettingsSectionCard(
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 8.dp),
            content = content,
        )
    }
}

@PreviewThemes
@Composable
private fun Preview() {
    val isDark = isSystemInDarkTheme()
    InternalTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            SettingsScreenBody(
                state = SettingsScreenState(
                    currentAppTheme = remember { mutableStateOf(AppTheme.DEFAULT) },
                    currentDarkMode = remember { mutableStateOf(DarkMode.SYSTEM) },
                    currentLanguage = remember { mutableStateOf("en") },
                    databaseSize = remember { mutableStateOf("1 MB") },
                    imageFolderSize = remember { mutableStateOf("10 MB") },
                    isCleaningDatabase = remember { mutableStateOf(false) },
                    isCleaningImages = remember { mutableStateOf(false) },
                    novelCacheSize = remember { mutableStateOf("3 MB") },
                    isCleaningNovelCache = remember { mutableStateOf(false) },
                    logsSize = remember { mutableStateOf("128 KB") },
                    isCleaningLogs = remember { mutableStateOf(false) },
                    updateAppSetting = SettingsScreenState.UpdateApp(
                        currentAppVersion = "1.0.0",
                        appUpdateCheckerEnabled = remember { mutableStateOf(true) },
                        showNewVersionDialog = remember { mutableStateOf(null) },
                        checkingForNewVersion = remember { mutableStateOf(true) },
                    ),
                    libraryAutoUpdate = SettingsScreenState.LibraryAutoUpdate(
                        autoUpdateEnabled = remember { mutableStateOf(true) },
                        autoUpdateIntervalHours = remember { mutableIntStateOf(24) },
                    ),
                    massAddDelayMs = remember { derivedStateOf { 2000L } },
                    downloadDelayMs = remember { derivedStateOf { 2000L } },
                    geminiApiKey = remember { derivedStateOf { "" } },
                    geminiModel = remember { derivedStateOf { "" } },
                    translationProvider = remember { mutableStateOf("GOOGLE_PA") },
                    translationGlobalMode = remember { mutableStateOf(false) },
                    hasGlobalPair = remember { derivedStateOf { false } },
                    googlePaApiKeys = remember { derivedStateOf { "" } },
                    scraperUserAgent = remember { mutableStateOf("") },
                    cloudflareBypassEnabled = remember { mutableStateOf(true) },
                    cloudflareChallengeTimeoutSeconds = remember { mutableStateOf(120) },
                    ipv4Only = remember { mutableStateOf(false) },
                    openAiBaseUrl = remember { derivedStateOf { "" } },
                    openAiApiKeys = remember { derivedStateOf { "" } },
                    openAiModel = remember { derivedStateOf { "gpt-4o-mini" } },
                    activeSystemPrompt = remember { derivedStateOf { "" } },
                    promptPresets = remember { derivedStateOf { emptyList<Pair<String, String>>() } },
                    promptUseEnglishLocale = remember { derivedStateOf { true } },
                    llmBatchSize = remember { derivedStateOf { 60 } },
                    llmMaxOutputTokens = remember { derivedStateOf { 0 } },
                    autoBackupEnabled = remember { mutableStateOf(false) },
                    autoBackupDirectoryUri = remember { derivedStateOf { "" } },
                    autoBackupDirectoryDisplayName = remember { mutableStateOf("") },
                    autoBackupMaxCount = remember { derivedStateOf { 5 } },
                    autoBackupIntervalMinutes = remember { derivedStateOf { 60L } },
                    autoBackupIncludeImages = remember { derivedStateOf { false } },
                    autoBackupIncludeSettings = remember { derivedStateOf { true } },
                    autoBackupIncludePlugins = remember { derivedStateOf { true } },
                    autoBackupLastTimestamp = remember { derivedStateOf { 0L } },
                    translationNovelPrompts = remember { derivedStateOf { emptyMap<String, NovelPromptData>() } },
                    cleanConfirmationType = remember { mutableStateOf(null) },
                ),
                onRefreshSizes = { },
                onRequestCleanDatabase = { },
                onRequestCleanImageFolder = { },
                onRequestCleanNovelCache = { },
                onConfirmClean = { },
                onDismissClean = { },
                onMassAddDelayChange = { },
                onDownloadDelayChange = { },
                onBackupData = { },
                onRestoreData = { },
                onCheckForUpdatesManual = { },
                onGeminiApiKeyChange = { },
                onGeminiModelChange = { },
                onTranslationProviderChange = { },
                onTranslationGlobalModeChange = { },
                onGooglePaApiKeysChange = { },
                onOpenAiBaseUrlChange = { },
                onOpenAiApiKeysChange = { },
                onOpenAiModelChange = { },
                onActiveSystemPromptChange = { },
                onPromptUseEnglishLocaleChange = { },
                onSavePreset = { _, _ -> },
                onDeletePreset = { },
                onLlmBatchSizeChange = { },
                onLlmMaxOutputTokensChange = { },
                    onLanguageChange = { },
                    onAppThemeSelected = { },
                    onDarkModeSelected = { },
                    onNavigateToRegexCleanup = { },
                    onAutoBackupEnabledChange = { },
                    onAutoBackupSelectDirectory = { },
                    onAutoBackupMaxCountChange = { },
                    onAutoBackupIntervalMinutesChange = { },
                    onAutoBackupIncludeImagesChange = { },
                    onAutoBackupIncludeSettingsChange = { },
                    onAutoBackupIncludePluginsChange = { },
                    onDeleteNovelPrompt = { },
            )
        }
    }
}