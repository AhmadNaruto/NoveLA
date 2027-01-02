plugins {
    alias(libs.plugins.noveldokusha.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "my.noveldokusha.tooling.text_translator"
}

dependencies {
    implementation(projects.core)
    implementation(projects.networking)
    implementation(projects.tooling.textTranslator.domain)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.androidx.runtime)
    
    // OkHttp for Gemini API calls
    implementation(libs.okhttp)

    // kotlinx.serialization (JsonElement API used by translators / PromptPreset)
    implementation(libs.kotlinx.serialization.json)

    // On-device ML Kit translation (used optionally per-extension for titles)
    implementation(libs.mlkit.translate)
    implementation(libs.kotlinx.coroutines.play.services)

    implementation(libs.timber)

    testImplementation(libs.test.junit)
    testImplementation(libs.test.mockito.kotlin)
    testImplementation(libs.kotlinx.coroutines.test)
}