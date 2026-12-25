package sample.jitpack.android

import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidConsumerProbeTest {
    @Test
    fun publishedArtifactsAreOnTheConsumerClasspath() {
        val artifacts = AndroidConsumerProbe.publishedArtifactsOnClasspath()
        assertTrue(
            "the published sync-contract Android variant is not on the classpath: $artifacts",
            artifacts.any { it.startsWith("sync-contract") },
        )
        assertTrue(
            "the published sync-engine Android variant is not on the classpath: $artifacts",
            artifacts.any { it.startsWith("sync-engine") },
        )
    }
}
