import org.gradle.api.publish.maven.MavenPublication

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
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
        // Enabling the block is enough; the property itself was removed.
    }
    explicitApi()
    jvmToolchain(21)
    jvm()
    android {
        namespace = "io.github.gazon1.syncengine.contract"
        compileSdk = 36
        minSdk = 23
    }
    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.serialization.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.kotlinx.serialization.json)
        }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            description.set(
                "Public synchronization contract of Sync Engine: transport, persistence, clock, " +
                    "outcome and policy ports. Android and JVM only.",
            )
        }
    }
}
