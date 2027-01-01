pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // libadb-android (in-process ADB client for the External Environment bridge)
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "AndCode"
include(":app")
include(":agentdisplay")
include(":benchmark")
include(":core-engine")
