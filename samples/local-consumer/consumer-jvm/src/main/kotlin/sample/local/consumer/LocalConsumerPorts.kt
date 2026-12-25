package sample.local.consumer

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.CursorCheckpoint
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncCursorStore
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventApplier
import io.github.gazon1.syncengine.contract.SyncInFlightMarker
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncScopeProvider
import io.github.gazon1.syncengine.contract.SyncShadowConfirmation
import io.github.gazon1.syncengine.contract.SyncShadowConfirmationOutcome
import io.github.gazon1.syncengine.contract.SyncShadowRecord
import io.github.gazon1.syncengine.contract.SyncStorage
import io.github.gazon1.syncengine.contract.SyncTransport
import io.github.gazon1.syncengine.contract.SyncValue
import io.github.gazon1.syncengine.contract.WallClock

/**
 * The consumer's own scope incarnation token.
 *
 * The library never mints a lease and never inspects its contents: the consumer decides
 * whether the token is still live. The token is a value type, so the library's value-based
 * lease comparison works with it.
 */
data class LocalLease(
    val incarnation: Long,
) : SyncScopeLease

/**
 * The consumer's authenticated session.
 *
 * It owns the live incarnation of the scope. A profile switch rotates the incarnation, a
 * profile deletion ends it. Every mutation of the consumer's storage is guarded by the
 * liveness of the captured lease, exactly as the contract requires.
 */
class LocalSession(
    private val scope: SyncScope,
) {
    private var incarnation: Long = 1L
    private var alive: Boolean = true

    fun currentScope(): SyncScope = scope

    fun liveLease(): LocalLease? = if (alive) LocalLease(incarnation) else null

    fun isLive(lease: SyncScopeLease): Boolean = alive && lease == LocalLease(incarnation)

    /** Simulates a profile switch: the old incarnation becomes stale. */
    fun rotateIncarnation() {
        incarnation += 1
    }

    /** Simulates a profile deletion. */
    fun delete() {
        alive = false
    }
}

/** The consumer's scope provider: the scope of the currently active profile. */
class LocalScopeProvider(
    private val session: LocalSession,
) : SyncScopeProvider {
    override suspend fun currentScope(): SyncScope? = session.currentScope()
}

/** A deterministic wall clock: the consumer owns the persisted timestamps. */
class LocalWallClock(
    private var now: Long = 1_700_000_000_000L,
) : WallClock {
    override fun nowEpochMillis(): Long = now

    fun advance(millis: Long) {
        now += millis
    }
}

/** A deterministic monotonic clock: elapsed time only, never persisted. */
class LocalMonotonicClock : MonotonicClock {
    private var nanos: Long = 0L

    override fun nowNanos(): Long {
        val current = nanos
        nanos += 1_000L
        return current
    }
}

/** Records the diagnostics events the engine emits. */
class RecordingDiagnostics : SyncDiagnostics {
    private val recorded = mutableListOf<SyncDiagnosticEvent>()

    override fun record(event: SyncDiagnosticEvent) {
        recorded += event
    }

    fun events(): List<SyncDiagnosticEvent> = recorded.toList()
}

/** The consumer's own persistence adapter: outbox, shadow, dead letters and the cursor. */
class LocalStorage(
    private val session: LocalSession,
) : SyncStorage {
    private val outbox = LinkedHashMap<String, SyncOutboxRecord>()
    private val shadows = LinkedHashMap<String, SyncShadowRecord>()
    private val deadLetters = mutableListOf<SyncDeadLetterRecord>()
    private val claimed = mutableSetOf<String>()

    fun pendingRecords(): List<SyncOutboxRecord> = outbox.values.toList()

    fun shadowOf(
        scope: SyncScope,
        documentType: String,
        documentId: String,
    ): SyncShadowRecord? = shadows[shadowKey(scope, documentType, documentId)]

    fun deadLetters(): List<SyncDeadLetterRecord> = deadLetters.toList()

    override suspend fun enqueueWithShadow(
        outbox: SyncOutboxRecord,
        shadow: SyncShadowRecord,
    ) {
        // One atomic storage operation: the outbox row and the shadow marker are written
        // together or not at all.
        this.outbox[outbox.patch.patchId] = outbox
        this.shadows[shadowKey(shadow.scope, shadow.documentType, shadow.documentId)] = shadow
    }

    override suspend fun claimOutbox(
        scope: SyncScope,
        limit: Int,
        nowEpochMillis: Long,
        includeSameOwnerAccountScope: Boolean,
        lease: SyncScopeLease,
    ): List<SyncOutboxRecord> {
        // A stale lease claims nothing.
        if (!session.isLive(lease)) return emptyList()
        val candidates =
            outbox.values
                .filter { record ->
                    record.scope == scope ||
                        (
                            includeSameOwnerAccountScope &&
                                record.scope.ownerId == scope.ownerId &&
                                record.scope.profileId.isEmpty()
                        )
                }.sortedBy { it.createdAtEpochMillis }
                .take(limit)
        val claimedRecords = mutableListOf<SyncOutboxRecord>()
        for (record in candidates) {
            claimed += record.patch.patchId
            val key = shadowKey(record.scope, record.patch.documentType, record.patch.documentId)
            val shadow = shadows[key]
            if (shadow != null) {
                // The claimed patch's id is the in-flight marker of its shadow.
                shadows[key] =
                    shadow.copy(
                        inFlightPatchId = record.patch.patchId,
                        inFlightFields =
                            pendingFields(
                                shadow.confirmedFields,
                                record.patch.operations,
                            ),
                    )
            }
            claimedRecords += record
        }
        return claimedRecords
    }

    override suspend fun settlePushOutcomes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        expectedInFlightMarkers: Map<String, SyncInFlightMarker>,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    ) {
        for (outcome in outcomes) {
            val patchId = outcome.patchId
            val record = outbox[patchId] ?: continue
            val recordScope = recordScopes[patchId] ?: continue
            // The original scope of the record is authoritative.
            if (recordScope != record.scope) continue
            if (!session.isLive(lease)) continue
            val key = shadowKey(record.scope, record.patch.documentType, record.patch.documentId)
            val shadow = shadows[key] ?: continue
            val expectedMarker = expectedInFlightMarkers[patchId]?.value ?: continue
            // The shadow must carry the exact in-flight marker of this operation.
            if (shadow.inFlightPatchId != expectedMarker) continue
            when (outcome) {
                is PushOutcome.Accepted -> {
                    outbox.remove(patchId)
                    claimed.remove(patchId)
                    shadows[key] =
                        shadow.copy(
                            confirmedVersion = outcome.serverVersion,
                            confirmedFields = shadow.inFlightFields ?: shadow.confirmedFields,
                            inFlightPatchId = null,
                            inFlightFields = null,
                        )
                }

                is PushOutcome.Conflict -> {
                    outbox[patchId] = record.copy(attempt = record.attempt + 1)
                    shadows[key] = shadow.copy(inFlightPatchId = null, inFlightFields = null)
                }

                is PushOutcome.RetryableFailure,
                is PushOutcome.DeliveryUnknown,
                -> {
                    // The retry keeps the operation identity and the original scope.
                    outbox[patchId] = record.copy(attempt = record.attempt + 1)
                    shadows[key] = shadow.copy(inFlightPatchId = null, inFlightFields = null)
                }

                is PushOutcome.TerminalRejected -> {
                    // A definitive rejection changes nothing in the storage: the engine
                    // dead-letters the record itself, the consumer does not retry it here.
                }
            }
        }
    }

    override suspend fun releaseClaims(
        scope: SyncScope,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    ) {
        if (!session.isLive(lease)) return
        for (patchId in recordScopes.keys) {
            claimed.remove(patchId)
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
        // A stale lease writes nothing: the scope is gone.
        if (!session.isLive(lease)) return SyncShadowConfirmationOutcome.ScopeGone
        val key = shadowKey(scope, confirmation.documentType, confirmation.documentId)
        val existing = shadows[key]
        val storedVersion = existing?.confirmedVersion
        if (storedVersion != null && storedVersion > confirmation.confirmedVersion) {
            // The shadow already holds a newer confirmed version: an old pull must
            // not overwrite it.
            return SyncShadowConfirmationOutcome.Superseded
        }
        // The confirmed state follows the server. A missing shadow is inserted:
        // the document was never pushed by this device. The in-flight marker and
        // the in-flight fields survive the confirmation unchanged.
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
        if (!session.isLive(lease)) return false
        if (record.kind == DeadLetterKind.UNREADABLE_INBOUND) {
            deadLetters += record
            return true
        }
        val outboxRecord = outbox[record.operationId] ?: return false
        if (outboxRecord.scope != record.scope) return false
        val key =
            shadowKey(
                outboxRecord.scope,
                outboxRecord.patch.documentType,
                outboxRecord.patch.documentId,
            )
        val shadow = shadows[key] ?: return false
        if (shadow.inFlightPatchId != record.operationId) return false
        deadLetters += record
        outbox.remove(record.operationId)
        claimed.remove(record.operationId)
        shadows[key] = shadow.copy(inFlightPatchId = null, inFlightFields = null)
        return true
    }

    private fun shadowKey(
        scope: SyncScope,
        documentType: String,
        documentId: String,
    ): String = "${scope.ownerId}|${scope.profileId}|$documentType|$documentId"

    /** The pending document state a queued patch would produce. */
    private fun pendingFields(
        confirmed: Map<String, SyncValue>,
        operations: List<PatchOperation>,
    ): Map<String, SyncValue> {
        val pending = confirmed.toMutableMap()
        for (operation in operations) {
            when (operation) {
                is PatchOperation.Set -> {
                    pending[operation.field] = operation.value
                }

                is PatchOperation.Unset -> {
                    pending.remove(operation.field)
                }

                is PatchOperation.Append -> {
                    pending[operation.field] =
                        SyncValue.ArrayValue(
                            (pending[operation.field] as? SyncValue.ArrayValue)?.values.orEmpty() +
                                operation.values,
                        )
                }

                is PatchOperation.Remove -> {
                    pending[operation.field] =
                        SyncValue.ArrayValue(
                            (pending[operation.field] as? SyncValue.ArrayValue)
                                ?.values
                                ?.filterNot { it in operation.values }
                                .orEmpty(),
                        )
                }
            }
        }
        return pending
    }
}

/** The consumer's cursor store: the cursor advances only under the captured live lease. */
class LocalCursorStore(
    private val session: LocalSession,
) : SyncCursorStore {
    private val cursors = mutableMapOf<SyncScope, SyncCursor>()

    fun cursorOf(scope: SyncScope): SyncCursor? = cursors[scope]

    override suspend fun capture(scope: SyncScope): CursorCheckpoint? {
        val lease = session.liveLease() ?: return null
        return CursorCheckpoint(scope, cursors[scope], lease)
    }

    override suspend fun commit(
        checkpoint: CursorCheckpoint,
        nextCursor: SyncCursor,
    ) {
        // The conditional commit: a stale lease does not advance the cursor.
        if (!session.isLive(checkpoint.lease)) return
        cursors[checkpoint.scope] = nextCursor
    }
}

/** The consumer's remote state: a deterministic event log and the accepted patches. */
class LocalServer {
    val events: MutableList<SyncEvent> = mutableListOf()
    val acceptedPatches: MutableList<String> = mutableListOf()

    fun append(event: SyncEvent) {
        events += event
    }
}

/**
 * The consumer's transport adapter.
 *
 * It is bound to the authenticated session of the scope incarnation: a request of a stale
 * lease is refused instead of being answered with the state of a newer session.
 */
class LocalTransport(
    private val session: LocalSession,
    private val server: LocalServer,
) : SyncTransport {
    override suspend fun push(
        scope: SyncScope,
        patches: List<io.github.gazon1.syncengine.contract.SyncScopedPatch>,
        lease: SyncScopeLease,
    ): PushBatchResult {
        check(session.isLive(lease)) { "the transport session is not live for this lease" }
        val outcomes =
            patches.map { scoped ->
                val patchId = scoped.patch.patchId
                server.acceptedPatches += patchId
                PushOutcome.Accepted(patchId, serverVersion = 1L)
            }
        return PushBatchResult(outcomes)
    }

    override suspend fun pull(
        cursor: SyncCursor?,
        limit: Int,
        lease: SyncScopeLease,
    ): PullPage {
        check(session.isLive(lease)) { "the transport session is not live for this lease" }
        val start = cursor?.value?.toIntOrNull() ?: 0
        val end = minOf(start + limit, server.events.size)
        val pageEvents = server.events.subList(start, end).toList()
        // The next cursor advances; an empty terminal page repeats it and advances nothing.
        val next = SyncCursor(end.toString())
        return PullPage(
            events = pageEvents,
            nextCursor = next,
            hasMore = end < server.events.size,
        )
    }
}

/** A document of the consumer's own model. */
data class LocalDocument(
    val version: Long,
    val fields: Map<String, SyncValue>,
)

/**
 * The consumer's event applier.
 *
 * It applies the event in its own transaction and validates the captured lease atomically
 * with the write. The write is idempotent: replaying the same event yields the same state.
 */
class LocalEventApplier(
    private val session: LocalSession,
) : SyncEventApplier {
    private val documents = mutableMapOf<String, LocalDocument>()

    fun documentOf(documentId: String): LocalDocument? = documents[documentId]

    override suspend fun apply(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
    ): ApplyOutcome {
        if (!session.isLive(lease)) return ApplyOutcome.ScopeGone
        val current = documents[event.documentId]
        if (current != null && current.version >= event.version) {
            // A replay of an already applied event is safe: nothing changes.
            return ApplyOutcome.Superseded
        }
        val fields =
            (event.payload as? SyncValue.ObjectValue)?.fields
                ?: return ApplyOutcome.Corrupt("the payload is not a document object")
        documents[event.documentId] = LocalDocument(event.version, fields)
        return ApplyOutcome.Applied
    }
}
