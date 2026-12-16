pluginManagement {
    repositories {
        google()
        // CI can use Google's Central mirror when shared runner IPs are rate limited.
        if (System.getenv("HONGGUOTV_CENTRAL_MIRROR") == "1") {
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        if (System.getenv("HONGGUOTV_CENTRAL_MIRROR") == "1") {
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        }
        mavenCentral()
    }
}
rootProject.name = "HongguoTVNative"
include(":core", ":app")
