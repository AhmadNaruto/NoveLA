
import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.LibraryExtension
import my.noveldokusha.convention.plugin.debugImplementation
import my.noveldokusha.convention.plugin.implementation
import my.noveldokusha.convention.plugin.libs
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.findByType
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.compose.compiler.gradle.ComposeCompilerGradlePluginExtension

class NoveldokushaAndroidComposeBestPracticesConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
            val extension = extensions.findByType<ApplicationExtension>()
                ?: extensions.getByType<LibraryExtension>()

            extensions.configure(ComposeCompilerGradlePluginExtension::class.java) {
                reportsDestination.set(layout.buildDirectory.dir("compose_reports"))
                metricsDestination.set(layout.buildDirectory.dir("compose_metrics"))
                stabilityConfigurationFiles.add(
                    rootProject.layout.projectDirectory.file("compose_stability.conf")
                )
            }

            extension.apply {
                buildFeatures.apply {
                    compose = true
                }

                dependencies {
                    val bom = platform(libs.findLibrary("compose-bom").get())
                    implementation(bom)
                    implementation(libs.findLibrary("compose-androidx-ui").get())
                    implementation(libs.findLibrary("compose-androidx-ui-tooling-preview").get())
                    debugImplementation(libs.findLibrary("compose-androidx-ui-tooling").get())
                    implementation(libs.findLibrary("compose-foundation-layout").get())
                }

                testOptions.apply {
                    unitTests.apply {
                        // For Robolectric
                        isIncludeAndroidResources = true
                    }
                }
            }

        }
    }
}
