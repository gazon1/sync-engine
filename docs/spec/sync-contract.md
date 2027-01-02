# Sync Contract Specification

- Status: Implemented foundation; public API not frozen
- Issue: https://github.com/gazon1/sync-engine/issues/3
- API edge-case closure: https://github.com/gazon1/sync-engine/issues/15 (this revision)
- Delivery and idempotency clarification: https://github.com/gazon1/sync-engine/issues/47 (parent epic https://github.com/gazon1/sync-engine/issues/45)
- Source baseline: https://github.com/gazon1/sing/tree/1a8914b5bdeb5adb428a70e70c1113abdea68743
- Governing decisions: SingularityApp #3747 and docs/decisions/2026-12-18-the-sync-core-is-two-modules.md
- Parent extraction epic: https://github.com/gazon1/sing/issues/3744

This is the normative v1 API/behavior specification. Implementation must not invent alternative semantics for scope, cursor safety, retry, shadow settlement, or transaction ownership.

Revision note (issue #15): this revision closes the declaration-level ambiguities
found while implementing #4/#5. It adds the named settlement marker type, the explicit
pull page/cursor matrix, the request-cursor nullability rule, the validation-ownership
split and the diagnostics-observer isolation rule. It does not change the push/pull
algorithm, the wire format, the storage format or the module layout.

Revision note (issue #47): this revision adds section 6.1, which separates the client-side
retry identity from the server-side end-to-end idempotency and states the server proof
obligations. It does not change the push/pull algorithm, the public API, the patch id
format, the retry policy, the wire format, the storage format or the module layout.

## 1. Modules and dependencies

Exactly two production modules:

\`\`\`text
:sync-contract -> Kotlin stdlib (+ kotlinx.serialization only if required)
:sync-engine   -> :sync-contract + kotlinx.coroutines

SingularityApp:
:core-database -> implements storage/cursor/HLC ports using the EXISTING Room database
:shared        -> composes engine; owns app, transport and event-handler adapters
\`\`\`

No Room, Android, Compose, Koin, Supabase, HTTP client, AuthRepository, Sing model, AppError, app logger, or JsonElement in public contract. Android + JVM targets only. No new database, :sync-room, Supabase module, service locator, plugin framework, or third production module.

Reusable fakes/scenarios belong in commonTest of the two modules, not a third production module.

## 2. Package and conventions

Public package prefix: io.github.gazon1.syncengine.contract. Keep explicit API. Contract methods doing I/O/waiting are suspend. No Flow dependency. Prefer immutable data classes/read-only collections. Reject blank identifiers, negative limits/timestamps where invalid, and duplicate operation IDs at boundaries.

## 3. Scope and identity

\`\`\`kotlin
@Serializable
public data class SyncScope(val ownerId: String, val profileId: String)

@Serializable
public data class SyncIdentity(val nodeId: String)

public interface SyncScopeLease
\`\`\`

- SyncScope is a local persistence partition only, never an authorization credential. The scope passed to a push cycle identifies the active profile context; `SyncOutboxRecord.scope` identifies the actual partition of each record and must be preserved through claim, settlement, retry, dead-letter and release.
- Empty profileId account-scope meaning is resolved by the consumer adapter, not engine.
- A push cycle may include pending same-owner account-scope records together with active-profile records in one combined batch; records of other owners and non-account profiles are never included. When account-scope inclusion is requested, profile records are followed by same-owner account-scope records, each retaining its own `SyncOutboxRecord.scope`.
- nodeId is stable consumer-provided HLC node identity; library does not generate/register it.
- SyncScopeLease is an opaque incarnation/liveness token minted by consumer adapter and carried unchanged through transport push/pull, event apply, outbox claim/release, dead-letter shelving, push settlement and cursor commit. Lease equality is value-based over the immutable incarnation token: repeated representations of the same token must compare equal, tokens for different incarnations must compare unequal, and callers must not rely on reference identity. The token contents are never inspected and the lease is not an authorization credential. In a push cycle the captured lease must remain live for the active profile scope and any same-owner account scope included in that cycle; stale cycles after scope deletion/recreation or account switch cannot mutate any involved scope or use a newer session. The same captured lease is used for pull event application and cursor commit.
- The lease is not a constructible authorization token: the contract exposes no factory, builder or constructor that derives a lease from a [SyncScope], an owner id, a profile id or any other local value, and the engine never mints one. The consumer adapter mints the token from its own session/incarnation state and is the only party that can decide whether it is still live. A lease implementation must therefore not be derivable from, or reversible into, a scope identity.
- Lease validation is a comparison against the adapter's current live token for the scope, never an inspection of the token contents. A lease that compares unequal to the live token is stale: the engine stops that cycle (no apply, no commit, no settlement, no release) and the adapter must reject the mutation without changing any state.
- Server identity comes exclusively from authenticated transport session. No transport API accepts ownerId/profileId as authorization override; adapters must not serialize local owner/profile IDs as server identity.

## 4. Generic document and lossless values

\`\`\`kotlin
@Serializable
public data class SyncDocument(
    val documentType: String,
    val documentId: String,
    val fields: Map<String, SyncValue>,
)

@Serializable
public data class DocumentDescriptor(
    val documentType: String,
    val knownFields: Set<String>,
    val writableFields: Set<String>,
)

@Serializable
public sealed interface SyncValue {
    @Serializable @SerialName("null") public data object Null : SyncValue
    @Serializable @SerialName("text") public data class Text(val value: String) : SyncValue
    @Serializable @SerialName("boolean") public data class BooleanValue(val value: Boolean) : SyncValue
    @Serializable @SerialName("number") public data class Number(val raw: String) : SyncValue
    @Serializable @SerialName("array") public data class ArrayValue(val values: List<SyncValue>) : SyncValue
    @Serializable @SerialName("object") public data class ObjectValue(val fields: Map<String, SyncValue>) : SyncValue
}
\`\`\`

Absent map key means missing field; SyncValue.Null means explicit null. Number.raw is validated canonical decimal text and must preserve precision (never round-trip through Double). The complete accepted grammar is `-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?`: optional minus sign only (no plus sign), integer part either a single `0` or a non-zero digit followed by digits (no leading zeros), optional fraction with `.` and at least one digit, optional exponent `e`/`E` with optional `+`/`-` and at least one digit. The whole string must match; whitespace, leading/trailing junk, underscores, hexadecimal, `NaN`/`Infinity`, bare dots and missing exponent digits are rejected deterministically with `IllegalArgumentException`. Raw text is preserved exactly and is never normalized, reformatted or converted through floating-point or arbitrary-precision numeric parsing. Arrays/objects are recursive. Object key order is not semantically significant. JSON and Protobuf codecs map to this algebra; JsonElement is not public API. The same algebra carries an event `payload`, including a non-object value that an adapter needs to preserve for corrupt-payload classification.

Preserve protocol operations as distinct types:

\`\`\`kotlin
@Serializable
public sealed interface PatchOperation {
    public val field: String
    @Serializable public data class Set(override val field: String, val value: SyncValue) : PatchOperation
    @Serializable public data class Unset(override val field: String) : PatchOperation
    @Serializable public data class Append(override val field: String, val values: List<SyncValue>) : PatchOperation
    @Serializable public data class Remove(override val field: String, val values: List<SyncValue>) : PatchOperation
}
\`\`\`

Missing field is no operation; explicit null is Set(field, SyncValue.Null). Do not collapse SET/UNSET/APPEND/REMOVE into nullable values. DocumentDescriptor is consumer-provided. Sing's DocType registry, feature mappings, capabilities and field allowlists stay in Sing.

## 5. HLC and clocks

\`\`\`kotlin
@Serializable
public data class HlcTimestamp(
    val physicalTimeMillis: Long,
    val logicalCounter: Long,
    val nodeId: String,
)

public interface HlcStore {
    public suspend fun load(nodeId: String): HlcTimestamp?
    public suspend fun save(timestamp: HlcTimestamp)
}

public interface WallClock {
    public fun nowEpochMillis(): Long
}

public interface MonotonicClock {
    public fun nowNanos(): Long
}
\`\`\`

HLC physical time and persisted retry/creation timestamps use wall-clock epoch time. Elapsed duration, timeout budgets and in-process deadlines use monotonic time only. Never persist monotonic readings. Consumer supplies stable nodeId and HLC persistence; engine owns HLC ordering/merge algorithm. Sing OutboxService.monoNow currently reads epoch wall time: correct abstraction/name during extraction without changing persisted timestamp meaning.

## 6. Patch, event, cursor and outcomes

\`\`\`kotlin
@Serializable
public data class SyncPatch(
    val patchId: String, val documentType: String, val documentId: String,
    val baseVersion: Long?, val operations: List<PatchOperation>, val timestamp: HlcTimestamp,
)

@Serializable
public data class SyncScopedPatch(
    val scope: SyncScope, val patch: SyncPatch,
)

@Serializable
public enum class SyncEventKind { CREATED, UPDATED, DELETED, RESTORED, UNKNOWN }

@Serializable
public data class SyncEvent(
    val eventId: String, val documentType: String, val documentId: String,
    val version: Long, val kind: SyncEventKind,
    val timestamp: HlcTimestamp? = null, val payload: SyncValue? = null,
    val protocolVersion: Int = 1, val profileId: String = "",
)

@Serializable
public data class SyncCursor(val value: String)

@Serializable
public data class PullPage(
    val events: List<SyncEvent>, val nextCursor: SyncCursor?, val hasMore: Boolean,
)

@Serializable
public data class SyncOutboxRecord(
    val scope: SyncScope, val patch: SyncPatch,
    val createdAtEpochMillis: Long, val attempt: Int,
)

@Serializable
public data class SyncShadowRecord(
    val scope: SyncScope, val documentType: String, val documentId: String,
    val confirmedVersion: Long?, val confirmedFields: Map<String, SyncValue>,
    val inFlightPatchId: String?, val inFlightFields: Map<String, SyncValue>? = null,
)

public data class SyncInFlightMarker(val value: String)

@Serializable
public enum class DeadLetterKind {
    RETRY_BUDGET_EXHAUSTED, TERMINAL_OUTBOUND_REJECTION, UNREADABLE_INBOUND,
}

@Serializable
public data class SyncDeadLetterRecord(
    val scope: SyncScope, val operationId: String, val kind: DeadLetterKind,
    val reasonCode: String, val createdAtEpochMillis: Long,
    val documentType: String, val documentId: String, val attempts: Int,
    val payload: SyncValue? = null, val documentVersion: Long? = null,
)

@Serializable
public sealed interface PushOutcome {
    public val patchId: String
    @Serializable public data class Accepted(override val patchId: String, val serverVersion: Long?) : PushOutcome
    @Serializable public data class Conflict(override val patchId: String, val serverVersion: Long?) : PushOutcome
    @Serializable public data class TerminalRejected(override val patchId: String, val reasonCode: String) : PushOutcome
    @Serializable public data class RetryableFailure(override val patchId: String, val reasonCode: String) : PushOutcome
    @Serializable public data class DeliveryUnknown(override val patchId: String, val reasonCode: String) : PushOutcome
}

@Serializable
public data class PushBatchResult(val outcomes: List<PushOutcome>)
\`\`\`

Push results are per patch. Conflict includes optimistic-concurrency/lost-race outcome and is not terminal rejection. DeliveryUnknown means request may have reached server; retry must preserve patchId. Missing, duplicate or unknown patch IDs in a response are protocol failures, never success. Dead-letter kinds remain distinct: retry-budget exhausted outbound is returnable under existing manual flow; terminal outbound rejection and unreadable inbound are not. Conflict must retain version/shadow information needed for reconciliation.

`SyncScopedPatch` pairs each outbound patch with the original outbox scope that produced it. A mixed profile + same-owner account-scope push batch needs that per-patch scope for transport routing; the adapter must keep the authenticated owner from the session and never serialize `scope.ownerId` as server authorization identity.

Push batch scope semantics:
- One active-profile push cycle claims and sends pending profile records together with pending account-scope records of the same `ownerId`; other owners and non-account profiles are excluded. The combined batch is bounded by one limit, with profile records before account-scope records.
- Every claimed record keeps its original `SyncOutboxRecord.scope` through the entire cycle. Settlement, retry attempt updates, dead-letter shelving and claim release apply to that original scope, never to the active profile by substitution.
- Accepted/Conflict outcomes settle the shadow in the record's scope; retryable/ambiguous outcomes preserve patch identity, original scope and attempt budget; terminal rejection and retry-budget exhaustion file dead letters under the record's original scope.
- Partial outcomes in one mixed batch settle independently and never mix shadow, outbox, dead-letter or claim partitions. Stale lease and stale release cannot mutate any involved scope or clear claims owned by a newer incarnation.

Pull events in Sing carry the post-merge document, not patch operations. `SyncEvent.payload` is that value: an object represents the document, while a non-object value (including an explicit null) is preserved so the consumer adapter can classify `Corrupt` without losing the payload for dead-letter storage. `kind` distinguishes lifecycle operations and pass-through unknown kinds; `UNKNOWN` lets an adapter hold the cursor with `Unsupported` rather than drop an event it cannot interpret. `timestamp` is the producer HLC and is nullable for legacy events; `protocolVersion` and `profileId` are wire metadata the engine never interprets. An empty `profileId` on an event has adapter-defined legacy semantics and is not the account scope of `SyncScope`. `eventId` is the stable server event identity and `version` is a consumer-defined sequence/version the adapter may use for snapshot-boundary or dead-letter keys.

`SyncShadowRecord.inFlightFields` is the pending document produced by the queued patch. Persistence adapters store it (Sing's `in_flight_json`) so an Accepted response promotes the exact pending state into confirmed state; `inFlightPatchId` remains the stale-response guard, and `Conflict` clears the marker without promoting the pending fields.

`SyncDeadLetterRecord` carries the document identity and `attempts` so dead-letter categories and retry-budget state round-trip without loss. For `UNREADABLE_INBOUND` the engine also supplies the event `payload` and `documentVersion`; outbound records leave `payload` null because the adapter reads the saved patch from its outbox row before shelving it. `attempts` is positive (the failed-delivery count that reached the shelf; one for the first inbound sighting).

Settlement marker identity:
- The settlement request carries two maps keyed by the same key type, and the keys answer different questions. `expectedInFlightMarkers` is keyed by the claimed patch's stable operation identity (`SyncPatch.patchId` = `PushOutcome.patchId`) and its value is the exact marker that the shadow of that patch must carry; `recordScopes` is keyed by the same operation identity and holds the original scope of that outbox record. A patch id must uniquely identify one outbox record within the mixed batch; ambiguous duplicate patch ids across scopes are invalid.
- The marker value is a named type (`SyncInFlightMarker`) and never a bare string, because the operation identity and the marker are different concepts that answer different questions ("which operation is this?" vs "which marker must the shadow carry?"). The marker is an in-process comparison value: it is not serialized, not persisted and never leaves the engine/adapter boundary.
- The marker of a claimed patch IS that patch's id: the engine builds it as `SyncInFlightMarker(patchId)`. That is Sing's authoritative behavior — the guarded shadow promotion/release compares `in_flight_patch_id = :patchId` for the settled patch, so the marker is the patch id there. The adapter therefore stores the claimed patch id in `SyncShadowRecord.inFlightPatchId`, and the settlement compares exactly those two values. The engine never inspects shadow state to discover the marker, and the engine never accepts a marker from the adapter side of the boundary.
- `SyncInFlightMarker` is public and publicly constructible, so the type itself guarantees nothing about its value: only the engine's construction of the expected marker is `SyncInFlightMarker(patchId)`. A caller that constructs its own marker value therefore obtains no protocol guarantee from the type. The responsibility stays with the adapter: compare the supplied marker against the actual `SyncShadowRecord.inFlightPatchId`, do not substitute a different value, and do not treat an arbitrary marker as trusted.
- Compare-before-settlement identifies the target shadow by `(recordScopes[patchId] scope, documentType, documentId)` of the matching outbox record, then requires both outbox record and shadow to exist and `shadow.inFlightPatchId == expectedInFlightMarkers[patchId].value` exactly. A missing outbox record, missing shadow, missing marker entry, null marker or unequal marker is not a match.
- On mismatch the outcome is skipped without changing shadow, outbox, attempt, retry or dead-letter state; other outcomes in the same batch still settle independently.
- Because the marker is the patch id and the shadow is keyed by document identity, an older response for a superseded patch cannot confirm or clear a newer in-flight patch: the newer patch changed the shadow's marker, so the older response's marker no longer matches.

### 6.1 Push delivery, retry identity and server deduplication obligations

Two different things are easy to conflate, and this subsection keeps them apart:

- the **retry identity** the client owns: `SyncPatch.patchId` is the stable identity of one logical operation, and the engine keeps it across every retry;
- the **end-to-end idempotency** the server owns: whether the business mutation behind that operation was applied exactly once.

The library guarantees the first. It cannot guarantee the second from the client side and makes no such claim. A stable client-side patch id alone does **not** establish exactly-once semantics: it is a precondition for server-side deduplication, not a substitute for it. A server that applies the business mutation and crashes before it records the deduplication state applies the same patch twice on the retry, whatever the client did.

Normative statements:

1. **Patch identity is stable across retries.** A retry of the same logical operation reuses the same `SyncPatch.patchId`. The client never mints a new identity for an operation whose delivery status is unknown, the engine never changes the id of a claimed record, and the settlement keys the operation by that id.
2. **`DeliveryUnknown` means unknown, not rejected.** The delivery and the application status of the patch are unknown. A timeout after the request was sent is not evidence of rejection and is not evidence of success. The engine treats such an outcome as neither, and preserves the identity, the original scope and the retry budget for the next attempt.
3. **What the library provides.** Retry identity and guarded local settlement: an outcome settles only against the exact in-flight marker and the original record scope, and a stale or superseded response can neither confirm nor clear a newer in-flight patch. What the library does not provide is exactly-once delivery, and it claims none.
4. **The server deduplication key.** A compatible server deduplicates by the authenticated server identity (the tenant/owner as the server knows it) plus the patch identity of the request. The key never uses a client-supplied local scope as authorization: `SyncScope.ownerId` and `SyncScope.profileId` are local partition metadata, never authorization identity and never a server-side deduplication identity.
5. **The deduplication result is atomic with the business mutation.** The server persists the deduplication record and the result of the operation in the same atomic commit as the business mutation. A server that applies the mutation and crashes before recording the deduplication state can apply the same patch again on the retry.
6. **A replay returns the original result.** A replay of the same patch identity with the same payload returns the original result and does not reapply the mutation, so the client observes the original outcome for that patch id.
7. **Identity reuse with a different payload is a deterministic protocol error.** The server deterministically rejects a request that reuses a patch identity with a different payload, instead of applying it as a new operation.
8. **Retention covers the retry horizon.** The server retains the deduplication state for at least the maximum supported client retry and recovery horizon, so that a repeated operation within that horizon does not cause a second application of the business mutation. The guarantee ends with the horizon: a request that arrives after the retention period is outside the deduplication guarantee, and the library promises nothing for it. The concrete duration of the retention is the consumer/server's decision, not a value this library defines.
9. **The library adds no server behavior.** There is no server schema, RPC, ingress, wire format, persistence schema, idempotency store or dedupe table in this repository, and this clarification adds no public API, no patch id format and no retry algorithm.

Who owns each obligation, and where it is verified:

| obligation | owner | evidence |
|---|---|---|
| the retry keeps the patch id, the original scope and the budget | library (engine) | `PushPhaseTest.retryableAndUnknownOutcomesPreserveIdentityScopeAndAttemptsAcrossScopes`, `PushPhaseTest.mixedScopeDeliveryUnknownRetainsOriginalScopesForSafeRetry`, `PushPhaseTest.deliveryUnknownFromTransportExceptionPreservesIdAndIsNotSuccessOrRejection` |
| an ambiguous delivery is neither success nor rejection | library (contract) | `PushOutcomeTest.ambiguousDeliveryIsNotSuccessRetryableOrTerminalRejection` |
| the outcome settles only against the exact in-flight marker | library (engine) plus the consumer storage adapter | `PushPhaseTest.settlementMarkerMapIsKeyedByOperationIdentityAndCarriesTheClaimedPatchId`, `PushPhaseTest.staleInFlightResponseCannotConfirmNewerShadow` |
| the server deduplicates by authenticated identity plus patch identity | server | consumer/server integration test, not an engine test |
| the deduplication record commits atomically with the business mutation | server | consumer/server integration test, not an engine test |
| a replay of the same identity and payload returns the original result without reapplying | server | consumer/server integration test, not an engine test |
| a different payload under the same patch identity is rejected deterministically | server | consumer/server integration test, not an engine test |
| the deduplication state is retained for the client retry/recovery horizon | server | consumer/server integration test, not an engine test |

The client library cannot prove the server rows: the engine tests prove the client half only. A consumer that needs the end-to-end exactly-once property verifies the server obligations in the integration test suite of its own repository.

## 7. Pull apply and cursor checkpoint

\`\`\`kotlin
public data class CursorCheckpoint(
    val scope: SyncScope, val cursor: SyncCursor?, val lease: SyncScopeLease,
)

public sealed interface ApplyOutcome {
    public data object Applied : ApplyOutcome
    public data object Skipped : ApplyOutcome
    public data object Superseded : ApplyOutcome
    public data class RetryableFailure(val reasonCode: String) : ApplyOutcome
    public data class Corrupt(val reasonCode: String) : ApplyOutcome
    public data class Unsupported(val reasonCode: String) : ApplyOutcome
    public data object ScopeGone : ApplyOutcome
}
\`\`\`

Rules:
1. Fetch does not mutate app state. Validate and apply events in server order.
2. Commit only after every event covered by proposed cursor is Applied, Skipped or Superseded, and those outcomes have documented idempotency/supersession guarantees.
3. RetryableFailure, Corrupt, Unsupported or ScopeGone holds cursor at last safe checkpoint. Never skip an unsafe event.
4. Apply and cursor commit are separate operations. There is NO page-wide transaction across arbitrary event handlers and cursor persistence.
5. Crash after apply but before commit causes replay; event application must be idempotent or detect prior application.
6. Apply and commit validate the same scope incarnation lease. The consumer `SyncEventApplier` adapter must atomically verify the supplied lease against the active incarnation of the scope in the same transaction or atomic boundary that applies one event, returning `ScopeGone` without changing any state when stale; checking the lease and applying the event as separate unprotected operations is not allowed. There is no page-wide transaction across handlers and cursor persistence. Stale cycles cannot mutate or advance cursor after profile deletion/recreation or account switch.
7. hasMore causes another fetch from the newly committed cursor; never commit a cursor covering an unsafe/unprocessed suffix.
8. Request cursor and page cursor are different things and never share a meaning.
   - The REQUEST cursor (`SyncTransport.pull(cursor, ...)`) is null only when the adapter has no stored cursor for the scope. Null there is the adapter's authoritative initial position and never an error: Sing stores the cursor as an LSN per scope and reads `last_lsn = 0` for a scope that never synced, so the null request cursor is Sing's "from the beginning" position. The engine passes the captured cursor to the transport unchanged.
   - The RESPONSE cursor (`PullPage.nextCursor`) is null only when the page advances nothing. It never means "initial position" and never means "no stored cursor".
   - The engine never derives a cursor from `SyncEvent` content and never mints a cursor value of its own; the consumer transport adapter translates the authoritative server page position into `nextCursor`.

   The complete page/cursor matrix, one normative result per combination:

   | events | hasMore | nextCursor | result |
   |---|---|---|---|
   | empty | false | null | `COMMITTED`, no cursor write, no refetch |
   | empty | false | equal to the requested cursor | `COMMITTED`, no cursor write, no refetch |
   | empty | false | advancing | commit that cursor, `COMMITTED` |
   | empty | true | null | `HELD`, `invalid-page:has-more-without-next-cursor` |
   | empty | true | equal to the requested cursor | `HELD`, `invalid-page:no-cursor-progress` |
   | empty | true | advancing | commit that cursor, fetch the next page |
   | non-empty | either | null | `HELD`, `invalid-page:events-without-next-cursor` |
   | non-empty | either | equal to the requested cursor | `HELD`, `invalid-page:no-cursor-progress` |
   | non-empty | either | advancing | apply the events in order, commit that cursor; fetch again while `hasMore` is true |

   Invalid pages apply no events, commit no cursor, perform no refetch, and never report `COMMITTED`. A repeated cursor is never progress, so `hasMore == true` with a repeated cursor cannot silently re-request the same page. This mirrors Sing's authoritative pagination: the empty terminal page advances the cursor only when the server position is strictly past the requested one, and a page whose position does not advance stops the pull with a stalled outcome instead of asking for the same page again.
9. Reaching the per-cycle page bound while hasMore is still true is a bounded/incomplete pull: it holds the last safely committed cursor with a stable page-limit reason (`page-limit-reached`), never reports `COMMITTED`, and does not fetch again in that cycle. The stored cursor advances only through the safely processed prefix; the unread remainder is fetched by the next cycle.
10. After `cursorStore.commit` throws an ordinary `Exception`, the engine decides lifecycle from `cursorStore.isLeaseCurrent(scope, lease)` using the captured lease only: stale lease returns `SCOPE_GONE`, current lease returns `HELD`. Exception message text is never interpreted for scope liveness; the cursor remains unchanged in either case.
11. Validation ownership is explicit and split; there is no separate validator port, because no concrete consumer needs a separately replaceable validator:

   | owner | validates |
   |---|---|
   | contract | structural values and identifiers: blank/negative invariants, canonical decimal grammar, distinct operation types, duplicate operation ids at the boundary |
   | transport adapter | wire decoding, wire-format correctness, authenticated session binding, translation of the server position into `nextCursor` |
   | engine | page structural invariants, cursor progress and safe progression, page bound, lease liveness of the captured cycle |
   | `SyncEventApplier` | application schema, document supportability, per-document business rules, idempotency of applying one event |

   Corrupt data is reported as `ApplyOutcome.Corrupt` by the applier and as a `HELD` pull by the engine; `Unsupported`, `RetryableFailure` and `ScopeGone` behave the same way. All four hold the cursor at the last safe checkpoint.

12. The pull classifies every event and asks one exhaustive policy table what the cursor does with it and how the event is counted. The table has one row per classification, and the engine's `when` over the classifications is exhaustive, so an outcome without a policy is a compile error and not a silent default.

    | classification | cursor | counted as |
    |---|---|---|
    | applied | advance | applied |
    | superseded | advance | applied |
    | safe skip | advance | dropped |
    | transient failure | hold | dropped |
    | unsupported | hold | not counted |
    | corrupt | hold | not counted |
    | scope gone | hold | not counted |

    The classification carries the reason of the consumer's outcome, so the reason the pull reports is the reason the event produced. `PullResult.applied` counts the events whose change is in the local state (applied and superseded); `PullResult.dropped` counts the events that were not applied (safe skips and transient failures). The event that stopped the pull with an unsupported, corrupt or scope-gone outcome is counted as neither; a transient failure is counted as dropped although it holds the cursor, because the count follows the classification and not the cursor decision.

13. The confirmed shadow state follows the server. After an event was applied or superseded, the pull confirms the confirmed state of that document through the storage port. The confirmation is a separate durable operation, guarded by the captured lease, and it writes the confirmed version and the confirmed fields only:
    - a deleted event and an event without a document confirm nothing, so a deletion never creates a confirmed document shadow;
    - a superseded event confirms too: its state is already in the local state, and the confirmation is exactly what a crash between the apply and the confirmation lost, so the redelivery of such an event completes the confirmation instead of passing the cursor over an unconfirmed shadow;
    - a shadow that already holds a newer confirmed version is not overwritten, so an old pull cannot overwrite a newer confirmed state;
    - the in-flight marker and the in-flight fields of the shadow survive the confirmation unchanged, so a confirmation neither clears nor promotes an unrelated in-flight operation;
    - a confirmation that finds the scope gone ends the pull as `SCOPE_GONE` without a commit.

    A safe skip confirms nothing: the consumer deliberately did not apply the event, so there is no local state of that event to confirm.

    The confirmed state of an inbound document is written by this operation only. The applier writes the application state and does not write the confirmed state, so there is one source of truth.

14. **Cursor commit granularity.** The pull commits the cursor of a page under the captured lease once every event of that page has a safe outcome, and the cycle continues with the next page. An unsafe event holds the cursor at the boundary of the last committed page: the safe events of the page that held were applied but not committed, and they replay idempotently on the next cycle. The cursor of a page therefore never advances beyond an event that was not safely applied or deliberately safe-skipped.

    The source application carries one position per response and commits it once at the end of the cycle, at the position of the last event it applied. The two differ in the replay cost and in nothing else:

    | situation | this library | the source application |
    |---|---|---|
    | crash between the apply and the commit | the pages already committed stay committed, and only the events of the page in flight replay | nothing of the cycle is committed, and every event of the cycle replays |
    | an unsafe event in the middle of a page | the cursor holds at the boundary of the page, so the safe events before the unsafe event replay | the cursor holds immediately before the unsafe event, so the safe events before it do not replay |

    Both hold the cursor before the unsafe event, both keep the apply and the commit separate, and both replay idempotently after a crash. This library cannot hold the cursor immediately before the unsafe event without a position per event in the contract, and the contract forbids that: the cursor is opaque, the engine never derives a cursor from the content of an event, and the position of an event belongs to the wire protocol of the consumer. The page is the granularity of the safe prefix here, and the decision is recorded in the architecture documentation with its consequences.

`PullResult` status semantics: `COMMITTED` means all processed events were safe and the cycle completed (an empty terminal page may complete without a cursor write); `HELD` covers invalid pages/cursor progress, unsafe event outcomes, page-limit exhaustion and commit failure with a current lease; `FAILED` is reserved for fetch failure before any commit; `SCOPE_GONE` covers missing/stale lease or applier `ScopeGone`, with no allowed mutation or commit.

## 8. Required ports

\`\`\`kotlin
public interface SyncScopeProvider {
    public suspend fun currentScope(): SyncScope?
}

public interface SyncTransport {
    public suspend fun push(scope: SyncScope, patches: List<SyncScopedPatch>, lease: SyncScopeLease): PushBatchResult
    public suspend fun pull(cursor: SyncCursor?, limit: Int, lease: SyncScopeLease): PullPage
}

public interface SyncStorage {
    public suspend fun enqueueWithShadow(outbox: SyncOutboxRecord, shadow: SyncShadowRecord)
    public suspend fun claimOutbox(
        scope: SyncScope,
        limit: Int,
        nowEpochMillis: Long,
        includeSameOwnerAccountScope: Boolean,
        lease: SyncScopeLease,
    ): List<SyncOutboxRecord>
    public suspend fun settlePushOutcomes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        expectedInFlightMarkers: Map<String, SyncInFlightMarker>,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    )
    public suspend fun releaseClaims(
        scope: SyncScope,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    )
    public suspend fun loadShadow(scope: SyncScope, documentType: String, documentId: String): SyncShadowRecord?
    public suspend fun confirmPulledDocument(
        scope: SyncScope,
        confirmation: SyncShadowConfirmation,
        lease: SyncScopeLease,
    ): SyncShadowConfirmationOutcome
    public suspend fun shelve(
        scope: SyncScope,
        record: SyncDeadLetterRecord,
        lease: SyncScopeLease,
    ): Boolean
}

public interface SyncCursorStore {
    public suspend fun capture(scope: SyncScope): CursorCheckpoint?
    public suspend fun commit(checkpoint: CursorCheckpoint, nextCursor: SyncCursor)
}

public interface SyncEventApplier {
    public suspend fun apply(scope: SyncScope, lease: SyncScopeLease, event: SyncEvent): ApplyOutcome
}

public interface SyncDiagnostics {
    public fun record(event: SyncDiagnosticEvent)
}

public data class SyncInFlightMarker(val value: String)

public data class SyncShadowConfirmation(
    val documentType: String,
    val documentId: String,
    val confirmedVersion: Long,
    val confirmedFields: Map<String, SyncValue>,
)

public sealed interface SyncShadowConfirmationOutcome {
    public data object Confirmed : SyncShadowConfirmationOutcome
    public data object Superseded : SyncShadowConfirmationOutcome
    public data object ScopeGone : SyncShadowConfirmationOutcome
}
\`\`\`

The exact diagnostics declarations are:

\`\`\`kotlin
public data class SyncDiagnosticEvent(
    val cycleId: String?,
    val operationId: String?,
    val stage: SyncDiagnosticStage,
    val outcome: SyncDiagnosticOutcome,
    val durationNanos: Long? = null,
    val reasonCode: String? = null,
) {
    init {
        require(cycleId == null || cycleId.isNotBlank()) {
            "cycleId must be null or non-blank"
        }
        require(operationId == null || operationId.isNotBlank()) {
            "operationId must be null or non-blank"
        }
        require(durationNanos == null || durationNanos >= 0) {
            "durationNanos must be null or non-negative"
        }
        require(reasonCode == null || reasonCode.isNotBlank()) {
            "reasonCode must be null or non-blank"
        }
    }
}

public enum class SyncDiagnosticStage {
    CYCLE,
    COORDINATION,
    ENQUEUE,
    CLAIM,
    PUSH,
    SETTLE,
    PULL,
    APPLY,
    COMMIT,
    SCOPE,
    HLC,
}

public enum class SyncDiagnosticOutcome {
    STARTED,
    SUCCEEDED,
    FAILED,
    RETRYING,
    CANCELLED,
    HELD,
    SKIPPED,
    SUPERSEDED,
    UNKNOWN,
}
\`\`\`

`SyncDiagnosticEvent` is an in-process, payload-free, non-serializable DTO. `cycleId` and `operationId` are optional opaque correlation ids traceable only within the in-process runtime; they must never encode or contain owner/profile ids, credentials, document ids, raw document payloads or personal data. `stage` and `outcome` use exactly the enums above; `durationNanos` is optional non-negative elapsed duration from a monotonic clock; `reasonCode` is optional stable non-blank diagnostic code. Never include credentials, raw document payloads or personal data.

`SyncDiagnostics.record` is observational and must not block on I/O or recursively trigger sync work. An ordinary `Exception` thrown by a diagnostics observer is isolated: it must not change push, pull or cycle results, trigger recursive reporting, or mask transport, storage, settlement or cancellation failures. Fatal `Error`s (for example `AssertionError`) are not suppressed and propagate. This is the same rule the deterministic-time/diagnostics work (#11) uses for its stage-owned observers, and it is stated here so the contract is complete on its own: the engine calls the observer, catches `Exception` around the call and continues with the result it had already computed. Diagnostics therefore cannot decide the outcome of a cycle, only describe it.

Port ownership:
- ScopeProvider: app resolves eligible local scope; null means none. Engine has no account-selection policy.
- Transport: app adapter uses authenticated session; no local owner ID authorization input; every push/pull request carries the captured scope incarnation lease and the adapter binds it to the matching authenticated session, rejecting stale leases; push receives the active push-cycle `scope` plus each patch's original record scope for routing (profile/account), and the adapter never serializes local owner/profile IDs as server authorization identity; per-patch outcomes and opaque cursor.
- Storage: persistence adapter owns scoped outbox/shadow/dead-letter and atomically verifies the supplied incarnation lease in the same mutation boundary for claim, settlement, claim release, dead-letter shelving and the confirmation of a pulled document. With `includeSameOwnerAccountScope`, `claimOutbox` returns active-profile then same-owner account-scope records under one limit while excluding other owners and non-account profiles; stale lease returns an empty list and claims nothing. Settlement consumes `expectedInFlightMarkers` (operation identity to the exact marker the shadow must carry) and `recordScopes` (operation identity to the original record scope), and release consumes `recordScopes`; each mutation targets its original partition; missing or non-admitted scope mappings are rejected before mutation, and stale lease is a no-op. `shelve` stores `record` under `record.scope` after validating the active cycle scope; stale shelving returns false without mutation. Release affects only claims acquired under that cycle lease so stale release cannot clear a new incarnation. `confirmPulledDocument` writes the confirmed version and the confirmed fields of the pulled document, inserts a missing shadow, preserves the in-flight marker and the in-flight fields, refuses to overwrite a newer confirmed version (`Superseded`) and writes nothing when the lease is stale (`ScopeGone`). The adapter maps the document type to the scope its shadow lives in; that mapping belongs to the adapter and not to the engine.
- CursorStore: persistence adapter captures cursor + incarnation lease and conditionally commits against the same live lease; that lease must remain live for the active profile and same-owner account scope included in a push cycle and become stale on deletion/recreation of either or account switch.
- EventApplier: app delegates one event to existing per-document handlers and atomically verifies the supplied lease against the active scope incarnation in the same transaction or atomic boundary as the event mutation; a stale lease returns `ScopeGone` without mutating state. It owns interpretation of event `kind`, `protocolVersion`, `profileId` and `payload`, returning `Unsupported` for newer protocol/unknown kinds, `Skipped` for an event outside the pulling profile's legacy rule, and `Corrupt` for an unreadable payload. It returns `Superseded` when the state of the event is already represented in the local state, which includes the redelivery of an event that was already applied: the local version is then at least the version of the event, equal versions included. `Skipped` and `Superseded` are different facts: a skipped event was deliberately not applied, a superseded event is already applied. There is no page-wide transaction.
- HlcStore: persistence adapter durably loads/saves HLC; updates must not lose logical increments.
- WallClock/MonotonicClock: consumer/platform provides distinct time sources.
- Diagnostics: app receives typed non-sensitive stage/outcome events.

## 9. Transaction and concurrency guarantees

- enqueueWithShadow is ONE atomic storage operation and joins the consumer's existing UnitOfWork. Local entity mutation + outbox row + shadow marker commit or roll back together.
- Sing core-database remains owner of same Room database/schema. No second DB or migration merely for extraction.
- Push settlement compares the exact expected in-flight marker from `expectedInFlightMarkers[patchId].value` before changing confirmed shadow, using the original scope from `recordScopes[patchId]` and the matching outbox record's document identity. The outbox record, shadow and expected marker must exist and match exactly; missing/mismatched state skips that outcome without mutating shadow, outbox, attempt, retry or dead-letter state. An Accepted outcome promotes the record's in-flight fields (when supplied) into confirmed fields, while Conflict clears the marker without promoting them. An older response cannot confirm or clear a newer in-flight patch.
- Preserve current guarded settlement behavior. Do not claim stronger crash atomicity: Sing currently performs guarded DAO settlement operations separately. Making settlement atomic is a separate hardening change.
- Claim release on cancellation/failure must not lose outbox operation or stable patch ID. A release carrying a stale lease must be a no-op and must not release claims belonging to a recreated scope or newer incarnation; genuine storage failures still propagate.
- One push cycle may batch active-profile and same-owner account-scope records in one request; records of other owners and non-account profiles are excluded and each record's original scope survives claim, settlement, retry, dead-letter and release.
- A push request carries the active push-cycle scope plus each patch with its originating `SyncScope`; the transport adapter routes that scope and request context without substituting the active profile for the record and without treating a local owner id as server authorization.
- Mixed-scope partial outcomes mutate only their record's shadow/outbox/dead-letter partition; accepted account-scope patches update the account-scope shadow, and dead letters are filed under the original record scope.
- Single active cycle per scope/coordinator; concurrent triggers coalesce and never start overlapping mutation cycles.
- Every push outcome settles independently; partial success is valid.
- Do NOT add blanket stop-on-first-retry. Sing currently continues later independent batches after retryable outcomes. Stop only when explicit dependency/order says later work depends on failed work. V1 adds no generic dependency graph.
- RetryableFailure and DeliveryUnknown preserve operation identity and retry budget.
- Coalesce only pending work for same scope + document identity while preserving shadow diff and in-flight guard.
- Scope deletion/switch is a barrier against old-scope apply, settlement and cursor commit.
- Each mutation cycle is bound to one captured scope incarnation lease; transport requests carry it to bind the authenticated session, every outbox claim/release, dead-letter shelve and push settlement validates it atomically in storage for the active profile and included same-owner account scope, pull event application validates it atomically in the consumer event-applier boundary per event (no page-wide transaction), and pull fetch/commit reject stale leases so old work cannot mutate a recreated scope.
- A push claim/release is bound to its cycle lease and original record scopes; stale release cannot clear claims of a new incarnation, and retry updates preserve the record's original scope.

## 10. Sing source mapping: reuse, adapt, keep

| Sing source (audited SHA above) | Extract/adapt to contract or engine | Remains in Sing |
|---|---|---|
| [SyncContract.kt](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncContract.kt) | Generic descriptor/value shape only | DocType, feature registry, capabilities, allowlists, app serialization |
| [SyncPatchBuilder.kt](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncPatchBuilder.kt) | Generic patch/diff/shadow semantics | App field mapping and merge policy |
| [SyncStateRepository.kt](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncStateRepository.kt) | Scope/cursor port semantics | Account/profile resolution, empty-profile semantics, DB entities/DAOs |
| [HlcFactory.kt](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/HlcFactory.kt) | HLC algorithm and persistence/clock ports | Device identity source/registration and platform adapter |
| [OutboxService.kt](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/OutboxService.kt) | Generic enqueue/coalescing | Room DAO, UnitOfWork wiring, app mapping |
| [PushPhase.kt](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PushPhase.kt) | Batching, per-patch outcomes, retry, guarded settlement | Supabase RPC/wire mapping and persistence |
| [PullPhase.kt](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt) | Fetch/validate/apply/commit ordering | Sing handlers, app merge semantics, Room writes |
| [SyncCoordinator.kt](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncCoordinator.kt) | Single-flight coordination/trigger coalescing | App lifecycle triggers, scheduler, account selection |
| [SyncEngine.kt](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncEngine.kt) | Transport-independent cycle orchestration | App composition and app-specific policy |
| [SyncDocumentWriter.kt](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncDocumentWriter.kt) | Called through SyncEventApplier only | Writer, feature repositories/models |
| [SyncApiClient and SyncProtocol](https://github.com/gazon1/sing/tree/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync) | Narrow SyncTransport port and codec mapping | Supabase client/RPC/auth, connection probe, snapshots, remote config |
| [Room sync entities/DAOs](https://github.com/gazon1/sing/tree/1a8914b5bdeb5adb428a70e70c1113abdea68743/core-database/src/commonMain/kotlin) | Implement SyncStorage, SyncCursorStore, HlcStore | Existing schema, migrations, transactions, liveness guards |

Also keep in Sing: SyncRunner auth/session/settings, SyncRepositoryImpl and SyncDiModule composition, SyncBootstrapper, seed contributors/AppSeedComposition, device registration, auto-sync settings, UI and scheduling. Do not move these wholesale.

## 11. Required tests

Contract commonTest:
- recursive values round-trip; explicit null differs from absent;
- decimal precision preserved; exact canonical decimal grammar accepted/rejected;
- SET/UNSET/APPEND/REMOVE remain distinct;
- invalid identifiers and duplicate IDs rejected;
- event kind names are stable and event metadata plus non-object payloads round-trip;
- shadow in-flight fields and enriched dead-letter records round-trip;
- repeated representations of the same lease incarnation compare equal by value; different incarnations compare unequal;
- diagnostic event validates correlation ids, duration and reason code;
- the settlement marker type rejects a blank marker and stays distinct from the operation identity it guards.

Engine commonTest, deterministic fakes/clocks and no sleeps:
- stale in-flight response cannot confirm newer shadow, while an Accepted response promotes the pending fields; missing shadow/outbox, null/mismatched marker and mixed-scope stale responses skip without altering retry or neighbor state;
- event kind/protocol/profile/payload reach the applier unchanged;
- the transport receives each patch with its originating scope;
- unreadable inbound dead-letter carries document identity, attempt count, payload and version;
- the settlement marker map is keyed by the operation identity and always carries the claimed patch id as the expected marker; an accepted outcome settles a shadow that carries that patch id, while a shadow carrying a newer patch id, or a missing marker entry, skips the outcome without mutating state;
- same document ID in different scopes remains isolated;
- profile and same-owner account-scope records travel in one push batch, while other owners and non-account profiles are excluded;
- account-scope accepted settlement updates account-scope shadow; terminal/retry-exhausted account records dead-letter under original scope; mixed partial results preserve identity, scope and attempts;
- partial push results settle independently;
- DeliveryUnknown/retry preserve patch ID and retry budget;
- three dead-letter categories remain distinct;
- cancellation releases claims without losing work;
- unsafe pull outcome holds cursor; safe outcomes permit commit;
- every classification of a pulled event has exactly one cursor decision and one summary tally, the policy table is exhaustive over the classifications, and the reason of the consumer survives the classification;
- the pull counts applied, superseded, skipped and transiently failed events as the policy table says, and the first unsafe event bounds the applicable prefix of the page: no event behind it is applied;
- the fetch, the validation of a page and the pagination arithmetic answer on their own: a failed fetch is not a protocol violation, a cancellation propagates, and a page whose cursor does not advance is never asked for again;
- an applied inbound document confirms the confirmed shadow state of the server, a deleted event and an event without a document confirm nothing, an old pull does not overwrite a newer confirmed version, the in-flight marker and the in-flight fields survive the confirmation unchanged, a stale lease ends the pull without a write, and the production composition cannot omit the confirmation;
- a superseded event confirms the confirmed shadow state as well, so a crash between the apply and the confirmation is recovered by the redelivery of the event, and a safe skip still confirms nothing;
- invalid pull page/cursor matrix returns HELD with stable reason without apply/commit/refetch; empty terminal page without progress completes without cursor write; empty page with advancing cursor commits; maxPages with hasMore holds committed prefix;
- a scope with no stored cursor pulls with a null request cursor (the adapter's initial position) and is not an error;
- commit failure after lease change returns SCOPE_GONE, ordinary failure with current lease returns HELD regardless of exception text, cursor unchanged;
- crash after apply before commit replays idempotently;
- old lease after scope deletion/recreation prevents apply/commit;
- diagnostics observer ordinary Exception is isolated and fatal Error propagates;
- wall-clock jumps do not affect monotonic timeout; persisted timestamps use wall clock;
- single-flight triggers coalesce and cycles never overlap.

Sing retains real Room/SQL transaction tests, PostgreSQL/Supabase integration, profile lifecycle tests, and JSON/Protobuf scenario parity. Do not replace these with fakes or weaken assertions.

## 12. Explicit exclusions

No app document types, allowlists, merge policies, account/profile policy, auth, Supabase RPC, scheduler, backup format, generic dependency DAG, page-wide transaction, database/schema migration, profile snapshot/connection probe/remote config/device registry ports, or mandatory seed-source port. Seed planning remains app-owned unless a real second consumer proves generic engine seed orchestration is needed.

JSON and Protobuf are codec/transport adapter concerns, not public contract types. Both must pass equivalent behavioral scenarios.

## 13. Specification completion gate

Reviewers verify: every public declaration matches this document; dependency graph is exactly section 1; forbidden types do not leak; transaction/lifecycle semantics are represented; source mapping guides mechanical extraction; no stronger atomicity is claimed. This specification was produced as a spec-only issue; the implementation foundation lives in `:sync-contract` and `:sync-engine`.
