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

rootProject.name = "NEXUS"

include(":app")
include(":core:common")
include(":core:models")
include(":core:security")
include(":core:permissions")
include(":core:storage-api")
include(":data:database")
include(":data:repositories")
include(":storage:saf")
include(":storage:media-store")
include(":engines:scanner")
include(":engines:hashing")
include(":engines:duplicate")
include(":engines:compression")
include(":engines:extraction")
include(":engines:recovery")
include(":orchestration:scheduler")
include(":features:dashboard")
include(":features:explorer")
include(":features:settings")
