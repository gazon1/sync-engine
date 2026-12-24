import org.gradle.api.tasks.testing.Test

plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.kover)
}

group = "io.github.gazon1.syncengine.aggregator"

dependencies {
    kover(project(":sync-contract"))
    kover(project(":sync-engine"))
    kover(project(":sync-testkit"))
    kover(project(":examples"))
}

subprojects {
    plugins.withId("dev.detekt") {
        extensions.configure<dev.detekt.gradle.extensions.DetektExtension> {
            config.setFrom(rootProject.file("detekt.yml"))
            buildUponDefaultConfig = true
            parallel = true
        }

        tasks.matching { it.name == "detekt" }.configureEach {
            val sourceSetTasks =
                project.tasks.matching { task ->
                    task.name in
                        setOf(
                            "detektCommonMainSourceSet",
                            "detektJvmMainSourceSet",
                            "detektAndroidMainSourceSet",
                            "detektCommonTestSourceSet",
                            "detektJvmTestSourceSet",
                            "detektAndroidUnitTestSourceSet",
                            "detektAndroidInstrumentedTestSourceSet",
                        )
                }
            dependsOn(sourceSetTasks)
        }
    }

    tasks.withType<Test>().configureEach {
        outputs.cacheIf { false }
    }
}

tasks.register<Exec>("ktlintCheck") {
    group = "verification"
    description = "Checks Kotlin and Gradle Kotlin DSL formatting with the standalone ktlint CLI."
    commandLine("python3", "scripts/ktlint-lint.py", "--require")
}

tasks.register<Exec>("ktlintFormat") {
    group = "formatting"
    description = "Formats Kotlin and Gradle Kotlin DSL sources with the standalone ktlint CLI."
    commandLine("python3", "scripts/ktlint-lint.py", "--format")
}

tasks.register("detektAll") {
    group = "verification"
    description = "Runs Detekt over every source set of the production modules."
    dependsOn(
        listOf("sync-contract", "sync-engine").flatMap { module ->
            listOf(
                ":$module:detektCommonMainSourceSet",
                ":$module:detektJvmMainSourceSet",
                ":$module:detektAndroidMainSourceSet",
                ":$module:detektCommonTestSourceSet",
                ":$module:detektJvmTestSourceSet",
            )
        },
    )
}

kover {
    reports {
        total {
            xml
            html
            verify {
                rule {
                    // Baseline on the current suite: ~94% line coverage across
                    // the production modules; 85% leaves room while catching
                    // a real coverage regression.
                    minBound(85)
                }
            }
        }
    }
}
