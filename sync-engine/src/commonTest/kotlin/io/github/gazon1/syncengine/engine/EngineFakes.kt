package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.CursorCheckpoint
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncCursorStore
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventApplier
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncPatch
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncScopedPatch
import io.github.gazon1.syncengine.contract.SyncShadowRecord
import io.github.gazon1.syncengine.contract.SyncStorage
import io.github.gazon1.syncengine.contract.SyncTransport
import kotlinx.coroutines.CompletableDeferred

internal data class ShadowKey(
    val ownerId: String,
    val profileId: String,
    val documentType: String,
    val documentId: String,
)

internal data class SettleCall(
    val scope: SyncScope,
    val outcomes: List<PushOutcome>,
    val expectedMarkers: Map<String, String>,
    val lease: SyncScopeLease,
)

internal class InMemoryStorage : SyncStorage {
    val outbox = LinkedHashMap<String, SyncOutboxRecord>()
    val shadows = LinkedHashMap<ShadowKey, SyncShadowRecord>()
    val deadLetters = mutableListOf<SyncDeadLetterRecord>()
    val claimed = mutableSetOf<String>()

    val enqueueCalls = mutableListOf<Pair<SyncOutboxRecord, SyncShadowRecord>>()
    val settleCalls = mutableListOf<SettleCall>()
    val releaseCalls = mutableListOf<Pair<SyncScope, Set<String>>>()
    val shelveCalls = mutableListOf<SyncDeadLetterRecord>()
    val guardedSkips = mutableListOf<String>()
    var settleException: Throwable? = null
    var releaseException: Throwable? = null
    var liveLease: SyncScopeLease? = null
    var beforeClaim: (suspend () -> Unit)? = null
    var beforeSettle: (suspend () -> Unit)? = null
    var beforeRelease: (suspend () -> Unit)? = null
    var beforeShelve: (suspend () -> Unit)? = null
    var onClaim: (suspend () -> Unit)? = null
    var staleClaimRejections: Int = 0
        private set
    var staleSettleRejections: Int = 0
        private set
    var staleReleaseRejections: Int = 0
        private set
    var staleShelveRejections: Int = 0
        private set
    private var claimsLease: SyncScopeLease? = null

    fun shadowKey(
        scope: SyncScope,
        type: String,
        docId: String,
    ) = ShadowKey(scope.ownerId, scope.profileId, type, docId)

    private fun ShadowKey.matches(scope: SyncScope) =
        ownerId == scope.ownerId && profileId == scope.profileId

    private fun shadowFor(record: SyncOutboxRecord): SyncShadowRecord? =
        shadows[shadowKey(record.scope, record.patch.documentType, record.patch.documentId)]

    override suspend fun enqueueWithShadow(
        outbox: SyncOutboxRecord,
        shadow: SyncShadowRecord,
    ) {
        enqueueCalls += outbox to shadow
        this.outbox[outbox.patch.patchId] = outbox
        shadows[shadowKey(shadow.scope, shadow.documentType, shadow.documentId)] = shadow
    }

    override suspend fun claimOutbox(
        scope: SyncScope,
        limit: Int,
        nowEpochMillis: Long,
        lease: SyncScopeLease,
    ): List<SyncOutboxRecord> {
        beforeClaim?.invoke()
        val live = liveLease
        if (live != null && live != lease) {
            staleClaimRejections++
            return emptyList()
        }
        if (claimsLease != null && claimsLease != lease) {
            claimed.clear()
        }
        claimsLease = lease
        val batch =
            outbox.values
                .filter { it.scope == scope && it.patch.patchId !in claimed }
                .take(limit)
        batch.forEach { claimed.add(it.patch.patchId) }
        onClaim?.invoke()
        return batch
    }

    override suspend fun settlePushOutcomes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        expectedInFlightPatchIds: Map<String, String>,
        lease: SyncScopeLease,
    ) {
        settleCalls += SettleCall(scope, outcomes, expectedInFlightPatchIds, lease)
        settleException?.let { throw it }
        beforeSettle?.invoke()
        val live = liveLease
        if (live != null && live != lease) {
            staleSettleRejections++
            return
        }

        for (outcome in outcomes) {
            val patchId = outcome.patchId
            val record = outbox[patchId]
            val shadow = record?.let { shadowFor(it) }
            val expectedMarker = expectedInFlightPatchIds[patchId]

            val markerMatches =
                shadow == null ||
                    shadow.inFlightPatchId == null ||
                    shadow.inFlightPatchId == expectedMarker

            if (!markerMatches) {
                // Compare-before-settlement guard: an older response must not confirm
                // or clear a newer in-flight patch. The adapter's conditional UPDATE
                // matched no rows; leave shadow and outbox untouched for this outcome.
                guardedSkips += patchId
                continue
            }

            when (outcome) {
                is PushOutcome.Accepted -> {
                    if (shadow != null && record != null) {
                        val key =
                            shadowKey(
                                record.scope,
                                record.patch.documentType,
                                record.patch.documentId,
                            )
                        shadows[key] =
                            shadow.copy(
                                confirmedVersion = outcome.serverVersion ?: shadow.confirmedVersion,
                                confirmedFields = shadow.inFlightFields ?: shadow.confirmedFields,
                                inFlightPatchId = null,
                                inFlightFields = null,
                            )
                    }
                    outbox.remove(patchId)
                    claimed.remove(patchId)
                }

                is PushOutcome.Conflict -> {
                    if (shadow != null && record != null) {
                        val key =
                            shadowKey(
                                record.scope,
                                record.patch.documentType,
                                record.patch.documentId,
                            )
                        shadows[key] =
                            shadow.copy(
                                inFlightPatchId = null,
                                inFlightFields = null,
                            )
                    }
                    outbox.remove(patchId)
                    claimed.remove(patchId)
                }

                is PushOutcome.RetryableFailure,
                is PushOutcome.DeliveryUnknown,
                -> {
                    // Defer for retry: release the claim and record the attempt. The
                    // patch id and outbox row are preserved.
                    claimed.remove(patchId)
                    val existing = outbox[patchId]
                    if (existing != null) {
                        outbox[patchId] = existing.copy(attempt = existing.attempt + 1)
                    }
                }

                is PushOutcome.TerminalRejected -> {
                    // Terminal outcomes are shelved via [shelve], not settled here.
                }
            }
        }
    }

    override suspend fun releaseClaims(
        scope: SyncScope,
        patchIds: Set<String>,
        lease: SyncScopeLease,
    ) {
        beforeRelease?.invoke()
        releaseCalls += scope to patchIds
        val live = liveLease
        if (live != null && live != lease) {
            staleReleaseRejections++
            return
        }
        releaseException?.let { throw it }
        patchIds.forEach { claimed.remove(it) }
    }

    override suspend fun loadShadow(
        scope: SyncScope,
        documentType: String,
        documentId: String,
    ): SyncShadowRecord? = shadows[shadowKey(scope, documentType, documentId)]

    override suspend fun shelve(
        scope: SyncScope,
        record: SyncDeadLetterRecord,
        lease: SyncScopeLease,
    ): Boolean {
        beforeShelve?.invoke()
        val live = liveLease
        if (live != null && live != lease) {
            staleShelveRejections++
            return false
        }
        shelveCalls += record
        deadLetters += record
        outbox.remove(record.operationId)
        claimed.remove(record.operationId)
        return true
    }

    fun seedOutbox(record: SyncOutboxRecord) {
        outbox[record.patch.patchId] = record
    }

    fun seedShadow(shadow: SyncShadowRecord) {
        shadows[shadowKey(shadow.scope, shadow.documentType, shadow.documentId)] = shadow
    }
}

internal class InMemoryTransport : SyncTransport {
    var pushResult: PushBatchResult? = null
    var pushException: Throwable? = null
    var pushGate: CompletableDeferred<Unit>? = null
    var pushHandler: (suspend (List<SyncScopedPatch>) -> PushBatchResult)? = null
    val pushScopes = mutableListOf<SyncScope>()
    val pushCalls = mutableListOf<List<SyncScopedPatch>>()
    val pushLeases = mutableListOf<SyncScopeLease>()

    var pullException: Throwable? = null
    val pullPages = ArrayDeque<PullPage>()
    val pullCalls = mutableListOf<Pair<SyncCursor?, Int>>()
    val pullLeases = mutableListOf<SyncScopeLease>()
    var onPull: (suspend (SyncCursor?, Int) -> Unit)? = null
    var liveLease: SyncScopeLease? = null

    override suspend fun push(
        scope: SyncScope,
        patches: List<SyncScopedPatch>,
        lease: SyncScopeLease,
    ): PushBatchResult {
        pushScopes += scope
        pushCalls += patches
        pushLeases += lease
        liveLease?.let {
            if (it != lease) {
                throw StaleLeaseException("transport lease is no longer live")
            }
        }
        pushGate?.await()
        pushException?.let { throw it }
        val handler = pushHandler
        if (handler != null) return handler(patches)
        return pushResult ?: PushBatchResult(emptyList())
    }

    override suspend fun pull(
        cursor: SyncCursor?,
        limit: Int,
        lease: SyncScopeLease,
    ): PullPage {
        pullCalls += cursor to limit
        pullLeases += lease
        liveLease?.let {
            if (it != lease) {
                throw StaleLeaseException("transport lease is no longer live")
            }
        }
        onPull?.invoke(cursor, limit)
        pullException?.let { throw it }
        return pullPages.removeFirstOrNull() ?: PullPage(emptyList(), null, false)
    }
}

internal class StaleLeaseException(
    message: String,
) : RuntimeException(message)

internal class InMemoryCursorStore(
    var liveLease: SyncScopeLease? = null,
    initialCursor: SyncCursor? = null,
) : SyncCursorStore {
    var committed: SyncCursor? = initialCursor
        private set
    var captureCount: Int = 0
        private set
    var commitCount: Int = 0
        private set
    var staleRejections: Int = 0
        private set
    var commitThrows: Throwable? = null
    var onCapture: (suspend (Int) -> Unit)? = null
    var onCommit: (suspend (Int) -> Unit)? = null

    override suspend fun capture(scope: SyncScope): CursorCheckpoint? {
        captureCount++
        onCapture?.invoke(captureCount)
        val lease = liveLease ?: return null
        return CursorCheckpoint(scope, committed, lease)
    }

    override suspend fun commit(
        checkpoint: CursorCheckpoint,
        nextCursor: SyncCursor,
    ) {
        commitCount++
        commitThrows?.let { throw it }
        val live = liveLease
        if (live == null || checkpoint.lease != live) {
            staleRejections++
            throw StaleLeaseException("checkpoint lease is no longer the live scope lease")
        }
        committed = nextCursor
        onCommit?.invoke(commitCount)
    }
}

internal data class ApplierCall(
    val scope: SyncScope,
    val lease: SyncScopeLease,
    val event: SyncEvent,
)

internal class InMemoryApplier(
    var outcome: ApplyOutcome = ApplyOutcome.Applied,
    var idempotent: Boolean = false,
    var liveLease: SyncScopeLease? = null,
    var checkLease: Boolean = false,
) : SyncEventApplier {
    var onApply: (suspend (SyncEvent) -> Unit)? = null
    var behavior: (suspend (SyncScope, SyncScopeLease, SyncEvent) -> ApplyOutcome)? = null

    val calls = mutableListOf<ApplierCall>()
    val appliedEventIds = mutableSetOf<String>()

    override suspend fun apply(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
    ): ApplyOutcome {
        calls += ApplierCall(scope, lease, event)

        val hook = onApply
        if (hook != null) hook.invoke(event)

        val handler = behavior
        if (handler != null) return handler.invoke(scope, lease, event)

        if (checkLease && liveLease != null && lease != liveLease) {
            return ApplyOutcome.ScopeGone
        }

        if (idempotent && event.eventId in appliedEventIds) {
            // Duplicate delivery after a crash/replay: the applier already applied
            // this event, so it is detected and skipped idempotently.
            return ApplyOutcome.Skipped
        }

        val result = outcome
        if (idempotent && result is ApplyOutcome.Applied) {
            appliedEventIds += event.eventId
        }
        return result
    }
}
