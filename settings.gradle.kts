pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "OfflineShare"

include(":core-protocol")

// Pass -PprotocolOnly=true to verify pure-Kotlin :core-protocol on machines without Android SDK.
val protocolOnly = providers.gradleProperty("protocolOnly").orNull == "true"
if (!protocolOnly) {
    include(":core-transport")
    include(":app")
}
