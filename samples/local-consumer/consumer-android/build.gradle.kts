import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import java.security.MessageDigest

plugins {
    id("com.android.library")
}

android {
    namespace = "sample.local.consumer.android"
    compileSdk = 36

    defaultConfig {
        minSdk = 23
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    jvmToolchain(21)
}

// The Android variants of the same two production artifacts. The consumer resolves them
// from the local staging repository like the JVM consumer does.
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

    testImplementation("junit:junit:4.13.2")
}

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

tasks.register("verifyLocalConsumerAndroidClasspath") {
    group = "verification"
    description =
        "Verifies that the Android consumer resolves the Android variants of the two " +
        "production artifacts and that no forbidden runtime dependency is on the classpath."
    doLast {
        val configuration: Configuration = configurations.getByName("debugRuntimeClasspath")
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

        // The Kotlin Multiplatform metadata of the root modules selects the Android variant.
        listOf("sync-contract-android", "sync-engine-android").forEach { module ->
            val coordinate = "$libraryGroup:$module"
            val id =
                byCoordinate[coordinate] ?: error(
                    "the Android consumer did not resolve $coordinate; resolved=" +
                        byCoordinate.keys.sorted(),
                )
            check(id.version == libraryVersion) {
                "the Android consumer resolved $coordinate:${id.version}, expected $libraryVersion"
            }
            val file = files.getValue(coordinate)
            check(file.extension == "aar") {
                coordinate + " was resolved as " + file.name + ", expected an AAR variant"
            }
            val expected = publishedSha1(File(stagingRepoPath), module, libraryVersion, "aar")
            check(sha1Of(file) == expected) {
                coordinate + " was not resolved from the staging repository: " +
                    "the published checksum does not match the resolved file"
            }
        }

        resolved.forEach { (id, _) ->
            check(id.module !in forbiddenModuleNames) {
                "the Android consumer resolved the forbidden module ${id.module}"
            }
            check(id.group !in forbiddenGroups) {
                "the Android consumer resolved the forbidden group ${id.group}"
            }
        }

        println(
            "the Android consumer resolved ${byCoordinate.size} runtime artifact(s): " +
                byCoordinate.keys.sorted().joinToString(", "),
        )
    }
}
