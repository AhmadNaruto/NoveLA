plugins {
    alias(libs.plugins.noveldokusha.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "my.noveldokusha.tooling.texttospeech"
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.androidx.runtime)
    implementation(libs.androidx.core.ktx)

    implementation(libs.timber)

    testImplementation(libs.test.junit)
}