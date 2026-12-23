pluginManagement {
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
    }
    plugins {
        kotlin("jvm") version "2.0.21"
        kotlin("android") version "2.0.21"
        kotlin("plugin.serialization") version "2.0.21"
        id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
        id("com.android.application") version "8.7.3"
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
    }
}

rootProject.name = "tato-talk-record"
include(":core")
if (!providers.gradleProperty("coreOnly").isPresent) {
    if (!providers.gradleProperty("desktopOnly").isPresent) include(":android")
    if (!providers.gradleProperty("androidOnly").isPresent) include(":desktop")
}
