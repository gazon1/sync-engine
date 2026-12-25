package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursorStore
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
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
    val processed: Int,
    val accepted: Int,
    val retried: Int,
    val deadLettered: Int,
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
     */
    public suspend fun run(scope: SyncScope): PushSummary {
        val lease = cursorStore.captureLease(scope) ?: return PushSummary(0, 0, 0, 0, 0)
        return runWithLease(scope, lease)
    }

    internal suspend fun runWithLease(
        scope: SyncScope,
        lease: SyncScopeLease,
    ): PushSummary {
        val now = wallClock.nowEpochMillis()
        var claimed: List<SyncOutboxRecord> = emptyList()
        var recordScopes: Map<String, SyncScope> = emptyMap()
        var failure: Throwable? = null
        var cleanupFailure: Throwable? = null

        val summary =
            try {
                currentCoroutineContext().ensureActive()
                // Claiming mutates storage before the result reaches us. Holding the
                // claim call in a NonCancellable block lets us capture the exact claimed
                // records before cancellation is observed, so the cleanup below can
                // always release them under the same lease and original record scopes.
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
                if (claimed.isEmpty()) {
                    PushSummary(0, 0, 0, 0, 0)
                } else {
                    runClaimed(scope, lease, claimed, recordScopes)
                }
            } catch (expectedError: Throwable) {
                failure = expectedError
                throw expectedError
            } finally {
                if (claimed.isNotEmpty()) {
                    cleanupFailure = releaseClaims(scope, recordScopes, lease)
                    val cleanup = cleanupFailure
                    val primaryFailure = failure
                    if (cleanup != null && primaryFailure != null && primaryFailure !== cleanup) {
                        primaryFailure.addSuppressed(cleanup)
                    }
                }
            }
        val cleanup = cleanupFailure
        if (cleanup != null) {
            throw cleanup
        }
        return summary
    }

    private suspend fun runClaimed(
        scope: SyncScope,
        lease: SyncScopeLease,
        claimed: List<SyncOutboxRecord>,
        recordScopes: Map<String, SyncScope>,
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
            return PushSummary(claimed.size, 0, 0, 0, 0)
        }

        val outcomes =
            obtainOutcomes(
                scope = scope,
                patchIds = patchIds,
                patches = claimed.map { SyncScopedPatch(scope = it.scope, patch = it.patch) },
                lease = lease,
            )
        currentCoroutineContext().ensureActive()
        if (!cursorStore.isLeaseCurrent(scope, lease)) {
            return PushSummary(claimed.size, 0, 0, 0, 0)
        }

        var accepted = 0
        var retried = 0
        var deadLettered = 0

        val byId = outcomes.associateBy { it.patchId }
        val settleable = mutableListOf<PushOutcome>()
        val deadLetters = mutableListOf<SyncDeadLetterRecord>()
        val timestamp = wallClock.nowEpochMillis()

        for (record in claimed) {
            val patchId = record.patch.patchId
            val outcome = byId[patchId]
            val resolved = outcome ?: PushOutcome.DeliveryUnknown(patchId, "missing-response")

            when (resolved) {
                is PushOutcome.Accepted -> {
                    accepted++
                    settleable += resolved
                }

                is PushOutcome.Conflict -> {
                    // Lost optimistic-concurrency race: not a terminal rejection.
                    settleable += resolved
                }

                is PushOutcome.TerminalRejected -> {
                    deadLetters +=
                        SyncDeadLetterRecord(
                            scope = record.scope,
                            operationId = patchId,
                            kind = DeadLetterKind.TERMINAL_OUTBOUND_REJECTION,
                            reasonCode = resolved.reasonCode,
                            createdAtEpochMillis = timestamp,
                            documentType = record.patch.documentType,
                            documentId = record.patch.documentId,
                            attempts = record.attempt + 1,
                        )
                }

                is PushOutcome.RetryableFailure,
                is PushOutcome.DeliveryUnknown,
                -> {
                    val reasonCode =
                        (resolved as? PushOutcome.RetryableFailure)?.reasonCode
                            ?: (resolved as PushOutcome.DeliveryUnknown).reasonCode
                    val nextAttempt = record.attempt + 1
                    if (nextAttempt >= maxAttempts) {
                        deadLetters +=
                            SyncDeadLetterRecord(
                                scope = record.scope,
                                operationId = patchId,
                                kind = DeadLetterKind.RETRY_BUDGET_EXHAUSTED,
                                reasonCode = reasonCode,
                                createdAtEpochMillis = timestamp,
                                documentType = record.patch.documentType,
                                documentId = record.patch.documentId,
                                attempts = nextAttempt,
                            )
                    } else {
                        retried++
                        settleable += resolved
                    }
                }
            }
        }

        if (settleable.isNotEmpty()) {
            storage.settlePushOutcomes(
                scope = scope,
                outcomes = settleable,
                expectedInFlightMarkers = expectedMarkers,
                recordScopes = recordScopes,
                lease = lease,
            )
            if (!cursorStore.isLeaseCurrent(scope, lease)) {
                return PushSummary(claimed.size, 0, 0, 0, 0)
            }
        }
        for (deadLetter in deadLetters) {
            if (storage.shelve(scope, deadLetter, lease)) {
                deadLettered++
            } else if (!cursorStore.isLeaseCurrent(scope, lease)) {
                // The cycle's lease is gone; stop without further mutations.
                return PushSummary(claimed.size, 0, 0, 0, 0)
            }
            // Lease is current: the dead letter was skipped because the outbox
            // record, shadow or in-flight marker no longer matches this stale
            // response. Continue with the remaining independent operations.
        }

        try {
            diagnostics?.record(
                SyncDiagnosticEvent(
                    cycleId = null,
                    operationId = null,
                    stage = SyncDiagnosticStage.PUSH,
                    outcome = SyncDiagnosticOutcome.SUCCEEDED,
                    reasonCode = null,
                ),
            )
        } catch (_: Exception) {
            // Diagnostic observers cannot affect the push result.
        }

        return PushSummary(
            processed = claimed.size,
            accepted = accepted,
            retried = retried,
            deadLettered = deadLettered,
            releasedClaims = 0,
        )
    }

    private suspend fun releaseClaims(
        scope: SyncScope,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    ): Throwable? =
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

    private suspend fun obtainOutcomes(
        scope: SyncScope,
        patchIds: List<String>,
        patches: List<SyncScopedPatch>,
        lease: SyncScopeLease,
    ): List<PushOutcome> {
        val result: PushBatchResult =
            try {
                transport.push(scope, patches, lease)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Ambiguous/protocol failure: the request may have reached the server.
                // Never collapse to success or definitive rejection; preserve patch ids.
                return patchIds.map {
                    PushOutcome.DeliveryUnknown(
                        it,
                        "transport-failure",
                    )
                }
            }

        val sent = patchIds.toSet()
        val received = result.outcomes.map { it.patchId }.toSet()
        if (received != sent) {
            val reasonCode =
                if (result.outcomes.any { it.patchId !in sent }) {
                    "protocol-failure:unknown-patch-id"
                } else {
                    "protocol-failure:missing-response"
                }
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
