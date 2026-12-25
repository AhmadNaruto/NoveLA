plugins {
    alias(libs.plugins.noveldokusha.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "my.noveldokusha.networking"
}

dependencies {

    implementation(projects.core)
    implementation(libs.androidx.webkit)

    // Networking
    implementation(libs.okhttp)
    implementation(libs.okhttp.interceptor.brotli)
    debugImplementation(libs.okhttp.interceptor.logging)

    // Logging
    implementation(libs.timber)

    implementation(libs.jsoup)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.test.junit)
}