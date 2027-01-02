package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeProvider
import kotlinx.coroutines.CancellationException

/** Result of an engine sync request. */
public sealed interface SyncCycleResult {
    /** No eligible scope is currently active; nothing ran. */
    public data object NoScope : SyncCycleResult

    /** The request was coalesced into an already-running cycle. */
    public data object Coalesced : SyncCycleResult

    /** A cycle ran to completion (phases may have held or partially failed internally). */
    public data class Ran(
        /** The summary of the push phase, or null when the cycle had no push. */
        val push: PushSummary?,
        /** The result of the pull phase, or null when the cycle had no pull. */
        val pull: PullResult?,
        /**
         * The elapsed duration of the cycle in nanoseconds, or null when the
         * engine was created without a monotonic clock. The duration comes from
         * the monotonic clock, so a wall-clock rollback cannot make it
         * negative.
         */
        val durationNanos: Long?,
    ) : SyncCycleResult
}

/**
 * Transport- and persistence-independent cycle orchestrator.
 *
 * Resolves the active local scope via [scopeProvider] (the engine has no
 * account-selection policy), then runs push then pull through the single-flight
 * [coordinator]. Wall time is used by the phases for persisted timestamps; the
 * [monotonicClock] measures in-process elapsed time for diagnostics/deadlines and is
 * never persisted.
 *
 * The engine owns the identity of a cycle: every cycle gets one opaque cycle id,
 * and the push and pull phases of that cycle receive it, so the diagnostics
 * events of the coordinator, the push phase and the pull phase can be
 * correlated. The id contains no owner, profile, document or credential
 * information; it is unique within this engine instance.
 *
 * Diagnostics: [diagnostics] is optional. The observer is observational only:
 * an ordinary exception of the observer is isolated by the engine and can
 * neither change the result of a cycle nor mask a failure the cycle was already
 * reporting. The engine emits the cycle start and end, the coordination
 * decisions it makes and the cycle id; the phases emit the events of the
 * boundaries they own.
 */
public class SyncEngine(
    private val scopeProvider: SyncScopeProvider,
    private val pushPhase: PushPhase,
    private val pullPhase: PullPhase,
    private val coordinator: SyncCoordinator = SyncCoordinator(),
    private val monotonicClock: MonotonicClock? = null,
    private val diagnostics: SyncDiagnostics? = null,
) {
    /**
     * The counter behind the cycle ids. It is only advanced inside the cycle
     * body, and the coordinator runs one cycle at a time, so the counter needs
     * no additional synchronization.
     */
    private var cycleCounter: Long = 0L

    /** Requests a coalesced sync cycle for the current scope. */
    public suspend fun requestSync(): SyncCycleResult {
        val scope = scopeProvider.currentScope()
        if (scope == null) {
            cycleReporter(null).record(
                SyncDiagnosticStage.COORDINATION,
                SyncDiagnosticOutcome.SKIPPED,
                reasonCode = SyncDiagnosticReasons.NO_SCOPE,
            )
            return SyncCycleResult.NoScope
        }

        // The coordinator runs the cycle at most once for this request; the
        // execution is null when the request was coalesced into a cycle another
        // caller was already running.
        var execution: SyncCycleResult? = null
        coordinator.requestCycle(scope) { execution = runCycle(scope) }

        val result = execution ?: return coalesced()
        if (result == SyncCycleResult.NoScope) {
            cycleReporter(null).record(
                SyncDiagnosticStage.COORDINATION,
                SyncDiagnosticOutcome.SKIPPED,
                reasonCode = SyncDiagnosticReasons.NO_SCOPE,
            )
            return SyncCycleResult.NoScope
        }
        return if (result == SyncCycleResult.Coalesced) coalesced() else result
    }

    /** The result of a request that was coalesced into another cycle. */
    private fun coalesced(): SyncCycleResult {
        cycleReporter(null).record(
            SyncDiagnosticStage.COORDINATION,
            SyncDiagnosticOutcome.SKIPPED,
            reasonCode = SyncDiagnosticReasons.COALESCED,
        )
        return SyncCycleResult.Coalesced
    }

    /**
     * Runs one cycle and reports it.
     *
     * The cycle owns its identity and its diagnostics: the start events are
     * emitted before the phases run, the end event carries the outcome of the
     * cycle and its measured duration.
     */
    private suspend fun runCycle(scope: SyncScope): SyncCycleResult {
        val cycleId = nextCycleId()
        val reporter = cycleReporter(cycleId)
        val cycleStart = monotonicClock?.nowNanos()
        reporter.record(SyncDiagnosticStage.COORDINATION, SyncDiagnosticOutcome.STARTED)
        reporter.record(SyncDiagnosticStage.CYCLE, SyncDiagnosticOutcome.STARTED)

        val execution =
            try {
                executeCycle(scope, cycleId)
            } catch (cancellation: CancellationException) {
                reporter.record(
                    SyncDiagnosticStage.CYCLE,
                    SyncDiagnosticOutcome.CANCELLED,
                    reasonCode = SyncDiagnosticReasons.CANCELLED,
                    durationNanos = reporter.elapsedSince(cycleStart),
                )
                throw cancellation
            } catch (expectedFailure: Throwable) {
                // The cycle left its body with an exception or an error: the outcome
                // of the cycle is FAILED and the original throwable leaves the engine
                // unchanged. The reason code is stable and carries no text of the
                // throwable, so no adapter detail can leak into the diagnostics.
                reporter.record(
                    SyncDiagnosticStage.CYCLE,
                    SyncDiagnosticOutcome.FAILED,
                    reasonCode = SyncDiagnosticReasons.CYCLE_FAILURE,
                    durationNanos = reporter.elapsedSince(cycleStart),
                )
                throw expectedFailure
            }
        val duration = reporter.elapsedSince(cycleStart)
        reporter.record(
            SyncDiagnosticStage.CYCLE,
            execution.outcome,
            reasonCode = execution.reason,
            durationNanos = duration,
        )
        return execution.toResult(duration)
    }

    /**
     * The phases of one cycle.
     *
     * The scope is revalidated before the push and after it: a scope that
     * changed or disappeared under the cycle ends the cycle without touching the
     * state of the new scope.
     */
    private suspend fun executeCycle(
        scope: SyncScope,
        cycleId: String,
    ): CycleExecution {
        val currentScope = scopeProvider.currentScope()
        if (currentScope == null) {
            return CycleExecution.NoScope
        }
        if (currentScope != scope) {
            return CycleExecution.ScopeChanged
        }

        val checkpoint = pullPhase.captureCheckpoint(scope)
        if (checkpoint == null) {
            return CycleExecution.NoCheckpoint
        }

        val push = pushPhase.runWithLease(scope, checkpoint.lease, cycleId)
        val scopeAfterPush = scopeProvider.currentScope()
        if (scopeAfterPush == null) {
            return CycleExecution.ScopeGoneAfterPush(push)
        }
        if (scopeAfterPush != scope) {
            return CycleExecution.ScopeChangedAfterPush(push)
        }

        val pull = pullPhase.run(scope, checkpoint, cycleId)
        return CycleExecution.Completed(push, pull)
    }

    /**
     * What one cycle did and what it reports.
     *
     * The execution is the one representation of the outcome of a cycle: the
     * phases, the diagnostics and the result of the engine are derived from it,
     * so no state of a cycle is carried in more than one place.
     */
    private sealed interface CycleExecution {
        val outcome: SyncDiagnosticOutcome
        val reason: String?

        data object NoScope : CycleExecution {
            override val outcome = SyncDiagnosticOutcome.SKIPPED
            override val reason = SyncDiagnosticReasons.NO_SCOPE
        }

        data object ScopeChanged : CycleExecution {
            override val outcome = SyncDiagnosticOutcome.SKIPPED
            override val reason = SyncDiagnosticReasons.SCOPE_CHANGED
        }

        data object NoCheckpoint : CycleExecution {
            override val outcome = SyncDiagnosticOutcome.FAILED
            override val reason = SyncDiagnosticReasons.NO_LIVE_LEASE
        }

        data class ScopeGoneAfterPush(
            val push: PushSummary,
        ) : CycleExecution {
            override val outcome = SyncDiagnosticOutcome.FAILED
            override val reason = SyncDiagnosticReasons.SCOPE_GONE
        }

        data class ScopeChangedAfterPush(
            val push: PushSummary,
        ) : CycleExecution {
            override val outcome = SyncDiagnosticOutcome.SKIPPED
            override val reason = SyncDiagnosticReasons.SCOPE_CHANGED
        }

        data class Completed(
            val push: PushSummary,
            val pull: PullResult,
        ) : CycleExecution {
            override val outcome = SyncDiagnosticOutcome.SUCCEEDED
            override val reason: String? = null
        }
    }

    private fun CycleExecution.toResult(durationNanos: Long?): SyncCycleResult =
        when (this) {
            CycleExecution.NoScope -> {
                SyncCycleResult.NoScope
            }

            CycleExecution.ScopeChanged -> {
                SyncCycleResult.Coalesced
            }

            CycleExecution.NoCheckpoint -> {
                SyncCycleResult.Ran(
                    push = null,
                    pull =
                        PullResult(
                            PullStatus.SCOPE_GONE,
                            0,
                            0,
                            0,
                            0,
                            SyncDiagnosticReasons.NO_LIVE_LEASE,
                        ),
                    durationNanos = durationNanos,
                )
            }

            is CycleExecution.ScopeGoneAfterPush -> {
                SyncCycleResult.Ran(push, null, durationNanos)
            }

            is CycleExecution.ScopeChangedAfterPush -> {
                SyncCycleResult.Ran(push, null, durationNanos)
            }

            is CycleExecution.Completed -> {
                SyncCycleResult.Ran(push, pull, durationNanos)
            }
        }

    private fun cycleReporter(cycleId: String?): SyncDiagnosticsReporter =
        SyncDiagnosticsReporter(diagnostics, cycleId, monotonicClock)

    private fun nextCycleId(): String {
        cycleCounter += 1
        return "cycle-$cycleCounter"
    }
}
