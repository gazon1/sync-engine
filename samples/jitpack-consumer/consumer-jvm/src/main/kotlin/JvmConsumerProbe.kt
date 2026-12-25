package sample.jitpack

import java.io.File

// Compiles a representative JVM consumer against the published Sync Engine artifacts and
// proves at runtime that the published variants really are on the consumer's classpath.
//
// The published modules carry no public API yet (the synchronization contract is still being
// defined), so this probe asserts the distribution contract - the JitPack artifacts are on the
// classpath of an ordinary JVM consumer - instead of calling library types. The first public
// API usage will be added here.
object JvmConsumerProbe {
    private val classpath: String = System.getProperty("java.class.path") ?: ""

    fun publishedArtifactsOnClasspath(): List<String> =
        classpath.split(File.pathSeparator)
            .filter { entry ->
                entry.contains("sync-contract-jvm") || entry.contains("sync-engine-jvm")
            }
            .map { entry -> entry.substringAfterLast(File.separator) }
}
