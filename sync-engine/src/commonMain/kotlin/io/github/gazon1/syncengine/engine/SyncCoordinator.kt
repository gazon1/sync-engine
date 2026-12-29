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
     * request is registered. The resolution and the registration happen together,
     * so the registration order is the resolution order: the request that
     * resolved the active scope last is the freshest one.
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
        stateMutex.lock()
        try {
            val currentKey = resolveCurrentKey()
            if (currentKey != key) {
                return if (currentKey == null) {
                    SyncCycleOutcome.SCOPE_GONE
                } else {
                    SyncCycleOutcome.SCOPE_SUPERSEDED
                }
            }
            addPending(ticket, key)
            return null
        } finally {
            stateMutex.unlock()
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
