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
 * allocated when the request enters the coordinator, before the resolution: the
 * request that entered last is the freshest one, and a request that resolves
 * after a newer request was processed is outdated. An outdated request is
 * dropped without touching the pending work. A request that observed that no
 * scope is active anymore is the freshest one: it drops the pending work of the
 * older scoped requests and runs no cycle. The invalidation survives the
 * failure of a running cycle: the tickets that the runner claimed belong to the
 * invalidated work and are not restored. Both the outdated request and the
 * request without a scope advance the order of the processed requests, so that
 * an older request cannot restore work that is gone. The requests without a
 * scope are not part of that order: their tickets carry no sequence number of
 * their own, so the invalidation does not reach them.
 *
 * The single-flight guarantee is local to one coordinator instance. It does not
 * serialize two coordinators, two engine instances or two processes that write the
 * same storage: that boundary belongs to the consumer, which owns the storage and
 * the incarnation lease.
 */
public class SyncCoordinator {
    private class Ticket(
        val key: Any,
        /**
         * The sequence number of the request that owns this ticket.
         *
         * The tickets of the requests without a scope carry [UNSCOPED_SEQUENCE],
         * so that they are never invalidated by a scoped request.
         */
        val sequence: Long,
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
     * It is allocated when the request enters the coordinator and before the
     * request resolves the scope, so it carries the order in which the requests
     * entered the coordinator.
     */
    private var nextSequence: Long = 0L

    /**
     * The sequence number of the last scoped request whose resolution was
     * processed.
     *
     * A request with a smaller sequence number resolved after a newer request
     * and is therefore outdated. The watermark is advanced by every request
     * whose resolution was processed, also by one that found no scope, so that
     * an older request cannot restore a pending scope that is gone.
     */
    private var resolvedSequence: Long = -1L

    /**
     * The sequence number of the newest request that invalidated the pending
     * scoped work because it observed that no scope is active anymore.
     *
     * The boundary survives the failure of a running cycle: the tickets that
     * the runner claimed are restored only if they are not older than this
     * boundary. A claimed ticket is not part of [pendingTickets] anymore, so
     * the invalidation cannot reach it by clearing the pending work.
     */
    private var invalidatedSequence: Long = -1L

    /**
     * Runs [cycle] as the single active cycle, or conflates this trigger into an
     * already-running cycle.
     *
     * Returns `true` when this call acquired the runner lock and executed the cycle(s);
     * `false` when it was coalesced into a cycle another caller was already running.
     */
    public suspend fun requestCycle(cycle: suspend () -> Unit): Boolean {
        val ticket = Ticket(DEFAULT_KEY, UNSCOPED_SEQUENCE)
        stateMutex.withLock {
            addPending(ticket, DEFAULT_KEY)
        }
        return runPending(key = DEFAULT_KEY, owner = ticket) { cycle() } == SyncCycleOutcome.RAN
    }

    /**
     * Runs the cycle of the resolved scope as the single active cycle, or
     * conflates this trigger into an already-running cycle.
     *
     * [resolveCurrentScope] returns the scope that is active at the moment the
     * request is registered. It runs without any lock of the coordinator, so a
     * suspending provider does not block the coordinator and does not hold back
     * the requests that follow it.
     *
     * The request enters the coordinator before the resolution starts, and the
     * sequence number that carries the order of the requests is allocated at
     * that moment. A request whose resolution is processed after a newer
     * request was processed is outdated: it is dropped without touching the
     * pending work and without running a cycle. A request that observes that no
     * scope is active anymore advances the order of the processed requests,
     * drops the pending scoped work of the older requests and runs no cycle. It
     * does not cancel a cycle that is already running, and the invalidation
     * also covers the tickets that the running cycle claimed: the failure of
     * that cycle does not restore them. The tickets of the requests without a
     * scope are not part of that work and survive the invalidation.
     *
     * An exception or a cancellation of the resolution leaves the coordinator
     * unchanged: it propagates to the caller, no ticket is left behind and the
     * order of the processed requests is not advanced.
     */
    internal suspend fun requestScopedCycle(
        resolveCurrentScope: suspend () -> SyncScope?,
        cycle: suspend (SyncScope) -> Unit,
    ): SyncCycleOutcome {
        // The sequence number is allocated under a short critical section: it
        // fixes the order of the request before the resolution suspends.
        val sequence = stateMutex.withLock { nextSequence++ }

        // The resolution runs without any lock of the coordinator.
        val scope = resolveCurrentScope()

        if (scope == null) {
            // No scope is active anymore. The order of the processed requests is
            // advanced, so an older request cannot restore the pending scope
            // that is gone. The pending work of the older requests is dropped
            // as well: this request is the freshest one, and the scope of that
            // work is not active anymore. A cycle that is already running is
            // not touched, only the work that waits for the runner.
            return stateMutex.withLock {
                if (sequence < resolvedSequence) {
                    // A newer request was processed already, so this request is
                    // outdated. It changes nothing: it neither invalidates the
                    // pending work of the newer request nor restores its own.
                    SyncCycleOutcome.COALESCED
                } else {
                    resolvedSequence = sequence
                    // The boundary of the invalidation is remembered, so that
                    // the failure of the running cycle cannot restore the
                    // tickets it claimed: they belong to the work this
                    // request invalidated.
                    invalidatedSequence = sequence
                    // Only the pending scoped work of the older requests is
                    // invalidated. The tickets of the requests without a
                    // scope carry no sequence of their own, so they are not
                    // part of the invalidated work and they survive it.
                    pendingTickets.removeAll { it.sequence < invalidatedSequence }
                    // The key of the pending work follows the tickets that are
                    // left: the pending group is either the group of the
                    // unscoped requests or the group of a scoped request.
                    pendingKey = pendingTickets.firstOrNull()?.key
                    SyncCycleOutcome.SCOPE_GONE
                }
            }
        }

        val ticket = Ticket(scope, sequence)
        val dropped =
            stateMutex.withLock {
                if (sequence < resolvedSequence) {
                    // A newer request resolved the scope already, so this request
                    // is outdated. It is dropped without touching the pending
                    // work: it must not evict the pending work of the newer
                    // request.
                    SyncCycleOutcome.COALESCED
                } else {
                    resolvedSequence = sequence
                    addPending(ticket, scope)
                    null
                }
            }
        if (dropped != null) {
            return dropped
        }

        return runPending(key = scope, owner = ticket) { cycle(scope) }
    }

    /**
     * Runs the pending work of [key] as the single active cycle.
     *
     * The runner lock keeps the cycles of the coordinator from overlapping, and
     * the state lock protects the pending work. The cycle itself runs without
     * any lock of the coordinator.
     */
    private suspend fun runPending(
        key: Any,
        owner: Ticket,
        cycle: suspend () -> Unit,
    ): SyncCycleOutcome {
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
                        requeue(key, claimed, owner)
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
                    owner.cancelled = true
                    pendingTickets.remove(owner)
                    if (pendingTickets.isEmpty()) {
                        pendingKey = null
                    }
                }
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
            // The check and the restore are one atomic operation: a ticket
            // that a newer request invalidated while the cycle was running
            // must not come back, and a ticket of a request that is still
            // current must not be lost.
            val remaining =
                claimed.filter {
                    it !== owner && !it.cancelled && it.sequence >= invalidatedSequence
                }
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

        /** The sequence number of the tickets that no scoped request owns. */
        const val UNSCOPED_SEQUENCE: Long = Long.MAX_VALUE
    }
}
