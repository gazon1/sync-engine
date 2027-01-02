package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursorStore
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncInFlightMarker
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncScopedPatch
import io.github.gazon1.syncengine.contract.SyncStorage
import io.github.gazon1.syncengine.contract.SyncTransport
import io.github.gazon1.syncengine.contract.WallClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Default maximum outbound attempts before a retryable failure is dead-lettered. */
public const val DEFAULT_MAX_ATTEMPTS: Int = 5

/** Default claim/push batch size. */
public const val DEFAULT_PUSH_BATCH_LIMIT: Int = 100

/** Summary of one push phase run, for tests and diagnostics. */
public data class PushSummary(
    /** The number of outbox records the phase handled. */
    val processed: Int,
    /** The number of records the server accepted. */
    val accepted: Int,
    /**
     * The number of records that keep their identity and are retried later:
     * a transient failure or an ambiguous delivery.
     */
    val retried: Int,
    /** The number of records that were shelved as dead letters. */
    val deadLettered: Int,
)

/** The summary of a push cycle that had no work to do. */
private val EMPTY_PUSH_SUMMARY: PushSummary = PushSummary(0, 0, 0, 0)

/**
 * Transport-independent push phase: claim pending outbox rows for the active
 * profile together with same-owner account-scope rows, send one batch, settle
 * per-patch outcomes with the in-flight guard, preserve each record's original
 * scope and retry identity/budget, distinguish dead-letter kinds, and always
 * release claims on exit.
 *
 * Concrete Supabase/RPC mapping, Room DAOs and auth stay in the consuming app; this
 * phase talks only to [SyncTransport] and [SyncStorage].
 *
 * Diagnostics: the phase emits its own typed events at the boundaries it owns
 * (claim, transport request, per-patch settlement, dead-letter shelving, scope
 * loss, cancellation). The events carry the correlation id of the cycle, the id
 * of the patch they are about and a stable reason code; they never carry a
 * payload, a credential or an owner identifier. [diagnostics] is optional:
 * without an observer the phase behaves exactly the same, only without the
 * events.
 */
public class PushPhase(
    private val transport: SyncTransport,
    private val storage: SyncStorage,
    private val cursorStore: SyncCursorStore,
    private val wallClock: WallClock,
    private val diagnostics: SyncDiagnostics? = null,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val batchLimit: Int = DEFAULT_PUSH_BATCH_LIMIT,
) {
    init {
        require(maxAttempts > 0) { "maxAttempts must be positive: $maxAttempts" }
        require(batchLimit > 0) { "batchLimit must be positive: $batchLimit" }
    }

    /**
     * Runs one push cycle for [scope]. Returns a summary. Cancellation releases the
     * claimed rows and rethrows [CancellationException].
     *
     * [cycleId] correlates the emitted diagnostics events with the other stages of
     * the same cycle. It is optional: a standalone phase run has no cycle
     * identity and emits events without one.
     */
    public suspend fun run(
        scope: SyncScope,
        cycleId: String? = null,
    ): PushSummary {
        val lease = cursorStore.captureLease(scope) ?: return EMPTY_PUSH_SUMMARY
        return runWithLease(scope, lease, cycleId)
    }

    internal suspend fun runWithLease(
        scope: SyncScope,
        lease: SyncScopeLease,
        cycleId: String? = null,
    ): PushSummary {
        val reporter = SyncDiagnosticsReporter(diagnostics, cycleId)
        var claimed: List<SyncOutboxRecord> = emptyList()
        var failure: Throwable? = null
        var cleanupFailure: Throwable? = null

        val summary =
            try {
                currentCoroutineContext().ensureActive()
                claimed = claim(scope, lease, reporter)
                currentCoroutineContext().ensureActive()
                reporter.record(
                    SyncDiagnosticStage.CLAIM,
                    if (claimed.isEmpty()) {
                        SyncDiagnosticOutcome.SKIPPED
                    } else {
                        SyncDiagnosticOutcome.SUCCEEDED
                    },
                    reasonCode =
                        if (claimed.isEmpty()) {
                            SyncDiagnosticReasons.NO_PENDING_WORK
                        } else {
                            null
                        },
                )
                if (claimed.isEmpty()) {
                    EMPTY_PUSH_SUMMARY
                } else {
                    runClaimed(scope, lease, claimed, reporter)
                }
            } catch (expectedError: Throwable) {
                failure = expectedError
                if (expectedError is CancellationException) {
                    reporter.record(
                        SyncDiagnosticStage.PUSH,
                        SyncDiagnosticOutcome.CANCELLED,
                        reasonCode = SyncDiagnosticReasons.CANCELLED,
                    )
                }
                throw expectedError
            } finally {
                if (claimed.isNotEmpty()) {
                    cleanupFailure = releaseClaims(scope, lease, claimed)
                    val cleanup = cleanupFailure
                    val primaryFailure = failure
                    if (cleanup != null && primaryFailure != null && primaryFailure !== cleanup) {
                        // The failure of the cycle is the one that propagates; a failed
                        // cleanup is attached to it and never replaces it.
                        primaryFailure.addSuppressed(cleanup)
                    }
                }
            }

        val cleanup = cleanupFailure
        if (cleanup != null) {
            // The cycle itself succeeded, so the failure of the cleanup is the only
            // failure there is to report.
            throw cleanup
        }
        return summary
    }

    /**
     * Claims the pending outbox rows of the cycle.
     *
     * The claim call runs in a [NonCancellable] block: claiming mutates the
     * storage before the result reaches us, so the exact claimed records have to
     * be captured before a cancellation is observed. The cleanup of
     * [runWithLease] then releases them under the same lease and with their
     * original scopes.
     */
    private suspend fun claim(
        scope: SyncScope,
        lease: SyncScopeLease,
        reporter: SyncDiagnosticsReporter,
    ): List<SyncOutboxRecord> {
        reporter.record(SyncDiagnosticStage.CLAIM, SyncDiagnosticOutcome.STARTED)
        return withContext(NonCancellable) {
            storage.claimOutbox(
                scope = scope,
                limit = batchLimit,
                nowEpochMillis = wallClock.nowEpochMillis(),
                includeSameOwnerAccountScope = true,
                lease = lease,
            )
        }
    }

    /**
     * What the phase does with one claimed record, together with the diagnostic
     * facts of the outcome it classified.
     *
     * The decision is a pure value: it is derived from the record and the
     * outcome alone and carries no side effect of its own.
     */
    private sealed interface Decision {
        /** The typed outcome the phase reports for the classified result. */
        val diagnosticOutcome: SyncDiagnosticOutcome

        /** The stable engine reason code of the classified result. */
        val diagnosticReason: String

        /** The outcome is settled through the guarded settlement of the adapter. */
        data class Settle(
            val outcome: PushOutcome,
            override val diagnosticOutcome: SyncDiagnosticOutcome,
            override val diagnosticReason: String,
        ) : Decision

        /** The record is shelved as a dead letter. */
        data class DeadLetter(
            val record: SyncDeadLetterRecord,
            override val diagnosticOutcome: SyncDiagnosticOutcome,
            override val diagnosticReason: String,
        ) : Decision
    }

    private suspend fun runClaimed(
        scope: SyncScope,
        lease: SyncScopeLease,
        claimed: List<SyncOutboxRecord>,
        reporter: SyncDiagnosticsReporter,
    ): PushSummary {
        if (!cursorStore.isLeaseCurrent(scope, lease)) {
            reportScopeGone(reporter)
            return PushSummary(claimed.size, 0, 0, 0)
        }

        val outcomes = obtainOutcomes(scope, claimed, lease, reporter)
        currentCoroutineContext().ensureActive()
        if (!cursorStore.isLeaseCurrent(scope, lease)) {
            reportScopeGone(reporter)
            return PushSummary(claimed.size, 0, 0, 0)
        }

        val byPatchId = outcomes.associateBy { it.patchId }
        val settleable = mutableListOf<PushOutcome>()
        val deadLetters = mutableListOf<SyncDeadLetterRecord>()
        val timestamp = wallClock.nowEpochMillis()
        var accepted = 0
        var retried = 0

        for (record in claimed) {
            val patchId = record.patch.patchId
            val resolved =
                byPatchId[patchId]
                    ?: PushOutcome.DeliveryUnknown(patchId, SyncDiagnosticReasons.MISSING_RESPONSE)
            val decision = decide(record, resolved, timestamp)
            reporter.record(
                SyncDiagnosticStage.PUSH,
                decision.diagnosticOutcome,
                operationId = patchId,
                reasonCode = decision.diagnosticReason,
            )
            when (decision) {
                is Decision.Settle -> {
                    settleable += decision.outcome
                    when (decision.outcome) {
                        is PushOutcome.Accepted -> accepted++

                        is PushOutcome.RetryableFailure,
                        is PushOutcome.DeliveryUnknown,
                        -> retried++

                        is PushOutcome.Conflict,
                        is PushOutcome.TerminalRejected,
                        -> Unit
                    }
                }

                is Decision.DeadLetter -> {
                    deadLetters += decision.record
                }
            }
        }

        if (settleable.isNotEmpty()) {
            storage.settlePushOutcomes(
                scope = scope,
                outcomes = settleable,
                // The marker of a claimed patch is always that patch's id, matching
                // the guard the guarded shadow update compares
                // (in_flight_patch_id = :patchId); the adapter stores the same patch
                // id in the shadow's in-flight marker.
                expectedInFlightMarkers =
                    claimed.associate {
                        it.patch.patchId to
                            SyncInFlightMarker(it.patch.patchId)
                    },
                recordScopes = claimed.associate { it.patch.patchId to it.scope },
                lease = lease,
            )
            reporter.record(SyncDiagnosticStage.SETTLE, SyncDiagnosticOutcome.SUCCEEDED)
            if (!cursorStore.isLeaseCurrent(scope, lease)) {
                reportScopeGone(reporter)
                return PushSummary(claimed.size, 0, 0, 0)
            }
        }
        var deadLettered = 0
        for (deadLetter in deadLetters) {
            if (storage.shelve(scope, deadLetter, lease)) {
                deadLettered++
                reporter.record(
                    SyncDiagnosticStage.SETTLE,
                    SyncDiagnosticOutcome.FAILED,
                    operationId = deadLetter.operationId,
                    reasonCode = reasonOfDeadLetter(deadLetter.kind),
                )
            } else if (!cursorStore.isLeaseCurrent(scope, lease)) {
                // The cycle's lease is gone; stop without further mutations.
                reportScopeGone(reporter)
                return PushSummary(claimed.size, 0, 0, 0)
            }
            // Lease is current: the dead letter was skipped because the outbox
            // record, shadow or in-flight marker no longer matches this stale
            // response. Continue with the remaining independent operations.
        }

        reporter.record(SyncDiagnosticStage.PUSH, SyncDiagnosticOutcome.SUCCEEDED)

        return PushSummary(
            processed = claimed.size,
            accepted = accepted,
            retried = retried,
            deadLettered = deadLettered,
        )
    }

    /**
     * Classifies one claimed record. The classification preserves the operation
     * identity, the original scope and the retry budget of the record.
     *
     * The function is pure: it reads the record and the outcome and returns the
     * decision. The phase emits the diagnostics of the decision afterwards.
     */
    private fun decide(
        record: SyncOutboxRecord,
        resolved: PushOutcome,
        timestamp: Long,
    ): Decision =
        when (resolved) {
            is PushOutcome.Accepted -> {
                Decision.Settle(
                    outcome = resolved,
                    diagnosticOutcome = SyncDiagnosticOutcome.SUCCEEDED,
                    diagnosticReason = SyncDiagnosticReasons.ACCEPTED,
                )
            }

            is PushOutcome.Conflict -> {
                // Lost optimistic-concurrency race: not a terminal rejection.
                Decision.Settle(
                    outcome = resolved,
                    diagnosticOutcome = SyncDiagnosticOutcome.SUPERSEDED,
                    diagnosticReason = SyncDiagnosticReasons.CONFLICT,
                )
            }

            is PushOutcome.TerminalRejected -> {
                Decision.DeadLetter(
                    record =
                        deadLetter(
                            record = record,
                            kind = DeadLetterKind.TERMINAL_OUTBOUND_REJECTION,
                            reasonCode = resolved.reasonCode,
                            attempts = record.attempt + 1,
                            timestamp = timestamp,
                        ),
                    diagnosticOutcome = SyncDiagnosticOutcome.FAILED,
                    diagnosticReason = SyncDiagnosticReasons.TERMINAL_REJECTION,
                )
            }

            is PushOutcome.RetryableFailure -> {
                retryDecision(
                    record = record,
                    outcome = resolved,
                    reasonCode = resolved.reasonCode,
                    diagnosticOutcome = SyncDiagnosticOutcome.RETRYING,
                    diagnosticReason = SyncDiagnosticReasons.RETRYABLE_FAILURE,
                    timestamp = timestamp,
                )
            }

            is PushOutcome.DeliveryUnknown -> {
                retryDecision(
                    record = record,
                    outcome = resolved,
                    reasonCode = resolved.reasonCode,
                    diagnosticOutcome = SyncDiagnosticOutcome.UNKNOWN,
                    diagnosticReason = SyncDiagnosticReasons.DELIVERY_UNKNOWN,
                    timestamp = timestamp,
                )
            }
        }

    /**
     * The decision for an outcome that keeps the operation alive: the record is
     * settled and retried later, or its retry budget is spent and it is shelved
     * as a dead letter.
     */
    private fun retryDecision(
        record: SyncOutboxRecord,
        outcome: PushOutcome,
        reasonCode: String,
        diagnosticOutcome: SyncDiagnosticOutcome,
        diagnosticReason: String,
        timestamp: Long,
    ): Decision {
        val nextAttempt = record.attempt + 1
        return if (nextAttempt >= maxAttempts) {
            Decision.DeadLetter(
                record =
                    deadLetter(
                        record = record,
                        kind = DeadLetterKind.RETRY_BUDGET_EXHAUSTED,
                        reasonCode = reasonCode,
                        attempts = nextAttempt,
                        timestamp = timestamp,
                    ),
                diagnosticOutcome = diagnosticOutcome,
                diagnosticReason = diagnosticReason,
            )
        } else {
            Decision.Settle(
                outcome = outcome,
                diagnosticOutcome = diagnosticOutcome,
                diagnosticReason = diagnosticReason,
            )
        }
    }

    private fun deadLetter(
        record: SyncOutboxRecord,
        kind: DeadLetterKind,
        reasonCode: String,
        attempts: Int,
        timestamp: Long,
    ): SyncDeadLetterRecord =
        SyncDeadLetterRecord(
            scope = record.scope,
            operationId = record.patch.patchId,
            kind = kind,
            reasonCode = reasonCode,
            createdAtEpochMillis = timestamp,
            documentType = record.patch.documentType,
            documentId = record.patch.documentId,
            attempts = attempts,
        )

    private fun reasonOfDeadLetter(kind: DeadLetterKind): String =
        when (kind) {
            DeadLetterKind.RETRY_BUDGET_EXHAUSTED -> {
                SyncDiagnosticReasons.DEAD_LETTER_RETRY_BUDGET
            }

            DeadLetterKind.TERMINAL_OUTBOUND_REJECTION -> {
                SyncDiagnosticReasons.DEAD_LETTER_TERMINAL
            }

            DeadLetterKind.UNREADABLE_INBOUND -> {
                SyncDiagnosticReasons.DEAD_LETTER_UNREADABLE
            }
        }

    private fun reportScopeGone(reporter: SyncDiagnosticsReporter) {
        reporter.record(
            SyncDiagnosticStage.SCOPE,
            SyncDiagnosticOutcome.FAILED,
            reasonCode = SyncDiagnosticReasons.SCOPE_GONE,
        )
    }

    /**
     * Releases the claims of the cycle under the same lease and with the original
     * scope of every record. Returns the failure of the release instead of
     * throwing it: the caller decides whether the failed cleanup replaces the
     * failure of the cycle or is attached to it.
     */
    private suspend fun releaseClaims(
        scope: SyncScope,
        lease: SyncScopeLease,
        claimed: List<SyncOutboxRecord>,
    ): Throwable? =
        withContext(NonCancellable) {
            try {
                storage.releaseClaims(
                    scope = scope,
                    recordScopes = claimed.associate { it.patch.patchId to it.scope },
                    lease = lease,
                )
                null
            } catch (expectedError: Throwable) {
                expectedError
            }
        }

    /**
     * Sends the claimed batch and returns one outcome per claimed patch.
     *
     * Every failure of the request leaves the outcome of every patch
     * delivery-unknown: the request may have reached the server, and an ambiguous
     * delivery is neither an acceptance nor a rejection.
     */
    private suspend fun obtainOutcomes(
        scope: SyncScope,
        claimed: List<SyncOutboxRecord>,
        lease: SyncScopeLease,
        reporter: SyncDiagnosticsReporter,
    ): List<PushOutcome> {
        reporter.record(SyncDiagnosticStage.PUSH, SyncDiagnosticOutcome.STARTED)
        val patchIds = claimed.map { it.patch.patchId }
        val result: PushBatchResult =
            try {
                transport.push(
                    scope = scope,
                    patches = claimed.map { SyncScopedPatch(scope = it.scope, patch = it.patch) },
                    lease = lease,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Ambiguous/protocol failure: the request may have reached the server.
                // Never collapse to success or definitive rejection; preserve patch ids.
                reporter.record(
                    SyncDiagnosticStage.PUSH,
                    SyncDiagnosticOutcome.UNKNOWN,
                    reasonCode = SyncDiagnosticReasons.TRANSPORT_FAILURE,
                )
                return patchIds.map {
                    PushOutcome.DeliveryUnknown(
                        it,
                        SyncDiagnosticReasons.TRANSPORT_FAILURE,
                    )
                }
            }

        val sent = patchIds.toSet()
        val received = result.outcomes.map { it.patchId }.toSet()
        if (received != sent) {
            val reasonCode =
                if (result.outcomes.any { it.patchId !in sent }) {
                    SyncDiagnosticReasons.PROTOCOL_FAILURE_UNKNOWN_ID
                } else {
                    SyncDiagnosticReasons.PROTOCOL_FAILURE_MISSING
                }
            reporter.record(
                SyncDiagnosticStage.PUSH,
                SyncDiagnosticOutcome.UNKNOWN,
                reasonCode = reasonCode,
            )
            // An incomplete or unknown-id response is a protocol failure; no outcome
            // from it is trustworthy, so every sent patch remains delivery-unknown.
            return patchIds.map {
                PushOutcome.DeliveryUnknown(it, reasonCode)
            }
        }
        // Duplicate ids are already rejected by PushBatchResult construction.
        return result.outcomes
    }
}
