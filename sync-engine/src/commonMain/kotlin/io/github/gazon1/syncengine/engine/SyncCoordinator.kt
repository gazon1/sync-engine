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
 * Once a follow-up is claimed by the active runner, cancellation of the caller
 * that registered it does not cancel that coordinator-owned cycle.
 *
 * Scope deletion/switch barriers are enforced by the phases via the captured scope
 * incarnation lease and scope-keyed storage; the coordinator only guarantees
 * non-overlap and trigger coalescing.
 */
public class SyncCoordinator {
    /**
     * A registered trigger.
     *
     * The ticket is the identity of one waiting trigger: the coordinator removes
     * it when the trigger is done or cancelled, so a cancelled trigger never
     * schedules a cycle of its own.
     */
    private class Ticket {
        var cancelled: Boolean = false
    }

    /**
     * The triggers that wait for the next run.
     *
     * The group carries the key of its triggers: a trigger of another key
     * supersedes the group, because the work of the old scope must not be run
     * under the new one.
     */
    private class Pending(
        val key: Any,
        val tickets: MutableList<Ticket>,
    )

    // Protects pending trigger registration/removal; never held across cycle code.
    private val stateMutex = Mutex()

    // Single-flight ownership, independent of the short state transitions above.
    private val runnerMutex = Mutex()
    private var pending: Pending? = null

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
        val ticket = Ticket()
        stateMutex.withLock {
            val current = pending
            val group =
                if (current == null || current.key != key) {
                    Pending(key, mutableListOf()).also { pending = it }
                } else {
                    current
                }
            group.tickets += ticket
        }

        var acquired = false
        var ran = false
        try {
            runnerMutex.lock()
            acquired = true
            while (true) {
                val claimed =
                    stateMutex.withLock {
                        val current = pending
                        if (current != null && current.key == key && current.tickets.isNotEmpty()) {
                            val tickets = current.tickets.toList()
                            pending = null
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
                    val current = pending
                    if (current != null) {
                        current.tickets.remove(ticket)
                        if (current.tickets.isEmpty()) {
                            pending = null
                        }
                    }
                }
            }
        }
    }

    /**
     * Puts the triggers of a failed cycle back into the pending group, so that
     * they run after the failed cycle instead of being lost with it.
     */
    private suspend fun requeue(
        key: Any,
        claimed: List<Ticket>,
        owner: Ticket,
    ) {
        stateMutex.withLock {
            val remaining = claimed.filter { it !== owner && !it.cancelled }
            if (remaining.isEmpty()) return@withLock
            val current = pending
            if (current != null && current.key != key) return@withLock
            val group =
                current ?: Pending(key, mutableListOf()).also { pending = it }
            for (ticket in remaining) {
                if (ticket !in group.tickets) {
                    group.tickets += ticket
                }
            }
        }
    }

    private companion object {
        val DEFAULT_KEY: Any = Any()
    }
}
