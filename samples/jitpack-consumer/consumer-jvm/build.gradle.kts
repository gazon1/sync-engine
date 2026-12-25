import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(21)
}

val jitpackVersion = providers.gradleProperty("jitpackVersion").get()
val jitpackGroup = "com.github.gazon1.sync-engine"

dependencies {
    implementation("$jitpackGroup:sync-contract:$jitpackVersion")
    implementation("$jitpackGroup:sync-engine:$jitpackVersion")

    testImplementation(kotlin("test"))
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

// The JVM variant of every published artifact. `:sync-engine` depends on `:sync-contract`,
// so the contract variant must be resolved transitively as well.
val mainJitpackModules =
    mapOf(
        "sync-contract-jvm" to "jar",
        "sync-engine-jvm" to "jar",
    )
val forbiddenJvmModules =
    setOf(
        "sync-contract-android",
        "sync-engine-android",
    )

tasks.register("verifyJitpackClasspaths") {
    group = "verification"
    description =
        "Resolve and verify all JVM JitPack classpaths, variants, " +
        "transitive dependencies and versions."
    doLast {
        verifyJitpackClasspath("compileClasspath", mainJitpackModules, forbiddenJvmModules)
        verifyJitpackClasspath("runtimeClasspath", mainJitpackModules, forbiddenJvmModules)
        verifyJitpackClasspath("testCompileClasspath", mainJitpackModules, forbiddenJvmModules)
        verifyJitpackClasspath("testRuntimeClasspath", mainJitpackModules, forbiddenJvmModules)
    }
}
