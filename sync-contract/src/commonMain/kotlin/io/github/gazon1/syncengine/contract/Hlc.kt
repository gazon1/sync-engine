package io.github.gazon1.syncengine.contract

import kotlinx.serialization.Serializable

/**
 * Hybrid logical clock timestamp. The engine owns the ordering/merge
 * algorithm; persistence and the stable node id are consumer-provided.
 */
@Serializable
public data class HlcTimestamp(
    val physicalTimeMillis: Long,
    val logicalCounter: Long,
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
    public suspend fun load(nodeId: String): HlcTimestamp?

    public suspend fun save(timestamp: HlcTimestamp)
}

/** Wall clock used for persisted timestamps and HLC physical time. */
public interface WallClock {
    public fun nowEpochMillis(): Long
}

/** Monotonic clock used only for elapsed duration, timeouts and in-process deadlines. */
public interface MonotonicClock {
    public fun nowNanos(): Long
}
