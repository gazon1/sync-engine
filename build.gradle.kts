import org.gradle.api.Task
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

fun isDetektSourceSetTask(task: Task): Boolean =
    task.name.startsWith("detekt") &&
        task.name.endsWith("SourceSet") &&
        !task.name.startsWith("detektBaseline")

dependencies {
    kover(project(":sync-contract"))
    kover(project(":sync-engine"))
}

subprojects {
    plugins.withId("dev.detekt") {
        extensions.configure<dev.detekt.gradle.extensions.DetektExtension> {
            config.setFrom(rootProject.file("detekt.yml"))
            buildUponDefaultConfig = true
            parallel = true
        }

        tasks.matching { it.name == "detekt" }.configureEach {
            dependsOn(project.tasks.matching { isDetektSourceSetTask(it) })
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
    description = "Runs Detekt over every registered source set of the production modules."
    dependsOn(
        listOf(":sync-contract", ":sync-engine").map { path ->
            project(path).tasks.matching { isDetektSourceSetTask(it) }
        },
    )
}

// Publishes the two production artifacts into the local staging repository of
// `gradle/library-publication.gradle.kts` (build/local-maven). The independent consumer
// build of samples/local-consumer resolves the artifacts from that repository, so this task
// is the producer side of the independent-consumer proof of issue #9. Nothing is uploaded
// anywhere: the staging repository is a plain directory inside the build output.
tasks.register("publishToLocalStaging") {
    group = "publishing"
    description =
        "Publishes :sync-contract and :sync-engine into the local staging Maven repository " +
        "so the isolated consumer build can resolve them as artifacts."
    dependsOn(
        listOf(":sync-contract", ":sync-engine").map { path ->
            project(path).tasks.named("publishAllPublicationsToLocalStagingRepository")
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
                    // Baseline on the current suite: ~95% line coverage across
                    // the production modules; 85% leaves room while catching
                    // a real coverage regression.
                    minBound(85)
                }
            }
        }
    }
}
