package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.MonotonicClock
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
    /**
     * The number of claims that were released without a settlement, for
     * example because the cycle was cancelled or the scope was lost.
     */
    val releasedClaims: Int,
)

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
    private val monotonicClock: MonotonicClock? = null,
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
        val lease = cursorStore.captureLease(scope) ?: return PushSummary(0, 0, 0, 0, 0)
        return runWithLease(scope, lease, cycleId)
    }

    @Suppress("ThrowsCount", "TooGenericExceptionCaught")
    internal suspend fun runWithLease(
        scope: SyncScope,
        lease: SyncScopeLease,
        cycleId: String? = null,
    ): PushSummary {
        val reporter = SyncDiagnosticsReporter(diagnostics, cycleId, monotonicClock)
        val now = wallClock.nowEpochMillis()
        var claimed: List<SyncOutboxRecord> = emptyList()
        var recordScopes: Map<String, SyncScope> = emptyMap()
        var failure: Throwable? = null
        var phaseOutcome = SyncDiagnosticOutcome.FAILED
        var phaseReason: String? = SyncDiagnosticReasons.CYCLE_FAILURE
        var summary = PushSummary(0, 0, 0, 0, 0)

        reporter.record(SyncDiagnosticStage.PUSH, SyncDiagnosticOutcome.STARTED)
        val phaseStart = reporter.startTiming()
        try {
            currentCoroutineContext().ensureActive()
            reporter.record(SyncDiagnosticStage.CLAIM, SyncDiagnosticOutcome.STARTED)
            val claimStart = reporter.startTiming()
            // Claiming mutates storage before the result reaches us. Holding the
            // claim call in a NonCancellable block lets us capture the exact claimed
            // records before cancellation is observed, so the cleanup below can
            // always release them under the same lease and original record scopes.
            try {
                withContext(NonCancellable) {
                    val batch =
                        storage.claimOutbox(
                            scope = scope,
                            limit = batchLimit,
                            nowEpochMillis = now,
                            includeSameOwnerAccountScope = true,
                            lease = lease,
                        )
                    if (batch.isNotEmpty()) {
                        claimed = batch
                        recordScopes = batch.associate { it.patch.patchId to it.scope }
                    }
                }
                currentCoroutineContext().ensureActive()
            } catch (throwable: Exception) {
                reporter.record(
                    SyncDiagnosticStage.CLAIM,
                    if (throwable is CancellationException) {
                        SyncDiagnosticOutcome.CANCELLED
                    } else {
                        SyncDiagnosticOutcome.FAILED
                    },
                    reasonCode =
                        if (throwable is CancellationException) {
                            SyncDiagnosticReasons.CANCELLED
                        } else {
                            SyncDiagnosticReasons.CLAIM_FAILURE
                        },
                    durationNanos = reporter.elapsedSince(claimStart),
                )
                throw throwable
            }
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
                durationNanos = reporter.elapsedSince(claimStart),
            )
            if (claimed.isEmpty()) {
                phaseOutcome = SyncDiagnosticOutcome.SUCCEEDED
                phaseReason = null
            } else {
                val claimedSummary = runClaimed(scope, lease, claimed, recordScopes, reporter)
                if (cursorStore.isLeaseCurrent(scope, lease)) {
                    phaseOutcome = SyncDiagnosticOutcome.SUCCEEDED
                    phaseReason = null
                } else {
                    phaseOutcome = SyncDiagnosticOutcome.FAILED
                    phaseReason = SyncDiagnosticReasons.SCOPE_GONE
                }
                summary = claimedSummary
            }
        } catch (expectedError: Throwable) {
            failure = expectedError
            if (expectedError is CancellationException) {
                phaseOutcome = SyncDiagnosticOutcome.CANCELLED
                phaseReason = SyncDiagnosticReasons.CANCELLED
            }
        } finally {
            val primaryFailure = failure
            failure =
                releaseAndCaptureCancellation(scope, recordScopes, lease, claimed, primaryFailure)
            if (primaryFailure == null && failure != null) {
                phaseOutcome =
                    if (failure is CancellationException) {
                        SyncDiagnosticOutcome.CANCELLED
                    } else {
                        SyncDiagnosticOutcome.FAILED
                    }
                phaseReason =
                    if (failure is CancellationException) {
                        SyncDiagnosticReasons.CANCELLED
                    } else {
                        SyncDiagnosticReasons.CLAIM_RELEASE_FAILURE
                    }
            }
            reporter.record(
                SyncDiagnosticStage.PUSH,
                phaseOutcome,
                reasonCode = phaseReason,
                durationNanos = reporter.elapsedSince(phaseStart),
            )
        }
        val failureToThrow = failure
        if (failureToThrow != null) throw failureToThrow
        return summary
    }

    private suspend fun releaseAndCaptureCancellation(
        scope: SyncScope,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
        claimed: List<SyncOutboxRecord>,
        primaryFailure: Throwable?,
    ): Throwable? {
        var failure = primaryFailure
        if (claimed.isNotEmpty()) {
            val cleanup = releaseClaims(scope, recordScopes, lease)
            if (cleanup != null && primaryFailure != null && primaryFailure !== cleanup) {
                primaryFailure.addSuppressed(cleanup)
            } else if (cleanup != null) {
                failure = cleanup
            }
        }
        if (primaryFailure == null) {
            cancellationAfterCleanup()?.let { cancellation ->
                val cleanupFailure = failure
                failure = cancellation
                if (cleanupFailure != null && cleanupFailure !== cancellation) {
                    cancellation.addSuppressed(cleanupFailure)
                }
            }
        }
        return failure
    }

    private suspend fun cancellationAfterCleanup(): CancellationException? =
        try {
            currentCoroutineContext().ensureActive()
            null
        } catch (cancellation: CancellationException) {
            cancellation
        }

    /** What the phase does with one claimed record. */
    private sealed interface Decision {
        /** The outcome is settled through the guarded settlement of the adapter. */
        data class Settle(
            val outcome: PushOutcome,
        ) : Decision

        /** The record is shelved as a dead letter. */
        data class DeadLetter(
            val record: SyncDeadLetterRecord,
        ) : Decision
    }

    @Suppress("LongMethod", "TooGenericExceptionCaught")
    private suspend fun runClaimed(
        scope: SyncScope,
        lease: SyncScopeLease,
        claimed: List<SyncOutboxRecord>,
        recordScopes: Map<String, SyncScope>,
        reporter: SyncDiagnosticsReporter,
    ): PushSummary {
        val patchIds = claimed.map { it.patch.patchId }
        // Key: the claimed patch's stable operation identity. Value: the exact
        // in-flight marker the shadow of that patch must carry for a settlement
        // to match. The marker of a claimed patch is always that patch's id,
        // matching the guard Sing's shadow update compares
        // (in_flight_patch_id = :patchId); the adapter stores the same patch id
        // in the shadow's in-flight marker.
        val expectedMarkers = patchIds.associateWith { SyncInFlightMarker(it) }

        if (!cursorStore.isLeaseCurrent(scope, lease)) {
            reportScopeGone(reporter)
            return PushSummary(claimed.size, 0, 0, 0, 0)
        }

        val outcomes =
            obtainOutcomes(
                scope = scope,
                patchIds = patchIds,
                patches = claimed.map { SyncScopedPatch(scope = it.scope, patch = it.patch) },
                lease = lease,
                reporter = reporter,
            )
        currentCoroutineContext().ensureActive()
        if (!cursorStore.isLeaseCurrent(scope, lease)) {
            reportScopeGone(reporter)
            return PushSummary(claimed.size, 0, 0, 0, 0)
        }

        val byId = outcomes.associateBy { it.patchId }
        val settleable = mutableListOf<PushOutcome>()
        val deadLetters = mutableListOf<SyncDeadLetterRecord>()
        val timestamp = wallClock.nowEpochMillis()
        var accepted = 0
        var retried = 0
        var deadLettered = 0

        for (record in claimed) {
            val patchId = record.patch.patchId
            val resolved =
                byId[patchId]
                    ?: PushOutcome.DeliveryUnknown(patchId, SyncDiagnosticReasons.MISSING_RESPONSE)
            when (val decision = decide(record, resolved, timestamp, reporter)) {
                is Decision.Settle -> {
                    when (decision.outcome) {
                        is PushOutcome.Accepted -> accepted++

                        is PushOutcome.RetryableFailure,
                        is PushOutcome.DeliveryUnknown,
                        -> retried++

                        is PushOutcome.Conflict,
                        is PushOutcome.TerminalRejected,
                        -> Unit
                    }
                    settleable += decision.outcome
                }

                is Decision.DeadLetter -> {
                    deadLetters += decision.record
                }
            }
        }

        if (settleable.isNotEmpty()) {
            reporter.measure(
                SyncDiagnosticStage.SETTLE,
                failureReason = SyncDiagnosticReasons.SETTLEMENT_FAILURE,
            ) {
                storage.settlePushOutcomes(
                    scope = scope,
                    outcomes = settleable,
                    expectedInFlightMarkers = expectedMarkers,
                    recordScopes = recordScopes,
                    lease = lease,
                )
            }
            settleable.forEach { outcome ->
                reporter.record(
                    SyncDiagnosticStage.SETTLE,
                    SyncDiagnosticOutcome.SUCCEEDED,
                    operationId = outcome.patchId,
                )
            }
            if (!cursorStore.isLeaseCurrent(scope, lease)) {
                reportScopeGone(reporter)
                return PushSummary(claimed.size, 0, 0, 0, 0)
            }
        }
        for (deadLetter in deadLetters) {
            val shelveStart = reporter.startTiming()
            val shelved =
                try {
                    storage.shelve(scope, deadLetter, lease)
                } catch (throwable: Exception) {
                    reporter.record(
                        SyncDiagnosticStage.SETTLE,
                        if (throwable is CancellationException) {
                            SyncDiagnosticOutcome.CANCELLED
                        } else {
                            SyncDiagnosticOutcome.FAILED
                        },
                        operationId = deadLetter.operationId,
                        reasonCode =
                            if (throwable is CancellationException) {
                                SyncDiagnosticReasons.CANCELLED
                            } else {
                                SyncDiagnosticReasons.SETTLEMENT_FAILURE
                            },
                        durationNanos = reporter.elapsedSince(shelveStart),
                    )
                    throw throwable
                }
            if (shelved) {
                deadLettered++
                reporter.record(
                    SyncDiagnosticStage.SETTLE,
                    SyncDiagnosticOutcome.SUCCEEDED,
                    operationId = deadLetter.operationId,
                    reasonCode = reasonOfDeadLetter(deadLetter.kind),
                    durationNanos = reporter.elapsedSince(shelveStart),
                )
            } else if (!cursorStore.isLeaseCurrent(scope, lease)) {
                reporter.record(
                    SyncDiagnosticStage.SETTLE,
                    SyncDiagnosticOutcome.FAILED,
                    operationId = deadLetter.operationId,
                    reasonCode = SyncDiagnosticReasons.SCOPE_GONE,
                    durationNanos = reporter.elapsedSince(shelveStart),
                )
                // The cycle's lease is gone; stop without further mutations.
                reportScopeGone(reporter)
                return PushSummary(claimed.size, 0, 0, 0, 0)
            }
            // Lease is current: the dead letter was skipped because the outbox
            // record, shadow or in-flight marker no longer matches this stale
            // response. Continue with the remaining independent operations.
        }

        return PushSummary(
            processed = claimed.size,
            accepted = accepted,
            retried = retried,
            deadLettered = deadLettered,
            releasedClaims = 0,
        )
    }

    /**
     * Classifies one claimed record. The classification preserves the operation
     * identity, the original scope and the retry budget of the record.
     */
    private fun decide(
        record: SyncOutboxRecord,
        resolved: PushOutcome,
        timestamp: Long,
        reporter: SyncDiagnosticsReporter,
    ): Decision {
        val patchId = record.patch.patchId
        return when (resolved) {
            is PushOutcome.Accepted -> {
                reporter.record(
                    SyncDiagnosticStage.PUSH,
                    SyncDiagnosticOutcome.SUCCEEDED,
                    operationId = patchId,
                    reasonCode = SyncDiagnosticReasons.ACCEPTED,
                )
                Decision.Settle(resolved)
            }

            is PushOutcome.Conflict -> {
                // Lost optimistic-concurrency race: not a terminal rejection.
                reporter.record(
                    SyncDiagnosticStage.PUSH,
                    SyncDiagnosticOutcome.SUPERSEDED,
                    operationId = patchId,
                    reasonCode = SyncDiagnosticReasons.CONFLICT,
                )
                Decision.Settle(resolved)
            }

            is PushOutcome.TerminalRejected -> {
                reporter.record(
                    SyncDiagnosticStage.PUSH,
                    SyncDiagnosticOutcome.FAILED,
                    operationId = patchId,
                    reasonCode = SyncDiagnosticReasons.TERMINAL_REJECTION,
                )
                Decision.DeadLetter(
                    deadLetter(
                        record = record,
                        kind = DeadLetterKind.TERMINAL_OUTBOUND_REJECTION,
                        reasonCode = resolved.reasonCode,
                        attempts = record.attempt + 1,
                        timestamp = timestamp,
                    ),
                )
            }

            is PushOutcome.RetryableFailure,
            is PushOutcome.DeliveryUnknown,
            -> {
                val ambiguous = resolved is PushOutcome.DeliveryUnknown
                val reasonCode =
                    (resolved as? PushOutcome.RetryableFailure)?.reasonCode
                        ?: (resolved as PushOutcome.DeliveryUnknown).reasonCode
                reporter.record(
                    SyncDiagnosticStage.PUSH,
                    if (ambiguous) {
                        SyncDiagnosticOutcome.UNKNOWN
                    } else {
                        SyncDiagnosticOutcome.RETRYING
                    },
                    operationId = patchId,
                    reasonCode =
                        if (ambiguous) {
                            SyncDiagnosticReasons.DELIVERY_UNKNOWN
                        } else {
                            SyncDiagnosticReasons.RETRYABLE_FAILURE
                        },
                )
                val nextAttempt = record.attempt + 1
                if (nextAttempt >= maxAttempts) {
                    Decision.DeadLetter(
                        deadLetter(
                            record = record,
                            kind = DeadLetterKind.RETRY_BUDGET_EXHAUSTED,
                            reasonCode = reasonCode,
                            attempts = nextAttempt,
                            timestamp = timestamp,
                        ),
                    )
                } else {
                    Decision.Settle(resolved)
                }
            }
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

    private suspend fun releaseClaims(
        scope: SyncScope,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    ): Throwable? =
        try {
            withContext(NonCancellable) {
                try {
                    storage.releaseClaims(
                        scope = scope,
                        recordScopes = recordScopes,
                        lease = lease,
                    )
                    null
                } catch (expectedError: Throwable) {
                    expectedError
                }
            }
        } catch (expectedError: Throwable) {
            // Cancellation can be observed while returning to the caller context;
            // ordinary cleanup failures are captured inside NonCancellable above
            // so their original throwable identity is preserved.
            expectedError
        }

    private suspend fun obtainOutcomes(
        scope: SyncScope,
        patchIds: List<String>,
        patches: List<SyncScopedPatch>,
        lease: SyncScopeLease,
        reporter: SyncDiagnosticsReporter,
    ): List<PushOutcome> {
        reporter.record(SyncDiagnosticStage.TRANSPORT, SyncDiagnosticOutcome.STARTED)
        val transportStart = reporter.startTiming()
        val result: PushBatchResult =
            try {
                transport.push(scope, patches, lease)
            } catch (cancellation: CancellationException) {
                reporter.record(
                    SyncDiagnosticStage.TRANSPORT,
                    SyncDiagnosticOutcome.CANCELLED,
                    reasonCode = SyncDiagnosticReasons.CANCELLED,
                    durationNanos = reporter.elapsedSince(transportStart),
                )
                throw cancellation
            } catch (_: Exception) {
                // Ambiguous/protocol failure: the request may have reached the server.
                // Never collapse to success or definitive rejection; preserve patch ids.
                reporter.record(
                    SyncDiagnosticStage.TRANSPORT,
                    SyncDiagnosticOutcome.UNKNOWN,
                    reasonCode = SyncDiagnosticReasons.TRANSPORT_FAILURE,
                    durationNanos = reporter.elapsedSince(transportStart),
                )
                return patchIds.map {
                    PushOutcome.DeliveryUnknown(
                        it,
                        SyncDiagnosticReasons.TRANSPORT_FAILURE,
                    )
                }
            }

        reporter.record(
            SyncDiagnosticStage.TRANSPORT,
            SyncDiagnosticOutcome.SUCCEEDED,
            durationNanos = reporter.elapsedSince(transportStart),
        )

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
                SyncDiagnosticStage.TRANSPORT,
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
