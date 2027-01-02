plugins {
    alias(libs.plugins.noveldokusha.android.library)
}

android {
    namespace = "my.noveldokusha.navigation"
}

dependencies {
    implementation(projects.core)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
}