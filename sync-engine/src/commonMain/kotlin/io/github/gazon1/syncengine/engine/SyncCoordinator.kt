package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.SyncScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
 *
 * The resolution of the scope is an operation of the consumer and may suspend.
 * The coordinator holds no internal lock while it runs, so a slow or stuck scope
 * provider can neither block the coordinator nor delay the requests that follow
 * it. The order of the scoped requests is carried by a sequence number that is
 * allocated before the resolution: a request that resolves after a newer request
 * was processed is outdated, and it is dropped without touching the pending
 * work.
 *
 * The single-flight guarantee is local to one coordinator instance. It does not
 * serialize two coordinators, two engine instances or two processes that write the
 * same storage: that boundary belongs to the consumer, which owns the storage and
 * the incarnation lease.
 */
public class SyncCoordinator {
    private class Ticket(
        val key: Any,
    ) {
        var cancelled: Boolean = false
    }

    private val stateMutex = Mutex()
    private val runnerMutex = Mutex()
    private val pendingTickets = mutableListOf<Ticket>()
    private var pendingKey: Any? = null

    /**
     * The sequence number of the next scoped request.
     *
     * It is allocated before the request resolves the scope, so it carries the
     * order in which the requests entered the coordinator.
     */
    private var nextSequence: Long = 0L

    /**
     * The sequence number of the last scoped request whose resolution was
     * processed.
     *
     * A request with a smaller sequence number resolved after a newer request
     * and is therefore outdated. The watermark is advanced by every request
     * that resolved, also by one that found no scope, so that an older request
     * cannot restore a pending scope that is gone.
     */
    private var resolvedSequence: Long = -1L

    /**
     * Runs [cycle] as the single active cycle, or conflates this trigger into an
     * already-running cycle.
     *
     * Returns `true` when this call acquired the runner lock and executed the cycle(s);
     * `false` when it was coalesced into a cycle another caller was already running.
     */
    public suspend fun requestCycle(cycle: suspend () -> Unit): Boolean =
        requestCycleByKey(key = DEFAULT_KEY, resolveCurrentKey = null, cycle = cycle) ==
            SyncCycleOutcome.RAN

    /**
     * Runs the cycle of [scope] as the single active cycle, or conflates this
     * trigger into an already-running cycle.
     *
     * [resolveCurrentScope] returns the scope that is active at the moment the
     * request is registered. It runs without any lock of the coordinator, so a
     * suspending provider does not block the coordinator. The order of the
     * requests is carried by a sequence number that is allocated before the
     * resolution: the request that entered the coordinator last is the freshest
     * one, and a request that resolves later is outdated.
     *
     * A request whose captured [scope] is no longer the active scope is dropped.
     * It must not evict the pending request of the scope that is active now, and
     * it must not run a cycle of a scope that is not active anymore.
     */
    internal suspend fun requestCycle(
        scope: SyncScope,
        resolveCurrentScope: suspend () -> SyncScope?,
        cycle: suspend () -> Unit,
    ): SyncCycleOutcome =
        requestCycleByKey(
            key = scope,
            resolveCurrentKey = { resolveCurrentScope() },
            cycle = cycle,
        )

    private suspend fun requestCycleByKey(
        key: Any,
        resolveCurrentKey: (suspend () -> Any?)?,
        cycle: suspend () -> Unit,
    ): SyncCycleOutcome {
        val ticket = Ticket(key)
        val dropped = register(ticket, key, resolveCurrentKey)
        if (dropped != null) {
            return dropped
        }

        var acquired = false
        var ran = false
        try {
            runnerMutex.lock()
            acquired = true
            while (true) {
                val claimed =
                    stateMutex.withLock {
                        if (pendingKey == key && pendingTickets.isNotEmpty()) {
                            val tickets = pendingTickets.toList()
                            pendingTickets.clear()
                            pendingKey = null
                            tickets
                        } else {
                            runnerMutex.unlock()
                            acquired = false
                            null
                        }
                    } ?: break
                ran = true
                try {
                    cycle()
                } catch (expectedFailure: Throwable) {
                    withContext(NonCancellable) {
                        requeue(key, claimed, ticket)
                    }
                    throw expectedFailure
                }
            }
            return if (ran) SyncCycleOutcome.RAN else SyncCycleOutcome.COALESCED
        } finally {
            withContext(NonCancellable) {
                stateMutex.withLock {
                    if (acquired) {
                        runnerMutex.unlock()
                    }
                    ticket.cancelled = true
                    pendingTickets.remove(ticket)
                    if (pendingTickets.isEmpty()) {
                        pendingKey = null
                    }
                }
            }
        }
    }

    /**
     * Registers [ticket] as pending work.
     *
     * Returns the outcome of a request that was dropped instead of registered,
     * or `null` when the request was registered. A request of a scope that is not
     * the active scope anymore is dropped: it would evict the pending request of
     * the active scope and it would run a cycle of a scope that is gone.
     *
     * The resolution of the scope is an operation of the consumer and may
     * suspend. It runs without any lock of the coordinator, so it can neither
     * block the coordinator nor hold back the requests that follow it. The order
     * of the scoped requests is carried by the sequence number, which is
     * allocated before the resolution: a request that resolves after a newer
     * request was processed is outdated and is dropped without touching the
     * pending work.
     */
    private suspend fun register(
        ticket: Ticket,
        key: Any,
        resolveCurrentKey: (suspend () -> Any?)?,
    ): SyncCycleOutcome? {
        if (resolveCurrentKey == null) {
            stateMutex.withLock {
                addPending(ticket, key)
            }
            return null
        }
        // The sequence number is allocated under a short critical section: it
        // fixes the order of the request before the resolution suspends.
        val sequence = stateMutex.withLock { nextSequence++ }

        // The resolution runs without any lock of the coordinator.
        val currentKey = resolveCurrentKey()

        return stateMutex.withLock {
            if (sequence < resolvedSequence) {
                // A newer request resolved the scope already, so this request is
                // outdated. It is dropped without touching the pending work: it
                // must not evict the pending work of the newer request.
                return@withLock SyncCycleOutcome.COALESCED
            }
            resolvedSequence = sequence
            if (currentKey == null) {
                // No scope is active anymore. The watermark is advanced, so an
                // older request cannot restore the pending scope that is gone.
                SyncCycleOutcome.SCOPE_GONE
            } else if (currentKey != key) {
                // The captured scope is not the active scope anymore.
                SyncCycleOutcome.SCOPE_SUPERSEDED
            } else {
                addPending(ticket, key)
                null
            }
        }
    }

    /** Adds [ticket] to the pending work. The caller holds the state mutex. */
    private fun addPending(
        ticket: Ticket,
        key: Any,
    ) {
        if (pendingKey != key) {
            pendingTickets.clear()
        }
        pendingKey = key
        pendingTickets += ticket
    }

    private suspend fun requeue(
        key: Any,
        claimed: List<Ticket>,
        owner: Ticket,
    ) {
        stateMutex.withLock {
            val remaining = claimed.filter { it !== owner && !it.cancelled }
            if (remaining.isEmpty()) return@withLock
            if (pendingKey != null && pendingKey != key) return@withLock
            pendingKey = key
            for (ticket in remaining) {
                if (ticket !in pendingTickets) {
                    pendingTickets += ticket
                }
            }
        }
    }

    private companion object {
        val DEFAULT_KEY: Any = Any()
    }
}
