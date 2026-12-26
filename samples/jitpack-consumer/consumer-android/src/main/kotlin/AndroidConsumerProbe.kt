package sample.jitpack.android

import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.WallClock

// Compiles a representative Android consumer against the published Sync Engine artifacts and
// proves at runtime that the published Android variants really are on the consumer's classpath.
//
// The probe asserts the distribution contract - the JitPack artifacts are on the classpath of an
// ordinary Android consumer - and it uses the published contract API: a consumer implements the
// clock ports itself and builds its own scope. The scenario that runs the engine itself lives in
// samples/local-consumer, which resolves the same artifacts from a staging repository.
object AndroidConsumerProbe {
    /**
     * The artifacts Gradle resolved for the consumer's unit-test runtime classpath.
     *
     * The Android unit-test runner does not expose the resolved classpath as
     * `java.class.path`, so the build hands the resolved artifact names to the test through
     * the `jitpack.runtimeArtifacts` system property.
     */
    fun publishedArtifactsOnClasspath(): List<String> =
        (System.getProperty("jitpack.runtimeArtifacts") ?: "")
            .split(",")
            .filter { it.isNotBlank() }

    /** The consumer implements the wall clock port of the published contract. */
    fun fixedWallClock(epochMillis: Long): WallClock =
        object : WallClock {
            override fun nowEpochMillis(): Long = epochMillis
        }

    /** The consumer implements the monotonic clock port of the published contract. */
    fun fixedMonotonicClock(nanos: Long): MonotonicClock =
        object : MonotonicClock {
            override fun nowNanos(): Long = nanos
        }

    /** The scope of the consumer: the identity boundary of every synchronized document. */
    fun scope(
        ownerId: String,
        profileId: String,
    ): SyncScope = SyncScope(ownerId = ownerId, profileId = profileId)
}
