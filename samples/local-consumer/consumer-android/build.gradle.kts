import groovy.json.JsonSlurper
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

// The forbidden dependencies are not written here: they live in the shared policy file that
// the metadata check of the published artifacts reads as well, so the two proofs cannot drift
// apart. The policy names test support, a database, a UI toolkit, a dependency-injection
// container, a transport client and the modules of the application; the dependencies the
// architecture allows - Kotlin, kotlinx.coroutines and kotlinx.serialization - stay allowed.
val forbiddenPolicyPath: String = gradle.extra["forbiddenPolicyPath"] as String
val forbiddenPolicy: Map<*, *> = JsonSlurper().parse(file(forbiddenPolicyPath)) as Map<*, *>
val forbiddenGroups: Set<String> =
    (forbiddenPolicy["forbiddenGroups"] as List<*>).filterIsInstance<String>().toSet()
val forbiddenArtifactNames: Set<String> =
    (forbiddenPolicy["forbiddenArtifactNames"] as List<*>).filterIsInstance<String>().toSet()
check(forbiddenGroups.isNotEmpty() && forbiddenArtifactNames.isNotEmpty()) {
    "the dependency policy $forbiddenPolicyPath declares no forbidden dependency"
}

dependencies {
    implementation("$libraryGroup:sync-contract:$libraryVersion")
    implementation("$libraryGroup:sync-engine:$libraryVersion")

    testImplementation("junit:junit:4.13.2")
}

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

// Verifies one resolved dependency graph of the Android consumer: the compile graph and the
// runtime graph are checked independently, and both of them are checked transitively.
fun verifyDependencyGraph(configurationName: String) {
    val configuration: Configuration = configurations.getByName(configurationName)
    val resolved: List<Pair<ModuleComponentIdentifier, File>> =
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
    val byCoordinate: Map<String, List<Pair<ModuleComponentIdentifier, File>>> =
        resolved.groupBy { (id, _) -> "${id.group}:${id.module}" }

    // The Kotlin Multiplatform metadata of the root modules selects the Android variant.
    listOf("sync-contract-android", "sync-engine-android").forEach { module ->
        val coordinate = "$libraryGroup:$module"
        val artifacts =
            byCoordinate[coordinate]
                ?: error(
                    "the Android consumer did not resolve $coordinate in $configurationName; " +
                        "resolved=" + byCoordinate.keys.sorted(),
                )
        artifacts.forEach { (id, file) ->
            check(id.version == libraryVersion) {
                "the Android consumer resolved $coordinate:${id.version}, " +
                    "expected $libraryVersion"
            }
            check(file.extension == "aar") {
                coordinate + " was resolved as " + file.name + ", expected an AAR variant"
            }
            val expected = publishedSha1(File(stagingRepoPath), module, libraryVersion, "aar")
            check(sha1Of(file) == expected) {
                coordinate + " was not resolved from the staging repository: " +
                    "the published checksum does not match the resolved file"
            }
        }
    }

    // The whole graph is checked, not only the direct dependencies of the consumer.
    resolved.forEach { (id, _) ->
        check(id.module !in forbiddenArtifactNames) {
            "the Android consumer resolved the forbidden module ${id.module} " +
                "in $configurationName"
        }
        check(id.group !in forbiddenGroups) {
            "the Android consumer resolved the forbidden group ${id.group} " +
                "in $configurationName"
        }
    }

    val coordinates = byCoordinate.keys.sorted()
    println(
        "the Android consumer resolved ${coordinates.size} artifact(s) in $configurationName: " +
            coordinates.joinToString(", "),
    )
}

tasks.register("verifyLocalConsumerAndroidClasspath") {
    group = "verification"
    description =
        "Verifies that the Android consumer resolves the Android variants of the two " +
        "production artifacts and that neither the compile nor the runtime dependency graph " +
        "carries a forbidden dependency."
    doLast {
        listOf("debugCompileClasspath", "debugRuntimeClasspath").forEach { configurationName ->
            verifyDependencyGraph(configurationName)
        }
    }
}
