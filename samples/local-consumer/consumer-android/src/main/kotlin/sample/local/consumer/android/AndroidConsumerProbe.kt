package sample.local.consumer.android

import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncValue
import io.github.gazon1.syncengine.engine.PullStatus
import io.github.gazon1.syncengine.engine.PushSummary
import io.github.gazon1.syncengine.engine.SyncCoordinator

/**
 * Compiles a representative Android consumer against the staged Android variants of the
 * production artifacts.
 *
 * The probe uses the public API of both artifacts - the contract types and the engine's
 * public entry points - so the compilation proves that the Android variant carries the
 * same API as the JVM variant and that a consumer can use it without the library's own
 * modules on the classpath.
 */
object AndroidConsumerProbe {
    /** The consumer's own scope. */
    fun scopeOf(
        ownerId: String,
        profileId: String,
    ): SyncScope = SyncScope(ownerId = ownerId, profileId = profileId)

    /** The contract's lossless value algebra. */
    fun text(value: String): SyncValue = SyncValue.Text(value)

    /** The engine's public result types. */
    fun emptyPushSummary(): PushSummary =
        PushSummary(
            processed = 0,
            accepted = 0,
            retried = 0,
            deadLettered = 0,
            releasedClaims = 0,
        )

    fun terminalPullStatus(): PullStatus = PullStatus.COMMITTED

    /** The engine's single-flight coordinator is usable without any platform dependency. */
    suspend fun runOneCycle(): Boolean = SyncCoordinator().requestCycle { }
}
