package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncScopeProvider

/** Result of an engine sync request. */
public sealed interface SyncCycleResult {
    /** No eligible scope is currently active; nothing ran. */
    public data object NoScope : SyncCycleResult

    /** The request was coalesced into an already-running cycle. */
    public data object Coalesced : SyncCycleResult

    /** A cycle ran to completion (phases may have held or partially failed internally). */
    public data class Ran(
        val push: PushSummary?,
        val pull: PullResult?,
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
 */
public class SyncEngine(
    private val scopeProvider: SyncScopeProvider,
    private val pushPhase: PushPhase,
    private val pullPhase: PullPhase,
    private val coordinator: SyncCoordinator = SyncCoordinator(),
    private val monotonicClock: MonotonicClock? = null,
    private val diagnostics: SyncDiagnostics? = null,
) {
    /** Requests a coalesced sync cycle for the current scope. */
    public suspend fun requestSync(): SyncCycleResult {
        val scope = scopeProvider.currentScope() ?: return SyncCycleResult.NoScope

        val clock = monotonicClock
        val startNanos = clock?.nowNanos()

        var pushSummary: PushSummary? = null
        var pullResult: PullResult? = null

        val ran =
            coordinator.requestCycle(scope) {
                pushSummary = pushPhase.run(scope)
                pullResult = pullPhase.run(scope)
            }

        val durationNanos =
            if (clock != null && startNanos != null) {
                clock.nowNanos() - startNanos
            } else {
                null
            }

        try {
            diagnostics?.record(
                SyncDiagnosticEvent(
                    cycleId = null,
                    operationId = null,
                    stage = SyncDiagnosticStage.CYCLE,
                    outcome =
                        if (ran) {
                            SyncDiagnosticOutcome.SUCCEEDED
                        } else {
                            SyncDiagnosticOutcome.SKIPPED
                        },
                    durationNanos = durationNanos,
                ),
            )
        } catch (_: Throwable) {
            // Diagnostic observers cannot affect the cycle result.
        }

        return if (ran) {
            SyncCycleResult.Ran(pushSummary, pullResult, durationNanos)
        } else {
            SyncCycleResult.Coalesced
        }
    }
}
