pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

// The build uses a JDK 21 toolchain. The resolver provisions it when the JDK of the machine
// that runs the build is a different one - the JitPack build environment included.
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "sync-engine"

include(":sync-contract", ":sync-engine", ":sync-testkit", ":examples", ":docs")
