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
 *
 * Request methods carry the [SyncScopeLease] of the scope incarnation that owns
 * the work. The adapter must bind the request to the authenticated session for
 * that lease and reject stale leases rather than using a newer session after an
 * account switch. A push request carries the active push-cycle [scope] plus
 * each patch's originating [SyncScopedPatch.scope] so a mixed profile/account
 * batch can route each patch while keeping the authenticated owner from the
 * session. [SyncScope.ownerId] is local partitioning metadata and must never be
 * serialized as server authorization identity.
 */
public interface SyncTransport {
    public suspend fun push(
        scope: SyncScope,
        patches: List<SyncScopedPatch>,
        lease: SyncScopeLease,
    ): PushBatchResult

    public suspend fun pull(
        cursor: SyncCursor?,
        limit: Int,
        lease: SyncScopeLease,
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

    /**
     * Claims up to [limit] pending outbox records for [scope] under [lease].
     * The adapter must atomically verify [lease] is still live for [scope];
     * a stale lease must return an empty list and claim nothing.
     */
    public suspend fun claimOutbox(
        scope: SyncScope,
        limit: Int,
        nowEpochMillis: Long,
        lease: SyncScopeLease,
    ): List<SyncOutboxRecord>

    /**
     * Settles push [outcomes] for [scope] under [lease]. The adapter must
     * atomically reject the settlement when [lease] is no longer the live scope
     * incarnation. Otherwise, for each outcome the adapter compares the current
     * in-flight marker of the relevant shadow against [expectedInFlightPatchIds]
     * (keyed by patch id) before mutating confirmed state, so a stale response
     * cannot confirm or clear a newer in-flight patch.
     */
    public suspend fun settlePushOutcomes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        expectedInFlightPatchIds: Map<String, String>,
        lease: SyncScopeLease,
    )

    /**
     * Releases claimed patches under [lease] without losing the outbox
     * operation or its stable patch id. A stale lease is a no-op and must not
     * affect a recreated scope; genuine storage failures are still reported as
     * exceptions.
     */
    public suspend fun releaseClaims(
        scope: SyncScope,
        patchIds: Set<String>,
        lease: SyncScopeLease,
    )

    public suspend fun loadShadow(
        scope: SyncScope,
        documentType: String,
        documentId: String,
    ): SyncShadowRecord?

    /**
     * Stores [record] in the dead-letter set for [scope] under [lease].
     * Returns `true` when shelved; returns `false` without mutating anything
     * when [lease] is no longer the live scope incarnation.
     */
    public suspend fun shelve(
        scope: SyncScope,
        record: SyncDeadLetterRecord,
        lease: SyncScopeLease,
    ): Boolean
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

/**
 * Delegates one pull event to the consumer's per-document application handlers.
 *
 * The consumer adapter must atomically verify [lease] against the active
 * incarnation of [scope] in the same transaction or atomic boundary that applies
 * [event]. The check and event mutation must not be separate unprotected
 * operations; no page-wide transaction is required. If [lease] is stale, return
 * [ApplyOutcome.ScopeGone] without changing any state.
 */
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
