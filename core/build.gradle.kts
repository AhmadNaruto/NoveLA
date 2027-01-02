plugins {
    alias(libs.plugins.noveldokusha.android.library)
    alias(libs.plugins.noveldokusha.android.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "my.noveldokusha.core"
    androidResources {
        resourcePrefix = ""
    }
}

dependencies {
    implementation(projects.strings)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.timber)
    implementation(libs.compose.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.test.junit)
    testImplementation(libs.test.androidx.core.ktx)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.json)
}
