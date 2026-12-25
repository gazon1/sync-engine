// The independent consumer of the two production artifacts.
//
// This build is deliberately outside the root Gradle project: it has its own settings, its
// own dependency resolution and no project dependency on the library. The two artifacts are
// resolved as ordinary Maven artifacts from the local staging repository of the library
// build, so the consumer proves the published contract, not the source tree.
rootProject.name = "local-consumer"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// The absolute path of the local staging repository. The publishing script passes the path
// of the repository it published the artifacts into.
val stagingRepo: String =
    providers.gradleProperty("stagingRepo").getOrElse(
        settingsDir.resolve("../../build/local-maven").absolutePath,
    )

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Only the two production artifacts are resolved from the staging repository. The
        // exclusive filter proves that they cannot come from a project dependency, from
        // another repository or from a substituted module.
        exclusiveContent {
            forRepository {
                maven {
                    name = "localStaging"
                    url = uri(stagingRepo)
                }
            }
            filter {
                includeGroup("io.github.gazon1.syncengine")
            }
        }
    }
}

include(":consumer-jvm")
include(":consumer-android")
