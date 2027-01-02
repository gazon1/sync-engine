package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import io.github.gazon1.syncengine.contract.SyncDiagnostics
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
 * Runs push then pull for the active local scope through the single-flight
 * [coordinator]. The engine has no account-selection policy: it delegates the
 * resolution of the active scope to [scopeProvider] and the coordinator
 * resolves it inside the coordinator, so that the order of the requests is the
 * order in which they entered the coordinator. Wall time is used by the phases
 * for persisted timestamps; the [monotonicClock] measures in-process elapsed time
 * for diagnostics/deadlines and is never persisted.
 *
 * The engine owns the identity of a cycle: every cycle gets one opaque cycle id,
 * and the push and pull phases of that cycle receive it, so the diagnostics
 * events of the coordinator, the push phase and the pull phase can be
 * correlated. The id contains no owner, profile, document or credential
 * information; it is unique within this engine instance.
 *
 * Concurrent calls to the same engine instance are supported: they coalesce into
 * at most one follow-up cycle. The single-flight guarantee is local to this
 * instance. It does not serialize two engine instances, two coordinators or two
 * processes that write the same storage, and it does not fence a writer. A
 * consumer must therefore route every trigger (foreground, background, manual)
 * through one shared engine instance per persistence context, and every adapter
 * must still validate the captured lease atomically with each protected
 * mutation.
 *
 * The scope provider is called outside the internal locks of the coordinator. A
 * suspending or slow provider stops neither the running cycle nor the requests
 * that follow it, and an exception of the provider propagates to the caller
 * unchanged instead of being reported as a missing scope. A request that
 * observes that no scope is active participates in the order of the requests
 * like every other request: it is neither a missing scope of the engine alone
 * nor a request that restores the work of an older request.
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

    /**
     * The decision that a sync request reached.
     *
     * The cycle body decides what happened inside the cycle, and the coordinator
     * decides whether the request ran a cycle at all. Both are folded into one
     * decision, so that the public result and the reported reason of the
     * request are derived from a single place.
     */
    private sealed interface Decision {
        /** The cycle ran and reports the payloads of its phases. */
        data class Ran(
            /** The summary of the push phase, or null when the cycle had no push. */
            val push: PushSummary?,
            /** The result of the pull phase, or null when the cycle had no pull. */
            val pull: PullResult?,
        ) : Decision

        /** The request ran no cycle of its own. */
        data class Skipped(
            /** The stable reason code of the request. */
            val reason: String,
            /** The public result of the request. */
            val result: SyncCycleResult,
        ) : Decision
    }

    /** Requests a coalesced sync cycle for the current scope. */
    public suspend fun requestSync(): SyncCycleResult {
        val clock = monotonicClock

        // The decision of the request and the diagnostics of its cycle. The
        // body of the cycle runs at most once per request: it belongs to the
        // caller that owns the runner. Until the body runs, the request is a
        // coalesced one.
        var decision: Decision =
            Decision.Skipped(SyncDiagnosticReasons.COALESCED, SyncCycleResult.Coalesced)
        var cycleOutcome = SyncDiagnosticOutcome.SUCCEEDED
        var cycleReason: String? = null
        var cycleDurationNanos: Long? = null

        // The scope is resolved by the coordinator, not by the engine: the
        // coordinator allocates the order of the requests before it resolves the
        // scope, so a request that observed that no scope is active participates
        // in that order as well.
        val outcome =
            coordinator.requestScopedCycle(
                resolveCurrentScope = { scopeProvider.currentScope() },
            ) { scope ->
                val cycleId = nextCycleId()
                val reporter = cycleReporter(cycleId)
                val cycleStart = clock?.nowNanos()
                reporter.record(SyncDiagnosticStage.COORDINATION, SyncDiagnosticOutcome.STARTED)
                reporter.record(SyncDiagnosticStage.CYCLE, SyncDiagnosticOutcome.STARTED)
                try {
                    val currentScope = scopeProvider.currentScope()
                    if (currentScope == null) {
                        decision =
                            Decision.Skipped(
                                SyncDiagnosticReasons.NO_SCOPE,
                                SyncCycleResult.NoScope,
                            )
                        cycleOutcome = SyncDiagnosticOutcome.SKIPPED
                        cycleReason = SyncDiagnosticReasons.NO_SCOPE
                        return@requestScopedCycle
                    }
                    if (currentScope != scope) {
                        decision =
                            Decision.Skipped(
                                SyncDiagnosticReasons.SCOPE_CHANGED,
                                SyncCycleResult.Coalesced,
                            )
                        cycleOutcome = SyncDiagnosticOutcome.SKIPPED
                        cycleReason = SyncDiagnosticReasons.SCOPE_CHANGED
                        return@requestScopedCycle
                    }

                    val checkpoint = pullPhase.captureCheckpoint(scope)
                    if (checkpoint == null) {
                        decision =
                            Decision.Ran(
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
                            )
                        cycleOutcome = SyncDiagnosticOutcome.FAILED
                        cycleReason = SyncDiagnosticReasons.NO_LIVE_LEASE
                        return@requestScopedCycle
                    }

                    val push = pushPhase.runWithLease(scope, checkpoint.lease, cycleId)
                    val scopeAfterPush = scopeProvider.currentScope()
                    if (scopeAfterPush == null) {
                        // The scope is gone after the push: the push happened,
                        // the pull did not.
                        decision = Decision.Ran(push = push, pull = null)
                        cycleOutcome = SyncDiagnosticOutcome.FAILED
                        cycleReason = SyncDiagnosticReasons.SCOPE_GONE
                        return@requestScopedCycle
                    }
                    if (scopeAfterPush != scope) {
                        // The scope changed after the push: the push happened,
                        // the pull did not.
                        decision = Decision.Ran(push = push, pull = null)
                        cycleOutcome = SyncDiagnosticOutcome.SKIPPED
                        cycleReason = SyncDiagnosticReasons.SCOPE_CHANGED
                        return@requestScopedCycle
                    }
                    decision =
                        Decision.Ran(
                            push = push,
                            pull = pullPhase.run(scope, checkpoint, cycleId),
                        )
                } catch (cancellation: CancellationException) {
                    cycleOutcome = SyncDiagnosticOutcome.CANCELLED
                    cycleReason = SyncDiagnosticReasons.CANCELLED
                    throw cancellation
                } catch (expectedFailure: Throwable) {
                    // The cycle left its body with an exception or an error: the outcome of
                    // the cycle is FAILED and the original throwable leaves the engine
                    // unchanged. The reason code is stable and carries no text of the
                    // throwable, so no adapter detail can leak into the diagnostics.
                    cycleOutcome = SyncDiagnosticOutcome.FAILED
                    cycleReason = SyncDiagnosticReasons.CYCLE_FAILURE
                    throw expectedFailure
                } finally {
                    val duration = reporter.elapsedSince(cycleStart)
                    cycleDurationNanos = duration
                    reporter.record(
                        SyncDiagnosticStage.CYCLE,
                        cycleOutcome,
                        reasonCode = cycleReason,
                        durationNanos = duration,
                    )
                }
            }

        // A request that ran no cycle of its own was either coalesced into the
        // cycle of another caller or dropped, because it observed that no scope
        // is active anymore. The coordinator reports the dropped request, and
        // such a request never ran a cycle of its own.
        val finalDecision =
            if (decision is Decision.Ran || outcome != SyncCycleOutcome.SCOPE_GONE) {
                decision
            } else {
                Decision.Skipped(SyncDiagnosticReasons.NO_SCOPE, SyncCycleResult.NoScope)
            }

        return when (val current = finalDecision) {
            is Decision.Ran -> {
                SyncCycleResult.Ran(current.push, current.pull, cycleDurationNanos)
            }

            is Decision.Skipped -> {
                cycleReporter(null).record(
                    SyncDiagnosticStage.COORDINATION,
                    SyncDiagnosticOutcome.SKIPPED,
                    reasonCode = current.reason,
                )
                current.result
            }
        }
    }

    private fun cycleReporter(cycleId: String?): SyncDiagnosticsReporter =
        SyncDiagnosticsReporter(diagnostics, cycleId, monotonicClock)

    private fun nextCycleId(): String {
        cycleCounter += 1
        return "cycle-$cycleCounter"
    }
}
