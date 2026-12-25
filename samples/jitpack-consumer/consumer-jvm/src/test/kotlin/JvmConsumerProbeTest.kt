package sample.jitpack

import kotlin.test.Test
import kotlin.test.assertTrue

class JvmConsumerProbeTest {
    @Test
    fun publishedArtifactsAreOnTheConsumerClasspath() {
        val artifacts = JvmConsumerProbe.publishedArtifactsOnClasspath()
        assertTrue(
            artifacts.any { it.startsWith("sync-contract-jvm") },
            "the published sync-contract JVM variant is not on the classpath: $artifacts",
        )
        assertTrue(
            artifacts.any { it.startsWith("sync-engine-jvm") },
            "the published sync-engine JVM variant is not on the classpath: $artifacts",
        )
    }
}
