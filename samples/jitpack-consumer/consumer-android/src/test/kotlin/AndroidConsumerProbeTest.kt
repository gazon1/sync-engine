package sample.jitpack.android

import org.junit.Assert.assertEquals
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

    @Test
    fun theConsumerImplementsTheClockPortsOfThePublishedContract() {
        assertEquals(
            1_700_000_000_000L,
            AndroidConsumerProbe.fixedWallClock(1_700_000_000_000L).nowEpochMillis(),
        )
        assertEquals(42L, AndroidConsumerProbe.fixedMonotonicClock(42L).nowNanos())
    }

    @Test
    fun theConsumerBuildsItsOwnScope() {
        val scope = AndroidConsumerProbe.scope(ownerId = "owner", profileId = "profile")
        assertEquals("owner", scope.ownerId)
        assertEquals("profile", scope.profileId)
    }
}
