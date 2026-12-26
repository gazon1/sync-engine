package io.github.gazon1.syncengine.contract

import kotlinx.serialization.Serializable

/**
 * Hybrid logical clock timestamp. The engine owns the ordering/merge
 * algorithm; persistence and the stable node id are consumer-provided.
 */
@Serializable
public data class HlcTimestamp(
    /**
     * The physical part of the timestamp, in epoch milliseconds. It comes from
     * the wall clock and may move backwards; the engine keeps the timestamp
     * monotonic anyway.
     */
    val physicalTimeMillis: Long,
    /**
     * The logical counter that separates two events of the same millisecond.
     * It never decreases for a node.
     */
    val logicalCounter: Long,
    /**
     * The identity of the node that minted the timestamp. The consumer owns
     * the identity and persists it.
     */
    val nodeId: String,
) {
    init {
        require(physicalTimeMillis >= 0) { "physicalTimeMillis must not be negative" }
        require(logicalCounter >= 0) { "logicalCounter must not be negative" }
        require(nodeId.isNotBlank()) { "nodeId must not be blank" }
    }
}

/** Durable HLC persistence. Updates must not lose logical increments. */
public interface HlcStore {
    /**
     * Loads the persisted timestamp of [nodeId], or null when the node has no
     * stored timestamp yet. The consumer owns the storage; the engine never
     * writes to it directly.
     *
     * Cancellation propagates to the caller; the engine treats a failed load
     * as a failed readiness, not as a fresh clock.
     */
    public suspend fun load(nodeId: String): HlcTimestamp?

    /**
     * Persists [timestamp] for its node. The implementation must not lose a
     * logical increment: a stored timestamp is never moved backwards.
     *
     * Cancellation propagates to the caller.
     */
    public suspend fun save(timestamp: HlcTimestamp)
}

/** Wall clock used for persisted timestamps and HLC physical time. */
public interface WallClock {
    /**
     * The current epoch time in milliseconds. The value is used for the
     * persisted timestamps and the physical part of the HLC; it is never used
     * to measure an elapsed duration, because it may move backwards.
     */
    public fun nowEpochMillis(): Long
}

/** Monotonic clock used only for elapsed duration, timeouts and in-process deadlines. */
public interface MonotonicClock {
    /**
     * A monotonic reading in nanoseconds. Only the difference between two
     * readings is meaningful; the origin is arbitrary and the value never
     * moves backwards within a process.
     */
    public fun nowNanos(): Long
}
