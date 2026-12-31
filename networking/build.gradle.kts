plugins {
    alias(libs.plugins.noveldokusha.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "my.noveldokusha.networking"
}

dependencies {

    implementation(projects.core)

    // Networking
    implementation("com.github.zhkl0228:impersonator-okhttp:1.12.0")
    implementation(libs.okhttp.interceptor.brotli)
    debugImplementation(libs.okhttp.interceptor.logging)

    // Logging
    implementation(libs.timber)

    implementation(libs.jsoup)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.test.junit)
    testImplementation(libs.test.androidx.core.ktx)
    testImplementation(libs.robolectric)
    testImplementation("org.json:json:20240303")
}