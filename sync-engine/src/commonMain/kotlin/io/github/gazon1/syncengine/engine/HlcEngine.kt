package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.HlcStore
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.WallClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owns the HLC ordering/merge algorithm and durable persistence.
 *
 * The node id is consumer-provided and stable. Physical time comes from the
 * [wallClock] and is what gets persisted; the [monotonicClock] is available for
 * elapsed measurement but is never persisted into an HLC.
 *
 * Readiness: persisted state is loaded once, on first use or via [awaitReady].
 * Tick/tock serialize the read-modify-write of the local clock and never persist
 * a clock older than the one already stored.
 */
public class HlcEngine(
    private val nodeId: String,
    private val store: HlcStore,
    private val wallClock: WallClock,
    private val monotonicClock: MonotonicClock? = null,
) {
    private val mutex = Mutex()
    private val saveMutex = Mutex()
    private val ready = CompletableDeferred<Unit>()
    private var last: HlcTimestamp? = null
    private var loaded = false
    private var written: HlcTimestamp? = null

    /** Loads persisted state once. Safe to call concurrently; subsequent calls are no-ops. */
    public suspend fun awaitReady() {
        ensureLoaded()
        ready.await()
    }

    private suspend fun ensureLoaded() {
        mutex.withLock {
            if (!loaded) {
                val restored = store.load(nodeId)
                last = restored
                written = restored
                loaded = true
                ready.complete(Unit)
            }
        }
    }

    /** Mints a timestamp for a local event. */
    public suspend fun tick(): HlcTimestamp {
        ensureLoaded()
        val now = wallClock.nowEpochMillis()
        val next =
            mutex.withLock {
                val previous = last
                val candidate =
                    if (previous == null) {
                        HlcTimestamp(physicalTimeMillis = now, logicalCounter = 0L, nodeId = nodeId)
                    } else {
                        advance(previous, remote = null, nowMillis = now, nodeId = nodeId)
                    }
                last = candidate
                candidate
            }
        persistForward(next)
        return next
    }

    /** Merges a received remote timestamp into the local clock and returns the local result. */
    public suspend fun tock(remote: HlcTimestamp): HlcTimestamp {
        ensureLoaded()
        val now = wallClock.nowEpochMillis()
        val merged =
            mutex.withLock {
                val local = last
                val base =
                    local ?: HlcTimestamp(
                        physicalTimeMillis = remote.physicalTimeMillis,
                        logicalCounter = remote.logicalCounter,
                        nodeId = nodeId,
                    )
                val candidate = advance(base, remote = remote, nowMillis = now, nodeId = nodeId)
                last = candidate
                candidate
            }
        persistForward(merged)
        return merged
    }

    /** The last known local timestamp, or null if none has been minted/loaded. */
    public suspend fun current(): HlcTimestamp? {
        ensureLoaded()
        return mutex.withLock { last }
    }

    /** Elapsed nanos since [sinceNanos] using the monotonic clock; null if none was supplied. */
    public fun elapsedNanos(sinceNanos: Long): Long? =
        monotonicClock?.let { it.nowNanos() - sinceNanos }

    /**
     * The current monotonic reading in nanoseconds, or null when the engine
     * was created without a monotonic clock.
     *
     * Only the difference between two readings is meaningful. The value is
     * never persisted and never leaves the process: the wall clock remains
     * the time of the persisted timestamps.
     */
    public fun monotonicNowNanos(): Long? = monotonicClock?.nowNanos()

    private suspend fun persistForward(timestamp: HlcTimestamp) {
        saveMutex.withLock {
            val already = written
            if (already == null || !timestamp.isNotNewerThan(already)) {
                store.save(timestamp)
                written = timestamp
            }
        }
    }

    /**
     * HLC order: physical time first, then logical counter. Node id is a tiebreak
     * not needed for same-node writes.
     */
    private fun HlcTimestamp.isNotNewerThan(other: HlcTimestamp): Boolean =
        when {
            physicalTimeMillis != other.physicalTimeMillis -> {
                physicalTimeMillis <
                    other.physicalTimeMillis
            }

            else -> {
                logicalCounter <= other.logicalCounter
            }
        }

    internal companion object {
        /**
         * Pure HLC advance. [remote] is null for a local tick.
         *
         * Local event: if wall time advanced past the local physical time, reset the
         * counter; otherwise increment it.
         *
         * Receive: take the max of wall, local and remote physical time; on a tie at
         * the max physical time, take the max counter and add one; otherwise increment
         * the dominating side's counter; if wall time is the unique new maximum, reset.
         */
        fun advance(
            local: HlcTimestamp,
            remote: HlcTimestamp?,
            nowMillis: Long,
            nodeId: String,
        ): HlcTimestamp {
            if (remote == null) {
                return if (nowMillis > local.physicalTimeMillis) {
                    HlcTimestamp(nowMillis, 0L, nodeId)
                } else {
                    HlcTimestamp(local.physicalTimeMillis, local.logicalCounter + 1L, nodeId)
                }
            }

            val localPhys = local.physicalTimeMillis
            val remotePhys = remote.physicalTimeMillis
            val maxPhys = maxOf(nowMillis, localPhys, remotePhys)

            val counter =
                when {
                    maxPhys == localPhys && maxPhys == remotePhys -> {
                        maxOf(local.logicalCounter, remote.logicalCounter) + 1L
                    }

                    maxPhys == localPhys -> {
                        local.logicalCounter + 1L
                    }

                    maxPhys == remotePhys -> {
                        remote.logicalCounter + 1L
                    }

                    else -> {
                        0L
                    }
                }

            return HlcTimestamp(maxPhys, counter, nodeId)
        }
    }
}
