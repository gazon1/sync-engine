package io.github.gazon1.syncengine.engine

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex

/**
 * Single-flight cycle coordinator.
 *
 * One cycle runs at a time. Concurrent triggers while a cycle is running are
 * conflated: they do not queue up overlapping mutation cycles and collapse into at
 * most one additional run after the current one finishes. This preserves the
 * "conflated requests" semantics without a generic dependency graph or scheduler.
 *
 * Scope deletion/switch barriers are enforced by the phases via the captured scope
 * incarnation lease and scope-keyed storage; the coordinator only guarantees
 * non-overlap and trigger coalescing.
 */
public class SyncCoordinator {
    private val mutex = Mutex()
    private val triggers = Channel<Unit>(Channel.CONFLATED)

    /**
     * Runs [cycle] as the single active cycle, or conflates this trigger into an
     * already-running cycle.
     *
     * Returns `true` when this call acquired the runner lock and executed the cycle(s);
     * `false` when it was coalesced into a cycle another caller was already running.
     */
    public suspend fun requestCycle(cycle: suspend () -> Unit): Boolean {
        triggers.trySend(Unit)

        if (mutex.tryLock()) {
            try {
                while (true) {
                    val signal = triggers.tryReceive().getOrNull() ?: break
                    cycle()
                }
                return true
            } finally {
                mutex.unlock()
            }
        }

        return false
    }
}
