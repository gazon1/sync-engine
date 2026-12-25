plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.spotless) apply false
    alias(libs.plugins.kover)
}

// The root project aggregates the coverage of the modules and is not published. It needs its
// own component identity: without a group of its own it would share the identity of a module
// and the coverage aggregation could not resolve its dependencies.
group = "io.github.gazon1.syncengine.aggregator"

dependencies {
    kover(project(":sync-contract"))
    kover(project(":sync-engine"))
    kover(project(":sync-testkit"))
    kover(project(":examples"))
}

subprojects {
    apply(plugin = "com.diffplug.spotless")
    configure<com.diffplug.gradle.spotless.SpotlessExtension> {
        kotlin {
            target("src/**/*.kt")
            ktlint()
        }
        kotlinGradle {
            target("*.gradle.kts")
            ktlint()
        }
    }
}

kover {
    reports {
        total {
            xml
            html
        }
    }
}
