package io.github.gazon1.syncengine.contract

/**
 * Resolves the eligible local scope. Returning null means there is no active
 * scope; the engine has no account-selection policy of its own.
 */
public interface SyncScopeProvider {
    /**
     * The scope the engine may work on, or null when there is no active scope.
     * The engine has no account-selection policy of its own: the consumer
     * decides which account and profile are eligible.
     *
     * A null result is not a failure. Cancellation propagates to the caller.
     */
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
    /**
     * Delivers one batch of [patches] for the push cycle [scope].
     *
     * The adapter derives the server identity from the authenticated session;
     * no owner or profile id in the request may override it. Each patch keeps
     * its own originating scope in [SyncScopedPatch.scope], so a mixed batch can
     * be routed per patch. The request is bound to the incarnation of [lease]:
     * a stale lease must be rejected instead of being served with a newer
     * session.
     *
     * A partial result is valid: every patch settles on its own outcome. A
     * protocol failure of the whole batch is reported as an exception, and the
     * engine turns it into a delivery-unknown outcome per patch, so no patch
     * is silently reported as delivered.
     *
     * The adapter sends [SyncPatch.patchId] unchanged: it never rewrites,
     * regenerates or coalesces the identity of a patch, and a retry of the
     * same operation carries the same id. The id is the deduplication identity
     * of the operation for a server that deduplicates, and the server's
     * authenticated identity - never [SyncScope.ownerId] or
     * [SyncScope.profileId] - is the other half of that key. A server that
     * replays the original result of a duplicate request answers for the
     * original patch id, and the adapter reports it as the outcome of that
     * patch. The library provides this retry identity; exactly-once server
     * application is the server's obligation and is never claimed here.
     *
     * Cancellation propagates to the caller.
     */
    public suspend fun push(
        scope: SyncScope,
        patches: List<SyncScopedPatch>,
        lease: SyncScopeLease,
    ): PushBatchResult

    /**
     * Fetches one bounded page after [cursor]. A null [cursor] means the adapter has
     * no stored cursor for the scope: that is the adapter's authoritative initial
     * position and never an error. The returned page carries the server's next
     * position; its `nextCursor` is null only when the page advances nothing.
     */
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
     * Claims up to [limit] pending outbox records for the active push cycle
     * [scope] under [lease]. The adapter must atomically verify [lease] is still
     * live for [scope] and, when [includeSameOwnerAccountScope] is true, for the
     * same owner's account scope resolved by the adapter. A stale lease must
     * return an empty list and claim nothing.
     *
     * When account-scope inclusion is requested, pending profile records are
     * followed by pending same-owner account-scope records in one combined
     * batch bounded by [limit]. Records of other owners and non-account
     * profiles of the same owner must never be included. Every returned record
     * retains its original [SyncOutboxRecord.scope], and returned patch ids
     * must uniquely identify one outbox record across the mixed batch.
     */
    public suspend fun claimOutbox(
        scope: SyncScope,
        limit: Int,
        nowEpochMillis: Long,
        includeSameOwnerAccountScope: Boolean,
        lease: SyncScopeLease,
    ): List<SyncOutboxRecord>

    /**
     * Settles push [outcomes] for the active push cycle [scope] under [lease].
     * [recordScopes] maps every outcome patch id to its original
     * [SyncOutboxRecord.scope], which must be [scope] or the same owner's
     * account scope. The adapter must atomically verify [lease] is still live
     * for all involved scopes and reject the settlement without mutation when
     * it is stale; an invalid or incomplete [recordScopes] mapping is likewise
     * rejected before any mutation.
     *
     * For each outcome the adapter identifies the shadow by the original
     * [recordScopes][patchId] scope and the documentType/documentId of the
     * matching outbox record, then compares its in-flight marker against
     * [expectedInFlightMarkers][patchId].value. The marker of a claimed patch is
     * always that patch's id, because the engine builds it as
     * `SyncInFlightMarker(patchId)`, so the adapter must store the claimed patch id
     * in the shadow's `SyncShadowRecord.inFlightPatchId`. The marker type is publicly
     * constructible and carries no guarantee of its own, so the adapter compares the
     * supplied marker against the shadow's stored marker instead of trusting the
     * supplied value.
     * The outbox record, shadow and expected marker must all exist and equal the
     * shadow's in-flight marker exactly; missing or mismatched state skips that
     * outcome without changing shadow, outbox, attempt, retry or dead-letter
     * state. Patch ids must uniquely identify one claimed outbox record within a
     * mixed batch.
     *
     * The two maps answer different questions and must not be mixed up:
     * [expectedInFlightMarkers] is keyed by the stable operation identity
     * (`PushOutcome.patchId`) and holds the marker the shadow must carry,
     * while [recordScopes] is keyed by the same operation identity and holds the
     * original scope of that outbox record.
     */
    public suspend fun settlePushOutcomes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        expectedInFlightMarkers: Map<String, SyncInFlightMarker>,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    )

    /**
     * Releases claims identified by [recordScopes] (patch id to original record
     * scope) that belong to the active push cycle [scope] and were acquired
     * under [lease]. The adapter must atomically verify [lease] is still live
     * for all involved scopes; a stale lease is a no-op and must not affect
     * claims belonging to a recreated scope or a new incarnation. Release must
     * not lose the outbox operation or its stable patch id; genuine storage
     * failures are still reported as exceptions.
     */
    public suspend fun releaseClaims(
        scope: SyncScope,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    )

    /**
     * Loads the shadow record of one document of [scope], or null when the
     * consumer has no shadow for it.
     *
     * The engine uses the shadow as the guard of the in-flight state: a
     * missing record means the consumer has no confirmed version and no
     * in-flight marker for that document.
     */
    public suspend fun loadShadow(
        scope: SyncScope,
        documentType: String,
        documentId: String,
    ): SyncShadowRecord?

    /**
     * Confirms the state the server holds for one pulled document.
     *
     * The pull calls this after an inbound event was applied successfully, so
     * that the confirmed shadow state follows the server: the next outbound
     * diff is taken against what the server holds and not against a stale
     * snapshot. This is the only operation that writes the confirmed state of
     * an inbound document; the event applier writes the application state and
     * does not write the confirmed state.
     *
     * The adapter must, in one atomic operation:
     *
     * - verify that [lease] is still the live lease of [scope] and, when the
     *   consumer maps the document type to another scope (an account-scoped
     *   document belongs to the account, not to the profile the pull works in),
     *   that the scope the shadow lives in is live as well. A stale lease
     *   returns [SyncShadowConfirmationOutcome.ScopeGone] without writing
     *   anything;
     * - write the confirmed version and the confirmed fields of
     *   [confirmation] into the shadow of the document, inserting the shadow
     *   when it does not exist yet, because a document this device never pushed
     *   has no shadow until the server holds it;
     * - leave the in-flight marker and the in-flight fields of the shadow
     *   untouched. A pull confirmation moves the confirmed state only: it must
     *   neither clear nor promote an in-flight operation, and an in-flight
     *   operation that is newer than the confirmation keeps its marker.
     *
     * A shadow that already holds a newer confirmed version is not overwritten:
     * the operation returns [SyncShadowConfirmationOutcome.Superseded] and
     * writes nothing, so an old pull cannot overwrite a newer confirmed state.
     */
    public suspend fun confirmPulledDocument(
        scope: SyncScope,
        confirmation: SyncShadowConfirmation,
        lease: SyncScopeLease,
    ): SyncShadowConfirmationOutcome

    /**
     * Stores [record] in the dead-letter set for its original [record.scope]
     * while atomically verifying [lease] is still live for the active push
     * cycle [scope] and that [record.scope] is [scope] or the same owner's
     * account scope.
     *
     * For outbound kinds ([DeadLetterKind.RETRY_BUDGET_EXHAUSTED] and
     * [DeadLetterKind.TERMINAL_OUTBOUND_REJECTION]) the adapter must also
     * atomically find the outbox record by [SyncDeadLetterRecord.operationId],
     * verify its scope equals [record.scope], locate the shadow by the outbox
     * record's documentType/documentId and require
     * `shadow.inFlightPatchId == record.operationId`. Only when all checks
     * match may it store the dead letter, remove the outbox record, clear the
     * in-flight marker and release the claim. When the outbox record, shadow
     * or marker is missing or mismatched the call returns `false` without
     * mutating anything.
     *
     * For [DeadLetterKind.UNREADABLE_INBOUND] the adapter stores the dead
     * letter keyed by the inbound event id and must not look up or remove an
     * outbound outbox record, modify a shadow or touch outbound claims; the
     * two identifier spaces are unrelated.
     *
     * Returns `true` when shelved; returns `false` without mutating anything
     * when [lease] is no longer live for the active cycle or when the outbound
     * compare-before-shelve guard does not match.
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
 * when [checkpoint]'s lease is still the live lease for that scope. The
 * consumer adapter must keep the same captured lease live for every scope a
 * push cycle includes from that owner (active profile and same-owner account
 * scope), invalidating it when either scope is deleted/recreated or the
 * account/session switches.
 */
public interface SyncCursorStore {
    /**
     * Captures the current cursor of [scope] together with the lease of the
     * live scope incarnation, or null when the scope has no cursor yet.
     *
     * The captured lease is the guard of the later commit: it has to stay
     * live until the checkpoint is committed.
     */
    public suspend fun capture(scope: SyncScope): CursorCheckpoint?

    /**
     * Advances the cursor of [checkpoint] to [nextCursor], but only while the
     * captured lease is still the live lease of that scope.
     *
     * A stale lease must leave the cursor unchanged: the commit is the point
     * where the engine promises that the applied events are durable, so it may
     * not happen after the scope was deleted, recreated or switched.
     */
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
    /**
     * Applies one [event] of [scope] and reports what happened.
     *
     * The applier owns the application state and decides the outcome. The
     * engine acts on it: [ApplyOutcome.Applied], [ApplyOutcome.Skipped] and
     * [ApplyOutcome.Superseded] let the cursor advance, every other outcome
     * holds it at the last safe checkpoint.
     *
     * The lease check and the mutation belong to the same atomic boundary of
     * the consumer. A stale lease is reported as [ApplyOutcome.ScopeGone]
     * without any state change. Cancellation propagates to the caller.
     */
    public suspend fun apply(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
    ): ApplyOutcome
}

/**
 * Receives typed, non-sensitive diagnostics without blocking on I/O.
 * `record` is observational: ordinary [Exception]s thrown by an observer are
 * isolated by the engine and cannot change sync results or mask transport,
 * storage, settlement or cancellation failures; fatal [Error]s are not
 * suppressed. Observer calls must not recursively trigger sync work.
 */
public interface SyncDiagnostics {
    /**
     * Receives one typed event.
     *
     * The call must not block and must not trigger sync work; the engine
     * isolates an ordinary [Exception] of the observer and counts it, so a
     * failing observer cannot change the result of the operation nor mask the
     * failure the operation was already reporting. A fatal [Error] is not
     * suppressed.
     */
    public fun record(event: SyncDiagnosticEvent)
}
