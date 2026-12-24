pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "sync-engine"

include(":sync-contract", ":sync-engine", ":sync-testkit", ":examples", ":docs")
