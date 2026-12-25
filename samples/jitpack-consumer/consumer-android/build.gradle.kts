import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.tasks.testing.Test
import org.gradle.process.CommandLineArgumentProvider

plugins {
    id("com.android.library")
}

val jitpackVersion = providers.gradleProperty("jitpackVersion").get()
val jitpackGroup = "com.github.gazon1.sync-engine"

android {
    namespace = "sample.jitpack.android"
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

dependencies {
    implementation("$jitpackGroup:sync-contract:$jitpackVersion")
    implementation("$jitpackGroup:sync-engine:$jitpackVersion")

    testImplementation("junit:junit:4.13.2")
}

data class ResolvedExternalModule(
    val group: String,
    val module: String,
    val version: String,
    val file: File,
)

fun resolveExternalArtifacts(configurationName: String): List<ResolvedExternalModule> {
    val configuration: Configuration = configurations.getByName(configurationName)
    return configuration.incoming
        .artifactView {
            // Android unit-test configurations include the module's own main output as a project
            // dependency; exclude it so only the external (JitPack + transitive) artifacts are
            // resolved and checked here.
            componentFilter { it !is ProjectComponentIdentifier }
        }.artifacts.artifacts
        .mapNotNull { artifact ->
            val id =
                artifact.id.componentIdentifier as? ModuleComponentIdentifier
                    ?: return@mapNotNull null
            ResolvedExternalModule(id.group, id.module, id.version, artifact.file)
        }
}

fun verifyJitpackClasspath(
    configurationName: String,
    requiredJitpackModules: Map<String, String>,
    forbiddenJitpackModules: Set<String>,
) {
    val modules = resolveExternalArtifacts(configurationName)
    val byCoordinate = modules.associateBy { "${it.group}:${it.module}" }
    requiredJitpackModules.forEach { (module, extension) ->
        val coordinate = "$jitpackGroup:$module"
        val resolved =
            byCoordinate[coordinate]
                ?: error(
                    "$configurationName did not resolve $coordinate; " +
                        "resolved=${modules.map { "${it.group}:${it.module}" }.sorted()}",
                )
        check(resolved.file.extension == extension) {
            "$configurationName resolved $coordinate as ${resolved.file.name}, expected .$extension"
        }
    }
    val jitpackModules = modules.filter { it.group == jitpackGroup }
    jitpackModules.forEach { module ->
        check(module.version == jitpackVersion) {
            "$configurationName resolved $jitpackGroup:${module.module}:${module.version}, " +
                "expected $jitpackVersion"
        }
    }
    val forbidden = forbiddenJitpackModules.intersect(jitpackModules.map { it.module }.toSet())
    check(forbidden.isEmpty()) {
        "$configurationName resolved forbidden module(s): $forbidden"
    }
    val resolvedJitpack =
        jitpackModules
            .map {
                "${it.module}:${it.version}"
            }.sorted()
            .joinToString(", ")
    println(
        "$configurationName: verified " +
            "${requiredJitpackModules.size} JitPack coordinate variant(s) " +
            "(${modules.size} external artifacts total; JitPack modules: $resolvedJitpack)",
    )
}

// The Android variant of every published artifact. `:sync-engine` depends on `:sync-contract`,
// so the contract variant must be resolved transitively as well.
val mainJitpackModules =
    mapOf(
        "sync-contract-android" to "aar",
        "sync-engine-android" to "aar",
    )
val forbiddenMainJitpackModules = emptySet<String>()

tasks.register("verifyJitpackClasspaths") {
    group = "verification"
    description =
        "Resolve and verify the Android JitPack classpaths, AAR variants, " +
        "transitive dependencies and versions."
    doLast {
        verifyJitpackClasspath(
            "debugCompileClasspath",
            mainJitpackModules,
            forbiddenMainJitpackModules,
        )
        verifyJitpackClasspath(
            "debugRuntimeClasspath",
            mainJitpackModules,
            forbiddenMainJitpackModules,
        )
        verifyJitpackClasspath(
            "debugUnitTestCompileClasspath",
            mainJitpackModules,
            forbiddenMainJitpackModules,
        )
        verifyJitpackClasspath(
            "debugUnitTestRuntimeClasspath",
            mainJitpackModules,
            forbiddenMainJitpackModules,
        )
    }
}

// The Android unit-test runner does not expose the resolved classpath as `java.class.path`,
// so the names of the resolved artifacts are handed to the test explicitly. The test then
// asserts that the published Android variants are part of the unit-test runtime classpath.
class ResolvedArtifactNames(
    private val configuration: Configuration,
) : CommandLineArgumentProvider {
    override fun asArguments(): List<String> =
        listOf(
            "-Djitpack.runtimeArtifacts=" +
                configuration.incoming
                    .artifactView {
                        componentFilter { it !is ProjectComponentIdentifier }
                    }.artifacts.artifacts
                    .joinToString(",") { it.file.name },
        )
}

tasks.withType<Test>().configureEach {
    jvmArgumentProviders.add(
        ResolvedArtifactNames(configurations.getByName("debugUnitTestRuntimeClasspath")),
    )
}
