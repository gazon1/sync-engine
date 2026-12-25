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
        requestCycleByKey(DEFAULT_KEY, cycle)

    internal suspend fun requestCycle(
        scope: SyncScope,
        cycle: suspend () -> Unit,
    ): Boolean = requestCycleByKey(scope, cycle)

    private suspend fun requestCycleByKey(
        key: Any,
        cycle: suspend () -> Unit,
    ): Boolean {
        val ticket = Ticket(key)
        stateMutex.withLock {
            if (pendingKey != key) {
                pendingTickets.clear()
            }
            pendingKey = key
            pendingTickets += ticket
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
            return ran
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
