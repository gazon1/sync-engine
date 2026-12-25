package io.github.gazon1.syncengine.contract

internal data class TestLease(
    val incarnation: String,
) : SyncScopeLease

internal data class ApplyCall(
    val scope: SyncScope,
    val lease: SyncScopeLease,
    val event: SyncEvent,
)

internal class RecordingStorage : SyncStorage {
    val enqueueCalls: MutableList<Pair<SyncOutboxRecord, SyncShadowRecord>> = mutableListOf()
    val settleCalls:
        MutableList<Triple<SyncScope, List<PushOutcome>, Map<String, SyncInFlightMarker>>> =
        mutableListOf()
    val settleRecordScopes: MutableList<Map<String, SyncScope>> = mutableListOf()
    val settleLeases: MutableList<SyncScopeLease> = mutableListOf()
    val releaseCalls: MutableList<Pair<SyncScope, Set<String>>> = mutableListOf()
    val releaseRecordScopes: MutableList<Map<String, SyncScope>> = mutableListOf()
    val shelveCalls: MutableList<Pair<SyncScope, SyncDeadLetterRecord>> = mutableListOf()
    val confirmCalls:
        MutableList<Triple<SyncScope, SyncShadowConfirmation, SyncScopeLease>> = mutableListOf()

    var claimResult: List<SyncOutboxRecord> = emptyList()
    var loadShadowResult: SyncShadowRecord? = null
    var confirmOutcome: SyncShadowConfirmationOutcome = SyncShadowConfirmationOutcome.Confirmed

    override suspend fun enqueueWithShadow(
        outbox: SyncOutboxRecord,
        shadow: SyncShadowRecord,
    ) {
        enqueueCalls += outbox to shadow
    }

    override suspend fun claimOutbox(
        scope: SyncScope,
        limit: Int,
        nowEpochMillis: Long,
        includeSameOwnerAccountScope: Boolean,
        lease: SyncScopeLease,
    ): List<SyncOutboxRecord> = claimResult

    override suspend fun settlePushOutcomes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        expectedInFlightMarkers: Map<String, SyncInFlightMarker>,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    ) {
        settleCalls += Triple(scope, outcomes, expectedInFlightMarkers)
        settleRecordScopes += recordScopes
        settleLeases += lease
    }

    override suspend fun releaseClaims(
        scope: SyncScope,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    ) {
        releaseCalls += scope to recordScopes.keys
        releaseRecordScopes += recordScopes
    }

    override suspend fun loadShadow(
        scope: SyncScope,
        documentType: String,
        documentId: String,
    ): SyncShadowRecord? = loadShadowResult

    override suspend fun shelve(
        scope: SyncScope,
        record: SyncDeadLetterRecord,
        lease: SyncScopeLease,
    ): Boolean {
        shelveCalls += scope to record
        return true
    }

    override suspend fun confirmPulledDocument(
        scope: SyncScope,
        confirmation: SyncShadowConfirmation,
        lease: SyncScopeLease,
    ): SyncShadowConfirmationOutcome {
        confirmCalls += Triple(scope, confirmation, lease)
        return confirmOutcome
    }
}

internal class FakeCursorStore(
    var liveLease: SyncScopeLease? = null,
    initialCursor: SyncCursor? = null,
) : SyncCursorStore {
    var committed: SyncCursor? = initialCursor
        private set
    var commitAttempts: Int = 0
        private set
    var staleRejections: Int = 0
        private set
    var captureCount: Int = 0
        private set

    override suspend fun capture(scope: SyncScope): CursorCheckpoint? {
        captureCount++
        val lease = liveLease ?: return null
        return CursorCheckpoint(scope, committed, lease)
    }

    override suspend fun commit(
        checkpoint: CursorCheckpoint,
        nextCursor: SyncCursor,
    ) {
        commitAttempts++
        val live = liveLease
        if (live == null || checkpoint.lease != live) {
            staleRejections++
            throw StaleLeaseException("checkpoint lease is no longer the live scope lease")
        }
        committed = nextCursor
    }
}

internal class StaleLeaseException(
    message: String,
) : RuntimeException(message)

internal class RecordingApplier(
    var liveLease: SyncScopeLease? = null,
    private val outcome: ApplyOutcome = ApplyOutcome.Applied,
) : SyncEventApplier {
    val applyCalls: MutableList<ApplyCall> = mutableListOf()
    var lastLease: SyncScopeLease? = null
        private set
    var lastScope: SyncScope? = null
        private set

    override suspend fun apply(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
    ): ApplyOutcome {
        lastLease = lease
        lastScope = scope
        applyCalls += ApplyCall(scope, lease, event)
        val live = liveLease
        if (live != null && lease != live) {
            return ApplyOutcome.ScopeGone
        }
        return outcome
    }
}
