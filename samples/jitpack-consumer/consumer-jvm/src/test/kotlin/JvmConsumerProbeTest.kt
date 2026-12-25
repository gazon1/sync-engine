package sample.jitpack

import kotlin.test.Test
import kotlin.test.assertEquals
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

    @Test
    fun theConsumerImplementsTheClockPortsOfThePublishedContract() {
        assertEquals(
            1_700_000_000_000L,
            JvmConsumerProbe.fixedWallClock(1_700_000_000_000L).nowEpochMillis(),
        )
        assertEquals(42L, JvmConsumerProbe.fixedMonotonicClock(42L).nowNanos())
    }

    @Test
    fun theConsumerBuildsItsOwnScope() {
        val scope = JvmConsumerProbe.scope(ownerId = "owner", profileId = "profile")
        assertEquals("owner", scope.ownerId)
        assertEquals("profile", scope.profileId)
    }
}
