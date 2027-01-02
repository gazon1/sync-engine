package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.CursorCheckpoint
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncCursorStore
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventApplier
import io.github.gazon1.syncengine.contract.SyncInFlightMarker
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncScopedPatch
import io.github.gazon1.syncengine.contract.SyncShadowConfirmation
import io.github.gazon1.syncengine.contract.SyncShadowConfirmationOutcome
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
    val expectedMarkers: Map<String, SyncInFlightMarker>,
    val recordScopes: Map<String, SyncScope>,
    val lease: SyncScopeLease,
)

internal data class ConfirmCall(
    val scope: SyncScope,
    val confirmation: SyncShadowConfirmation,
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
    val releaseScopes = mutableListOf<Map<String, SyncScope>>()
    val shelveCalls = mutableListOf<SyncDeadLetterRecord>()
    val shelveScopes = mutableListOf<SyncScope>()
    val shelveLeases = mutableListOf<SyncScopeLease>()
    val confirmCalls = mutableListOf<ConfirmCall>()
    val guardedSkips = mutableListOf<String>()
    var settleException: Throwable? = null
    var releaseException: Throwable? = null
    var claimException: Throwable? = null
    var shelveException: Throwable? = null
    var liveLease: SyncScopeLease? = null
    var beforeClaim: (suspend () -> Unit)? = null
    var beforeSettle: (suspend () -> Unit)? = null
    var beforeRelease: (suspend () -> Unit)? = null
    var beforeShelve: (suspend () -> Unit)? = null
    var beforeConfirm: (suspend () -> Unit)? = null
    var onClaim: (suspend () -> Unit)? = null
    var staleClaimRejections: Int = 0
        private set
    var staleSettleRejections: Int = 0
        private set
    var staleReleaseRejections: Int = 0
        private set
    var staleShelveRejections: Int = 0
        private set
    var staleConfirmRejections: Int = 0
        private set
    private var claimsLease: SyncScopeLease? = null
    private val claimLeases = mutableMapOf<String, SyncScopeLease>()

    private fun isStaleLease(lease: SyncScopeLease): Boolean {
        val live = liveLease
        val liveStale = live != null && live != lease
        val claimsStale = claimsLease != null && claimsLease != lease
        return liveStale || claimsStale
    }

    fun shadowKey(
        scope: SyncScope,
        type: String,
        docId: String,
    ) = ShadowKey(scope.ownerId, scope.profileId, type, docId)

    private fun ShadowKey.matches(scope: SyncScope) =
        ownerId == scope.ownerId && profileId == scope.profileId

    private fun isAdmittedPushScope(
        cycleScope: SyncScope,
        targetScope: SyncScope,
    ): Boolean =
        targetScope == cycleScope ||
            (targetScope.ownerId == cycleScope.ownerId && targetScope.profileId.isEmpty())

    private fun requireAdmittedScope(
        cycleScope: SyncScope,
        targetScope: SyncScope,
    ) {
        require(isAdmittedPushScope(cycleScope, targetScope)) {
            "scope $targetScope is not admitted by active push cycle $cycleScope"
        }
    }

    private fun requireRecordScopes(
        cycleScope: SyncScope,
        recordScopes: Map<String, SyncScope>,
        patchIds: Collection<String>,
    ) {
        for (patchId in patchIds) {
            val targetScope =
                recordScopes[patchId]
                    ?: throw IllegalArgumentException(
                        "missing record scope for patch $patchId",
                    )
            requireAdmittedScope(cycleScope, targetScope)
            val existing = outbox[patchId]
            require(existing == null || existing.scope == targetScope) {
                "record scope $targetScope does not match stored outbox scope ${existing?.scope}"
            }
        }
    }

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
        includeSameOwnerAccountScope: Boolean,
        lease: SyncScopeLease,
    ): List<SyncOutboxRecord> {
        beforeClaim?.invoke()
        claimException?.let { throw it }
        val live = liveLease
        if (live != null && live != lease) {
            staleClaimRejections++
            return emptyList()
        }
        if (claimsLease != null && claimsLease != lease) {
            claimed.clear()
            claimLeases.clear()
        }
        claimsLease = lease
        val profileBatch =
            outbox.values.filter {
                it.scope == scope && it.patch.patchId !in claimed
            }
        val accountBatch =
            if (includeSameOwnerAccountScope && scope.profileId.isNotEmpty()) {
                val accountScope = SyncScope(scope.ownerId, "")
                outbox.values.filter {
                    it.scope == accountScope && it.patch.patchId !in claimed
                }
            } else {
                emptyList()
            }
        val batch = (profileBatch + accountBatch).take(limit)
        batch.forEach {
            claimed.add(it.patch.patchId)
            claimLeases[it.patch.patchId] = lease
        }
        onClaim?.invoke()
        return batch
    }

    override suspend fun settlePushOutcomes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        expectedInFlightMarkers: Map<String, SyncInFlightMarker>,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    ) {
        settleCalls +=
            SettleCall(
                scope = scope,
                outcomes = outcomes,
                expectedMarkers = expectedInFlightMarkers,
                recordScopes = recordScopes,
                lease = lease,
            )
        settleException?.let { throw it }
        beforeSettle?.invoke()
        if (isStaleLease(lease)) {
            staleSettleRejections++
            return
        }
        requireRecordScopes(scope, recordScopes, outcomes.map { it.patchId })
        val targets = outcomes.associate { it.patchId to recordScopes.getValue(it.patchId) }

        for (outcome in outcomes) {
            val patchId = outcome.patchId
            val targetScope = targets.getValue(patchId)
            val record = outbox[patchId]
            val shadow =
                record?.let {
                    shadows[
                        shadowKey(
                            targetScope,
                            it.patch.documentType,
                            it.patch.documentId,
                        ),
                    ]
                }
            val expectedMarker = expectedInFlightMarkers[patchId]?.value

            val markerMatches =
                record != null &&
                    shadow != null &&
                    expectedMarker != null &&
                    shadow.inFlightPatchId == expectedMarker

            if (!markerMatches) {
                // Compare-before-settlement guard: the matching outbox record,
                // shadow and exact expected in-flight marker must all exist. The
                // adapter's conditional UPDATE matched no rows; leave shadow, outbox
                // and retry state untouched for this outcome.
                guardedSkips += patchId
                continue
            }

            when (outcome) {
                is PushOutcome.Accepted -> {
                    if (shadow != null && record != null) {
                        val key =
                            shadowKey(
                                targetScope,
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
                    claimLeases.remove(patchId)
                }

                is PushOutcome.Conflict -> {
                    if (shadow != null && record != null) {
                        val key =
                            shadowKey(
                                targetScope,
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
                    claimLeases.remove(patchId)
                }

                is PushOutcome.RetryableFailure,
                is PushOutcome.DeliveryUnknown,
                -> {
                    // Defer for retry: release the claim and record the attempt. The
                    // patch id, scope and outbox row are preserved.
                    claimed.remove(patchId)
                    claimLeases.remove(patchId)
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
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    ) {
        beforeRelease?.invoke()
        releaseCalls += scope to recordScopes.keys
        releaseScopes += recordScopes
        if (isStaleLease(lease)) {
            staleReleaseRejections++
            return
        }
        requireRecordScopes(scope, recordScopes, recordScopes.keys)
        releaseException?.let { throw it }
        recordScopes.keys.forEach { patchId ->
            if (claimLeases[patchId] == lease) {
                claimed.remove(patchId)
                claimLeases.remove(patchId)
            }
        }
    }

    override suspend fun loadShadow(
        scope: SyncScope,
        documentType: String,
        documentId: String,
    ): SyncShadowRecord? = shadows[shadowKey(scope, documentType, documentId)]

    override suspend fun confirmPulledDocument(
        scope: SyncScope,
        confirmation: SyncShadowConfirmation,
        lease: SyncScopeLease,
    ): SyncShadowConfirmationOutcome {
        beforeConfirm?.invoke()
        confirmCalls += ConfirmCall(scope, confirmation, lease)
        if (isStaleLease(lease)) {
            staleConfirmRejections++
            return SyncShadowConfirmationOutcome.ScopeGone
        }
        val key = shadowKey(scope, confirmation.documentType, confirmation.documentId)
        val existing = shadows[key]
        val storedVersion = existing?.confirmedVersion
        if (storedVersion != null && storedVersion > confirmation.confirmedVersion) {
            // The shadow already holds a newer confirmed version: an old pull
            // must not overwrite it.
            return SyncShadowConfirmationOutcome.Superseded
        }
        // The confirmed state follows the server; the in-flight marker and the
        // in-flight fields are left untouched.
        shadows[key] =
            SyncShadowRecord(
                scope = scope,
                documentType = confirmation.documentType,
                documentId = confirmation.documentId,
                confirmedVersion = confirmation.confirmedVersion,
                confirmedFields = confirmation.confirmedFields,
                inFlightPatchId = existing?.inFlightPatchId,
                inFlightFields = existing?.inFlightFields,
            )
        return SyncShadowConfirmationOutcome.Confirmed
    }

    override suspend fun shelve(
        scope: SyncScope,
        record: SyncDeadLetterRecord,
        lease: SyncScopeLease,
    ): Boolean {
        beforeShelve?.invoke()
        shelveException?.let { throw it }
        if (isStaleLease(lease)) {
            staleShelveRejections++
            return false
        }
        requireAdmittedScope(scope, record.scope)
        when (record.kind) {
            DeadLetterKind.UNREADABLE_INBOUND -> {
                // Inbound dead letters are keyed by event id, which is a different
                // identifier space from outbound patch ids. Never touch outbound
                // outbox rows, shadows or claims here.
                shelveCalls += record
                shelveScopes += scope
                shelveLeases += lease
                deadLetters += record
                return true
            }

            DeadLetterKind.RETRY_BUDGET_EXHAUSTED,
            DeadLetterKind.TERMINAL_OUTBOUND_REJECTION,
            -> {
                // Compare-before-shelve: the outbox record must still exist with
                // the advertised scope and its shadow must still hold this exact
                // patch as the in-flight marker.
                val existing = outbox[record.operationId] ?: return false
                if (existing.scope != record.scope) return false
                val key =
                    shadowKey(
                        existing.scope,
                        existing.patch.documentType,
                        existing.patch.documentId,
                    )
                val shadow = shadows[key] ?: return false
                if (shadow.inFlightPatchId != record.operationId) return false

                shelveCalls += record
                shelveScopes += scope
                shelveLeases += lease
                deadLetters += record
                outbox.remove(record.operationId)
                shadows[key] = shadow.copy(inFlightPatchId = null)
                claimed.remove(record.operationId)
                claimLeases.remove(record.operationId)
                return true
            }
        }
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
            // this event, so it is detected and reported as superseded: the state
            // of the event is already in the local state. A superseded event is
            // not a safe skip: it still confirms the confirmed shadow state of
            // the server, because the confirmation may be what was lost.
            return ApplyOutcome.Superseded
        }

        val result = outcome
        if (idempotent && result is ApplyOutcome.Applied) {
            appliedEventIds += event.eventId
        }
        return result
    }
}
