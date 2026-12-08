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

rootProject.name = "rakulens-android"

// Pure Kotlin/JVM: generated protocol messages, framing, fragmentation (desktop-testable).
include(":protocol")
// Pure Kotlin/JVM: negotiation, session state machine, shared writer, transport loop.
include(":core")
// The Android app: Camera2 + MediaCodec, accessory service, activity.
include(":app")
