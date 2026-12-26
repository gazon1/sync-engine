package sample.jitpack

import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.WallClock
import java.io.File

// Compiles a representative JVM consumer against the published Sync Engine artifacts and
// proves at runtime that the published variants really are on the consumer's classpath.
//
// The probe asserts the distribution contract - the JitPack artifacts are on the classpath of
// an ordinary JVM consumer - and it uses the published contract API: a consumer implements the
// clock ports itself and builds its own scope. The scenario that runs the engine itself lives
// in samples/local-consumer, which resolves the same artifacts from a staging repository.
object JvmConsumerProbe {
    private val classpath: String = System.getProperty("java.class.path") ?: ""

    fun publishedArtifactsOnClasspath(): List<String> =
        classpath
            .split(File.pathSeparator)
            .filter { entry ->
                entry.contains("sync-contract-jvm") || entry.contains("sync-engine-jvm")
            }.map { entry -> entry.substringAfterLast(File.separator) }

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
