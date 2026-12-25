import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import java.security.MessageDigest

plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(21)
}

// The coordinates of the two production artifacts of the library. They are resolved from the
// local staging repository of the settings script; there is no project dependency here.
val libraryGroup = "io.github.gazon1.syncengine"
val libraryVersion: String =
    providers.gradleProperty("libraryVersion").orNull
        ?: error(
            "The consumer build needs the libraryVersion property (the staged artifact version).",
        )
val stagingRepoPath: String =
    providers.gradleProperty("stagingRepo").orNull
        ?: error("The consumer build needs the stagingRepo property (the staging repository path).")

dependencies {
    implementation("$libraryGroup:sync-contract:$libraryVersion")
    implementation("$libraryGroup:sync-engine:$libraryVersion")

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

// The runtime dependency graph of the consumer must contain the two production artifacts
// and nothing that the library does not own: no test support artifact, no Room, no Compose,
// no DI container, no Supabase and no application module.
val forbiddenModuleNames =
    setOf(
        "sync-testkit",
        "sync-room",
        "sync-supabase",
        "room-runtime",
        "room-compiler",
        "supabase-ktx",
        "koin-core",
        "koin-android",
    )

val forbiddenGroups =
    setOf(
        "androidx.room",
        "androidx.compose",
        "io.insert-koin",
        "org.koin",
        "com.supabase",
        "com.gazon1.sing",
        "io.github.gazon1.singularity",
    )

// The provenance of a resolved artifact: the checksum of the published file in the staging
// repository. The Gradle artifact cache may serve the file from its own cache, so the file
// path proves nothing; the checksum of the published file does.
fun publishedSha1(
    stagingRepository: File,
    module: String,
    version: String,
    extension: String,
): String {
    val checksum =
        File(
            stagingRepository,
            "io/github/gazon1/syncengine/" + module + "/" + version + "/" +
                module + "-" + version + "." + extension + ".sha1",
        )
    check(checksum.isFile) { "the staging repository has no checksum for " + module }
    return checksum.readText().trim()
}

fun sha1Of(file: File): String =
    MessageDigest
        .getInstance("SHA-1")
        .digest(file.readBytes())
        .joinToString("") { byte: Byte -> "%02x".format(byte.toInt() and 0xff) }

tasks.register("verifyLocalConsumerClasspath") {
    group = "verification"
    description =
        "Verifies that the consumer resolves the two production artifacts from the staging " +
        "repository and that no forbidden runtime dependency is on the classpath."
    doLast {
        val configuration = configurations.getByName("runtimeClasspath")
        val resolved =
            configuration.incoming
                .artifactView {
                    componentFilter { it !is ProjectComponentIdentifier }
                }.artifacts.artifacts
                .mapNotNull { artifact ->
                    val id =
                        artifact.id.componentIdentifier as? ModuleComponentIdentifier
                            ?: return@mapNotNull null
                    id to artifact.file
                }
        val byCoordinate = resolved.associate { (id, _) -> "${id.group}:${id.module}" to id }
        val files = resolved.associate { (id, file) -> "${id.group}:${id.module}" to file }

        // The Kotlin Multiplatform metadata of the root modules selects the JVM variant,
        // so the resolved artifacts are the platform variants of the two modules.
        listOf("sync-contract-jvm", "sync-engine-jvm").forEach { module ->
            val coordinate = "$libraryGroup:$module"
            val id =
                byCoordinate[coordinate] ?: error(
                    "the consumer did not resolve $coordinate; resolved=" +
                        byCoordinate.keys.sorted(),
                )
            check(id.version == libraryVersion) {
                "the consumer resolved $coordinate:${id.version}, expected $libraryVersion"
            }
            val file = files.getValue(coordinate)
            check(file.extension == "jar") {
                coordinate + " was resolved as " + file.name + ", expected a JVM jar variant"
            }
            val expected = publishedSha1(File(stagingRepoPath), module, libraryVersion, "jar")
            check(sha1Of(file) == expected) {
                coordinate + " was not resolved from the staging repository: " +
                    "the published checksum does not match the resolved file"
            }
        }

        resolved.forEach { (id, _) ->
            check(id.module !in forbiddenModuleNames) {
                "the consumer resolved the forbidden module ${id.module}"
            }
            check(id.group !in forbiddenGroups) {
                "the consumer resolved the forbidden group ${id.group}"
            }
        }

        val coordinates = byCoordinate.keys.sorted()
        println(
            "the consumer resolved ${coordinates.size} runtime artifact(s) from the staging " +
                "repository: ${coordinates.joinToString(", ")}",
        )
    }
}

tasks.named("check") {
    dependsOn("verifyLocalConsumerClasspath")
}
