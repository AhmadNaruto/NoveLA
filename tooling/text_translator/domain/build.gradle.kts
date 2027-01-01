plugins {
    alias(libs.plugins.noveldokusha.android.library.nohilt)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "my.noveldokusha.tooling.text_translator.domain"
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.androidx.runtime)
    implementation(libs.androidx.core.ktx)
}