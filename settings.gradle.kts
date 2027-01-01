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
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "pushroute-android"

// `core` knows nothing about Android, so its tests run in seconds.
include(":core", ":fcm")
// Incoming calls. Apart, so that no other app gets its permission, which the store asks about.
include(":calls")

// The example is an app, not part of the SDK: `./gradlew -Pexample :example:assembleDebug`.
if (providers.gradleProperty("example").isPresent) include(":example")
