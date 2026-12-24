package io.github.gazon1.syncengine.contract

/**
 * Resolves the eligible local scope. Returning null means there is no active
 * scope; the engine has no account-selection policy of its own.
 */
public interface SyncScopeProvider {
    public suspend fun currentScope(): SyncScope?
}

/**
 * Authenticated transport boundary. The implementation derives server identity
 * from the authenticated session; no local owner/profile id is accepted as an
 * authorization override.
 */
public interface SyncTransport {
    public suspend fun push(patches: List<SyncPatch>): PushBatchResult

    public suspend fun pull(
        cursor: SyncCursor?,
        limit: Int,
    ): PullPage
}

/**
 * Persistence port for scoped outbox, shadow and dead-letter state. The
 * consumer adapter owns the database/transactions.
 */
public interface SyncStorage {
    /**
     * Atomically enqueues [outbox] together with its [shadow] marker. This is a
     * single storage operation that joins the consumer's existing UnitOfWork:
     * local entity mutation, outbox row and shadow marker commit or roll back
     * together.
     */
    public suspend fun enqueueWithShadow(
        outbox: SyncOutboxRecord,
        shadow: SyncShadowRecord,
    )

    public suspend fun claimOutbox(
        scope: SyncScope,
        limit: Int,
        nowEpochMillis: Long,
    ): List<SyncOutboxRecord>

    /**
     * Settles push [outcomes] for [scope]. For each outcome the adapter
     * compares the current in-flight marker of the relevant shadow against
     * [expectedInFlightPatchIds] (keyed by patch id) before mutating confirmed
     * state, so a stale response cannot confirm or clear a newer in-flight
     * patch.
     */
    public suspend fun settlePushOutcomes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        expectedInFlightPatchIds: Map<String, String>,
    )

    /** Releases claimed patches without losing the outbox operation or its stable patch id. */
    public suspend fun releaseClaims(
        scope: SyncScope,
        patchIds: Set<String>,
    )

    public suspend fun loadShadow(
        scope: SyncScope,
        documentType: String,
        documentId: String,
    ): SyncShadowRecord?

    public suspend fun shelve(
        scope: SyncScope,
        record: SyncDeadLetterRecord,
    )
}

/**
 * Cursor capture and conditional commit. [capture] pairs the current cursor
 * with the live scope incarnation lease; [commit] advances the cursor only
 * when [checkpoint]'s lease is still the live lease for that scope.
 */
public interface SyncCursorStore {
    public suspend fun capture(scope: SyncScope): CursorCheckpoint?

    public suspend fun commit(
        checkpoint: CursorCheckpoint,
        nextCursor: SyncCursor,
    )
}

/** Delegates one pull event to the consumer's per-document application handlers. */
public interface SyncEventApplier {
    public suspend fun apply(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
    ): ApplyOutcome
}

/** Receives typed, non-sensitive diagnostics. Implementations must not block on I/O. */
public interface SyncDiagnostics {
    public fun record(event: SyncDiagnosticEvent)
}
