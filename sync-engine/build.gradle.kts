import org.gradle.api.publish.maven.MavenPublication

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kover)
    alias(libs.plugins.detekt)
    id("maven-publish")
}

// The publication identity of this production artifact (group, version, POM metadata).
apply(from = rootProject.file("gradle/library-publication.gradle.kts"))

kotlin {
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation {
        // Enabling the block is enough; the `enabled` property was removed.
    }
    explicitApi()
    jvmToolchain(21)
    jvm()
    android {
        namespace = "io.github.gazon1.syncengine.engine"
        compileSdk = 36
        minSdk = 23
    }
    sourceSets {
        commonMain.dependencies {
            api(project(":sync-contract"))
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            description.set(
                "Platform-independent synchronization orchestration and state machine of " +
                    "Sync Engine. Depends on :sync-contract only. Android and JVM only.",
            )
        }
    }
}
