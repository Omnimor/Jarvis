// Google's mirror of Maven Central comes first: Maven Central rate-limits busy shared IP addresses
// such as CI runners (HTTP 429), and Gradle does not fall back to the next repository after a 429.
// Maven Central itself is still asked for anything the mirror does not have.
val mavenCentralMirror = "https://maven-central.storage-download.googleapis.com/maven2/"

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven(mavenCentralMirror) { name = "MavenCentralMirror" }
        mavenCentral()
    }
}

rootProject.name = "JarvisMobile"
include(":app")
