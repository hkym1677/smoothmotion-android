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

rootProject.name = "smoothmotion-android"
include(":smoothmotion-core")
include(":smoothmotion-media3")
include(":smoothmotion-ui")
include(":sample")
// Our player app. :sample stays untouched as the regression baseline: if it
// still builds and runs, the library is fine and any breakage is ours.
include(":app")
