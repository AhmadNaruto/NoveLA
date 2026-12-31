pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://maven.mozilla.org/maven2/") }
    }
}

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

rootProject.name = "Novela"
include(":app")
include(":scraper")
include(":strings")
include(":core")
include(":networking")
include(":coreui")
include(":data")

include(":tooling:local_database")
include(":tooling:lua_engine")
include(":tooling:text_translator:domain")
include(":tooling:text_translator:translator_nop")
include(":tooling:backup_restore")
include(":tooling:backup_create")

include(":features:extensions")
include(":features:reader")
include(":features:chaptersList")
include(":features:globalSourceSearch")

include(":navigation")
include(":features:databaseExplorer")
include(":features:sourceExplorer")
include(":features:catalogExplorer")
include(":features:settings")
include(":features:libraryExplorer")
include(":features:historyExplorer")
include(":tooling:application_workers")
include(":features:webview")
include(":tooling:novel_migration")

includeBuild("feature/impersonator") {
    dependencySubstitution {
        substitute(module("com.github.zhkl0228:impersonator-okhttp"))
            .using(project(":impersonator-okhttp"))
        substitute(module("com.github.zhkl0228:impersonator-bctls"))
            .using(project(":impersonator-bctls"))
        substitute(module("com.squareup.okhttp3:okhttp"))
            .using(project(":impersonator-okhttp"))
        substitute(module("com.squareup.okhttp3:okhttp-jvm"))
            .using(project(":impersonator-okhttp"))
    }
}

