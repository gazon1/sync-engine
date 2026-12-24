# Sync contract specification

**Status:** proposed for implementation  
**Parent:** [sync-engine#3](https://github.com/gazon1/sync-engine/issues/3)  
**Extraction source:** [gazon1/sing](https://github.com/gazon1/sing) at audited commit [`1a8914b5bdeb5adb428a70e70c1113abdea68743`](https://github.com/gazon1/sing/commit/1a8914b5bdeb5adb428a70e70c1113abdea68743)  
**Decision baseline:** [Sing ADR #3747](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/docs/decisions/2026-12-18-the-sync-core-is-two-modules.md) and [module-boundary inventory](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/docs/architecture/sync-module-boundary.md).

This document is the normative design input for implementing `:sync-contract`. It deliberately specifies types, method signatures, ownership and behavioral guarantees; it does not implement the engine or move application code.

## 1. Goals and non-goals

The contract is the vocabulary and the side-effect boundary shared by a reusable synchronization engine and its host application.

It MUST:
- be independent of SingularityApp and any other consumer's models;
- express generic documents, scopes, patches, remote events, cursors and delivery outcomes;
- make persistence, transport, event application, identity/liveness and time explicit ports;
- preserve the existing Sing behavior and its safety constraints;
- be usable from Android and JVM without Android, Room, Compose, Koin or vendor SDKs.

It MUST NOT:
- own document-type registries, field allowlists, feature mapping, merge policy specific to a product, authentication or account/profile selection;
- depend on Room, Android, Compose, Koin, Supabase, `AuthRepository`, Sing models, `AppError`, logging frameworks or `kotlinx.serialization.json.JsonElement`;
- expose JSON or Protobuf wire DTOs as the engine's public model;
- claim that an entire pull page is one database transaction;
- introduce a generic plugin system, DI container, second database or a third production core module.

## 2. Module and dependency boundary

```text
Sing application (:shared)
  ├── app models, document registry, handlers, auth/profile policy, settings, DI
  ├── transport adapter (Supabase RPC + JSON/Protobuf codecs)
  └── depends on :sync-engine
             |
             v
        :sync-engine  ───────>  :sync-contract
             ^                       ^
             |                       |
:core-database implements ports      |
against the existing AppDatabase ────┘
```

| Component | May depend on | Owns |
|---|---|---|
| `:sync-contract` | Kotlin standard library; `kotlinx.serialization` annotations/runtime only if needed for stable value serialization | Public value types and port interfaces |
| `:sync-engine` | `:sync-contract`, kotlinx.coroutines | Generic orchestration and algorithms |
| Sing `:core-database` | `:sync-contract`, existing Room/database stack | Existing Room entities/DAOs and implementations of storage/cursor/HLC ports |
| Sing `:shared` | `:sync-engine`, `:sync-contract`, app dependencies | Composition, transport, auth, scope resolution, document mapping and event handlers |

The only new **production** core modules are `:sync-contract` and `:sync-engine`. A test-support project, if retained, is not a production module and MUST NOT become a runtime dependency of either core module. There is no `:sync-room` or `:sync-supabase` module.

The current Gradle setup already has `:sync-engine` depending on `:sync-contract` and coroutines. `:sync-contract` currently has no declared serialization dependency; add only what the selected implementation actually uses. Do not add coroutines, Room or platform dependencies to the contract.

## 3. Normative model

The signatures below are the target API shape. Naming can be adjusted for Kotlin conventions during implementation, but not the semantics, ownership or invariants. All port operations that may perform I/O are `suspend`. The contract does not expose `Flow`.

### 3.1 Scope and identity

```kotlin
@Serializable
public data class SyncScope(
    public val ownerId: String,
    public val profileId: String,
)

@Serializable
public data class SyncIdentity(
    public val documentType: String,
    public val documentId: String,
)

@Serializable
public data class SyncScopeLease(
    public val incarnation: String,
)
```

- `SyncScope` is a **local persistence partition key**. `ownerId` and `profileId` are not authorization credentials.
- The engine MUST NOT pass `ownerId` as a server identity argument. Server identity MUST be derived by the transport adapter from its authenticated session.
- The meaning of an empty `profileId` (currently Sing's account-scope behavior) belongs exclusively to the Sing scope/storage adapter. The reusable engine treats it as an opaque scope value.
- `SyncScopeLease` identifies the currently live incarnation of that scope. The engine treats it as opaque and never interprets its contents. The adapter obtains it from the existing profile-liveness/incarnation mechanism.
- Every write or cursor commit that can outlive a profile switch/deletion MUST be conditional on the same scope lease still being current.

### 3.2 Generic values and documents

```kotlin
@Serializable
public sealed interface SyncValue {
    @Serializable public data object Null : SyncValue
    @Serializable public data class Text(public val value: String) : SyncValue
    @Serializable public data class BooleanValue(public val value: Boolean) : SyncValue
    /** Canonical decimal representation; never round through Double. */
    @Serializable public data class NumberValue(public val decimal: String) : SyncValue
    @Serializable public data class ArrayValue(public val values: List<SyncValue>) : SyncValue
    @Serializable public data class ObjectValue(public val fields: Map<String, SyncValue>) : SyncValue
}

@Serializable
public data class SyncDocument(
    public val identity: SyncIdentity,
    public val fields: Map<String, SyncValue>,
)

@Serializable
public data class DocumentDescriptor(
    public val documentType: String,
    public val knownFields: Set<String>,
    public val writableFields: Set<String>,
)
```

Value rules:
- The algebra is recursive and lossless for JSON-compatible values.
- A missing field is an absent map key. Explicit JSON null is `SyncValue.Null`; these MUST NOT be conflated.
- Number values are carried as canonical/raw decimal strings. Implementations MUST NOT parse them through binary floating point or silently change precision/scale.
- Object keys are strings; array order is significant.
- The contract does not decide which fields a consumer may write. The consumer supplies descriptors and validates them at its application boundary.
- `documentType` is a stable opaque key, not a Kotlin class name or enum owned by the engine.
- No `JsonElement`, kotlinx JSON tree, Protobuf message or app serialization descriptor appears in the public API.

### 3.3 HLC and time

```kotlin
@Serializable
public data class HlcTimestamp(
    public val physicalMillis: Long,
    public val logicalCounter: Long,
    public val nodeId: String,
) : Comparable<HlcTimestamp>

public interface HlcStore {
    public suspend fun read(): HlcTimestamp?
    public suspend fun write(timestamp: HlcTimestamp)
}

public interface SyncDeviceIdProvider {
    public suspend fun getOrCreateStableId(): String
}

public interface SyncTimeSource {
    public fun wallTimeMillis(): Long
    public fun markMonotonic(): SyncMonotonicMark
    public fun elapsedSince(mark: SyncMonotonicMark): Duration
}

public interface SyncMonotonicMark
```

- HLC ordering is lexicographic by physical time, logical counter and stable node ID, with a deterministic total ordering.
- The stable node/device ID is supplied by the consumer; the engine must not invent an identity from an auth token or profile ID.
- HLC state is installation/device-wide in the current Sing implementation, not scoped to a profile. Persist it before an outbound patch relying on the new timestamp can be considered safely queued. Batch minting may persist the maximum timestamp once, before enqueueing the batch.
- Wall time is used for HLC physical time and persisted timestamps/retry deadlines. Monotonic time is used only for elapsed durations and in-process deadlines. Never persist a monotonic mark or compare it across process restarts.
- Sing's current `OutboxService.monoNow` is actually epoch wall time. Extraction must correct the misleading abstraction/name without changing persisted timestamp semantics.
- The exact Kotlin implementation may use `kotlin.time.Clock` and `TimeSource.Monotonic` internally; do not introduce kotlinx-datetime solely for this contract.

### 3.4 Patch operations and outbound records

```kotlin
@Serializable
public sealed interface SyncFieldOperation {
    @Serializable public data class Set(public val value: SyncValue) : SyncFieldOperation
    @Serializable public data object Unset : SyncFieldOperation
    @Serializable public data class Append(public val value: SyncValue) : SyncFieldOperation
    @Serializable public data class Remove(public val value: SyncValue) : SyncFieldOperation
}

@Serializable
public data class SyncPatch(
    public val patchId: String,
    public val identity: SyncIdentity,
    public val baseVersion: String?,
    public val hlc: HlcTimestamp,
    public val operations: Map<String, SyncFieldOperation>,
)

@Serializable
public data class OutboxRecord(
    public val scope: SyncScope,
    public val patch: SyncPatch,
    public val attempt: Int,
    public val nextAttemptAtMillis: Long?,
    public val claimId: String?,
)

@Serializable
public data class ShadowRecord(
    public val scope: SyncScope,
    public val identity: SyncIdentity,
    public val confirmed: SyncDocument?,
    public val confirmedVersion: String?,
    public val inFlightPatchId: String?,
    public val inFlight: SyncDocument?,
)

@Serializable
public enum class DeadLetterKind {
    RETRY_BUDGET_EXHAUSTED,
    TERMINAL_OUTBOUND_REJECTION,
    UNREADABLE_INBOUND,
}

@Serializable
public data class DeadLetterRecord(
    public val scope: SyncScope,
    public val identity: SyncIdentity?,
    public val patchId: String?,
    public val kind: DeadLetterKind,
    public val reasonCode: String,
    public val createdAtMillis: Long,
    public val returnable: Boolean,
)
```

- Patch IDs are stable operation identities. A retry MUST reuse the same patch ID; creating a new ID turns a retry into a different operation.
- Diff generation is against the **confirmed** shadow, not a pending in-flight document.
- At most one in-flight marker for a given scope/document may be considered current. The marker carries the patch ID that created it.
- A response for patch P MUST NOT confirm or clear a shadow marker belonging to a newer patch Q.
- Dead-letter categories are semantically distinct: retry-budget exhaustion is returnable; terminal outbound rejection and unreadable inbound data are not. Do not collapse them into one generic permanent-failure state.

### 3.5 Remote events and pull pages

```kotlin
@Serializable
public data class SyncEvent(
    public val eventId: String,
    public val identity: SyncIdentity,
    public val serverVersion: String?,
    public val hlc: HlcTimestamp?,
    public val operations: Map<String, SyncFieldOperation>,
    public val deleted: Boolean,
)

@Serializable
public data class SyncCursor(public val value: String)

@Serializable
public data class SyncPullPage(
    public val events: List<SyncEvent>,
    public val nextCursor: SyncCursor,
    public val hasMore: Boolean,
)

@Serializable
public data class SyncCursorCheckpoint(
    public val scope: SyncScope,
    public val cursor: SyncCursor,
    public val lease: SyncScopeLease,
)
```

- Cursor values are opaque. The engine must not assume they are numeric LSNs even if Sing maps them to LSN.
- A page may contain events that the consumer safely skips because they are irrelevant/already superseded. The applier must make that decision explicit.
- Pull processing is ordered: fetch → validate → apply safe events → commit cursor. The cursor MUST NOT advance past an event whose application is retryable, corrupt, unsupported or otherwise unsafe.
- There is no page-wide transaction spanning all application handlers and the cursor. A crash after applying an event but before committing the cursor causes replay; event application MUST therefore be idempotent (or otherwise detect the duplicate) and protected by the same scope incarnation.
- A scope deletion/profile switch during processing invalidates the lease. Subsequent event writes and cursor commit MUST be rejected by the adapter.
- A page's `nextCursor` can move across server rows that are filtered before delivery. This is safe only when the transport guarantees the filtered rows are not required by the consumer.

### 3.6 Typed outcomes

```kotlin
@Serializable
public sealed interface PushOutcome {
    @Serializable public data object Accepted : PushOutcome
    @Serializable public data class Conflict(public val serverVersion: String?) : PushOutcome
    @Serializable public data class TerminalRejected(public val reasonCode: String) : PushOutcome
    @Serializable public data class RetryableFailure(public val reasonCode: String?) : PushOutcome
    @Serializable public data class DeliveryUnknown(public val reasonCode: String?) : PushOutcome
}

@Serializable
public data class PatchOutcome(
    public val patchId: String,
    public val outcome: PushOutcome,
)

@Serializable
public data class SyncPushResult(
    public val outcomes: List<PatchOutcome>,
)

@Serializable
public sealed interface EventApplyResult {
    @Serializable public data object Applied : EventApplyResult
    @Serializable public data object Skipped : EventApplyResult
    @Serializable public data object Superseded : EventApplyResult
    @Serializable public data class RetryableFailure(public val reasonCode: String?) : EventApplyResult
    @Serializable public data class Corrupt(public val reasonCode: String) : EventApplyResult
    @Serializable public data class Unsupported(public val reasonCode: String) : EventApplyResult
    @Serializable public data object ScopeGone : EventApplyResult
}
```

- `Conflict` includes optimistic-concurrency/lost-race outcomes and is not equivalent to transport failure. The application/engine policy decides whether to rebuild against a refreshed base.
- `DeliveryUnknown` means the request may have reached the server but the client cannot prove the result. It MUST NOT be treated as accepted or as definitely rejected. Recovery must retain operation identity and follow the documented idempotency/reconciliation policy.
- A batch result is per patch. Partial success is first-class.
- Every submitted patch must have exactly one recognized outcome. Missing, duplicate or unknown patch IDs and malformed/unknown outcome values are protocol errors, never implicit success.
- Retryable failures do not imply a blanket stop of all later batches. Preserve current Sing behavior unless an explicit dependency/order relation is introduced and validated. Stop-on-retry is allowed only for operations known to depend on the failed operation.
- `Skipped` and `Superseded` are safe cursor outcomes only when the applier can guarantee no required state was lost. All unsafe outcomes hold the cursor.

## 4. Port interfaces

The following is the minimal v1 port surface. App-only operations are intentionally excluded; add them later only when an actual engine consumer requires them.

```kotlin
@Serializable
public data class SyncScopeSnapshot(
    public val scope: SyncScope,
    public val lease: SyncScopeLease,
)

public interface SyncScopeProvider {
    public suspend fun currentScope(): SyncScopeSnapshot?
}

public interface SyncTransport {
    public suspend fun push(scope: SyncScope, patches: List<SyncPatch>): SyncPushResult
    public suspend fun pull(scope: SyncScope, cursor: SyncCursor, limit: Int): SyncPullPage
}

public interface SyncStorage {
    public suspend fun enqueueWithShadow(
        outbox: OutboxRecord,
        shadow: ShadowRecord,
        lease: SyncScopeLease,
    )
    public suspend fun claimOutbox(
        scope: SyncScope,
        lease: SyncScopeLease,
        claimId: String,
        limit: Int,
    ): List<OutboxRecord>
    public suspend fun settlePatch(
        scope: SyncScope,
        lease: SyncScopeLease,
        patchId: String,
        outcome: PushOutcome,
    ): PatchSettlement
    public suspend fun releaseClaim(scope: SyncScope, lease: SyncScopeLease, claimId: String)
    public suspend fun loadShadow(scope: SyncScope, identity: SyncIdentity): ShadowRecord?
    public suspend fun loadConfirmedShadows(
        scope: SyncScope,
        identities: List<SyncIdentity>,
    ): List<ShadowRecord>
    public suspend fun shelve(
        record: OutboxRecord,
        lease: SyncScopeLease,
        kind: DeadLetterKind,
        reasonCode: String,
        returnable: Boolean,
    )
}

@Serializable
public enum class PatchSettlement {
    APPLIED_TO_CURRENT_PATCH,
    STALE_PATCH_IGNORED,
    RECORD_NOT_FOUND,
    SCOPE_GONE,
}

public interface SyncCursorStore {
    public suspend fun capture(scope: SyncScope): SyncCursorCheckpoint
    public suspend fun commit(checkpoint: SyncCursorCheckpoint, cursor: SyncCursor): Boolean
}

public interface SyncEventApplier {
    public suspend fun apply(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
    ): EventApplyResult
}

public interface HlcStore {
    public suspend fun read(): HlcTimestamp?
    public suspend fun write(timestamp: HlcTimestamp)
}

public interface SyncDiagnostics {
    public fun record(event: SyncDiagnostic)
}

@Serializable
public data class SyncDiagnostic(
    public val name: String,
    public val scope: SyncScope?,
    public val operationId: String?,
    public val stage: String?,
    public val reasonCode: String?,
    public val attributes: Map<String, String> = emptyMap(),
)
```

Port ownership and guarantees:

| Port | Owner / implementation | Required semantics |
|---|---|---|
| `SyncScopeProvider` | Sing app/auth-profile adapter | Returns the currently eligible local scope; never returns credentials. Account-scope interpretation stays here. |
| `SyncTransport` | Sing Supabase adapter, later any other transport | Authenticates using its own session; no caller-supplied owner identity. Preserves patch IDs and returns one typed outcome per submitted patch. |
| `SyncStorage` | Sing `:core-database` adapter over existing Room tables | `enqueueWithShadow` is one atomic operation and MUST join the caller's existing UnitOfWork/DB transaction. Claim and settlement are scope- and patch-identity-guarded. |
| `SyncCursorStore` | Sing `:core-database` adapter | Captures cursor + current incarnation lease; commit is conditional on that same incarnation still being live. |
| `SyncEventApplier` | Sing app's per-document handler registry | Applies one generic event to app models/repositories and returns an explicit typed result. Handlers remain in Sing. |
| `HlcStore` | Sing device-level durable store adapter (currently DataStore) | Reads/writes the installation-wide HLC; writes must never move persisted HLC backwards. |
| `SyncDeviceIdProvider` | Sing device metadata adapter | Supplies one stable node ID for this installation; not derived from credentials. |
| `SyncTimeSource` | Platform-neutral injected clock adapter | Separates epoch wall time from monotonic elapsed time. |
| `SyncDiagnostics` | Sing logging/telemetry adapter | Structured, low-cardinality diagnostics; MUST NOT include credentials, raw document payloads or secrets. |

### 4.1 Atomic enqueue and transaction ownership

`enqueueWithShadow(outbox, shadow, lease)` MUST persist both records or neither and MUST reject a stale lease. It is designed to be called from the same application UnitOfWork that mutates the local entity. The Room adapter MUST participate in that already-open transaction; it must not start an unrelated transaction/connection that could commit independently.

This preserves the invariant: a local entity mutation cannot commit without its matching outbox/shadow state, and an in-flight shadow cannot exist without its matching outbox row. The contract does not require the reusable engine to own the application's entity transaction.

### 4.2 Settlement is guarded, not globally transactional

Claim, settlement, release and shelving MUST validate the supplied scope lease before writing. Shelving MUST move the outbox record to the appropriate dead-letter category and clear only the matching in-flight marker in one adapter transaction. Settlement MUST compare the response's patch ID with the currently stored in-flight marker before promoting confirmed shadow state or clearing the marker. A stale response is a no-op for a newer marker.

Do not silently strengthen the extraction into a new cross-table/page transaction. If later work makes outbox deletion and shadow promotion atomic in one Room transaction, track it as a separate crash-consistency change with dedicated tests; it is not a prerequisite for matching current behavior.

### 4.3 Cursor lease

`capture(scope)` returns the current cursor and an opaque lease for the current profile incarnation. `commit(checkpoint, cursor)` returns false if the scope is deleted, reset or replaced since capture. The adapter must enforce this in the same durable write boundary as the cursor update. The engine must treat false as scope loss/cancellation, not a successful cycle.

## 5. Deliberately app-owned concerns

The following are NOT v1 engine ports unless a concrete second consumer proves a generic need:

- `DocumentDescriptor` registry construction and all Sing `DocType` / capability / field allowlists;
- Task, Note, Project, Tag, TagGroup, TimeEntry and Profile serialization/mapping;
- `SyncDocumentWriter`, `PullEventHandler` registry and concrete per-type handlers;
- Supabase RPC names, auth/session, owner identity, device metadata and app version;
- profile/seed composition, `SyncBootstrapper`, `AppSeedComposition`;
- auto-sync settings, schedule, triggers, attachment preferences, UI and platform scheduling;
- connection probe, remote config and profile snapshot fetches unless the engine itself is shown to require them;
- Koin composition and application error types.

A generic seed planner is not part of the minimum contract. Keep Sing's current seed contributors and composition in the app for this extraction.

## 6. Source-to-contract reuse map

All source links below are pinned to the audited Sing commit so implementation work can copy/adapt existing behavior instead of re-creating it from memory.

| Existing source | Behavior to reuse | Target |
|---|---|---|
| [`SyncPatchBuilder.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncPatchBuilder.kt) | Diff against confirmed shadow; batch HLC minting; patch identity; in-flight shadow marker | `SyncPatch`, `SyncFieldOperation`, `ShadowRecord`, patch-building algorithm in engine |
| [`OutboxService.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/OutboxService.kt) | Coalescing, outbox enqueue, retry scheduling, dead-letter transitions | `SyncStorage`, `OutboxRecord`, `DeadLetterRecord` |
| [`PushPhase.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PushPhase.kt) | Claim lifecycle, batch push, per-patch settlement, retry budget, stale-response guard | `SyncTransport.push`, `SyncStorage`, `PushOutcome` |
| [`PullPhase.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt) | Page fetch, ordered application, safe cursor movement, has-more loop | `SyncTransport.pull`, `SyncEventApplier`, `SyncCursorStore`, `EventApplyResult` |
| [`SyncStateRepository.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncStateRepository.kt) | Per-scope persisted cursor and current liveness behavior | `SyncCursorStore`; app preferences remain outside engine |
| [`HlcFactory.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/HlcFactory.kt) | HLC tick/tock, persisted monotonic HLC state, startup readiness, serialized writes, batched persistence | HLC algorithm in engine; `HlcStore`, `SyncDeviceIdProvider`, `SyncTimeSource` |
| [`SyncCoordinator.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncCoordinator.kt) | Single-flight cycle ownership, conflated requests, no overlapping cycles | Engine coordinator; app keeps lifecycle and scope switching barrier |
| [`SyncEngine.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncEngine.kt) | Existing phase orchestration and ordering | Engine run loop; remove app-specific collaborators through ports |
| [`SyncContract.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncContract.kt) | Inspect current field/capability mapping only | Keep the registry and model-derived allowlists in Sing; do not copy into library |
| [`SyncDocumentWriter.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncDocumentWriter.kt) | App-specific persistence mapping | Stays in Sing and is called by `SyncEventApplier` handlers |
| [`SyncApiClient.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncApiClient.kt) | Existing RPC behavior and response mapping | Split into `SyncTransport` plus app-only probe/snapshot/config adapters |
| [`SyncProtocol.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncProtocol.kt) and [`SyncWire.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncWire.kt) | Existing wire compatibility and JSON mapping | Private transport codec implementation; not public contract types |
| [`SyncOutbox.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncOutbox.kt), [`SyncShadow.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncShadow.kt), [`SyncDeadLetter.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncDeadLetter.kt), [`SyncStateEntity.kt`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncStateEntity.kt) | Existing persisted state and schema | Room adapter in Sing `:core-database`; no schema/table move in contract work |
| [`ProfileLiveness`](https://github.com/gazon1/sing/blob/1a8914b5bdeb5adb428a70e70c1113abdea68743/core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/ProfileLiveness.kt) | Profile incarnation/liveness guards | Adapter implementation of `SyncScopeLease` checks |

The source is a reference for behavior, not an instruction to copy entire classes. Extract reusable algorithms only after replacing app dependencies with the ports above.

## 7. Codec and protocol compatibility

- The engine consumes only the generic contract model.
- JSON and Protobuf are transport codec implementations that map to/from the same contract values and operations.
- Codec implementations MUST preserve explicit null vs missing, decimal number precision, array ordering, unknown-field behavior and operation identity.
- The extraction MUST NOT bundle a Protobuf rollout or change server RPC names/schema.
- A compatibility test suite must prove that JSON and Protobuf encode/decode the same contract scenarios before the app switches codecs.
- Unknown wire values must produce a typed protocol/unsupported error; they must not be silently dropped if doing so could allow cursor advancement.

## 8. Required correctness scenarios

These scenarios define the minimum behavioral evidence for the contract and its first engine consumer.

| Scenario | Required assertion |
|---|---|
| Two scopes contain the same document ID | No cross-scope read, claim, shadow update or cursor movement |
| Explicit null vs missing field | Round-trip preserves the distinction |
| Large/high-precision decimal | No precision loss |
| Old patch response arrives after a newer patch is in flight | New shadow is not confirmed/cleared by old response |
| Partial push batch | Each patch outcome is settled independently |
| Missing/duplicate/unknown patch outcome | Protocol error; never implicit acceptance |
| Delivery unknown | Operation identity retained; not reported as success |
| Retry budget exhausted | Distinct, returnable dead letter |
| Terminal outbound rejection | Distinct, non-returnable dead letter |
| Unreadable inbound event | Distinct, non-returnable dead letter; cursor held |
| Pull handler fails/corrupt/unsupported event | Cursor does not pass that event |
| Crash after apply and before cursor commit | Replay is safe/idempotent |
| Profile deleted or replaced during pull | Old lease cannot write entities or cursor |
| Cancellation during push/claim | Claim is released/recovered; no overlapping cycle |
| HLC concurrent/batched writes and restart | Persisted HLC never moves backwards |
| Wall clock jumps | Monotonic elapsed-time decisions remain correct |
| JSON vs Protobuf | Same semantic contract outcomes and values |

## 9. Test placement

- `:sync-contract/commonTest`: value algebra serialization/round-trip, null-vs-absent, decimal preservation, descriptor invariants, operation/outcome models.
- `:sync-engine/commonTest`: deterministic fake ports, fake wall/monotonic time, transport partial outcomes, retry/claim/cursor orchestration, stale patch responses, cancellation and concurrency. No wall-clock sleeps.
- Sing `:core-database` tests: real Room transaction joining, enqueue+shadow atomicity, scope lease guards, claim/settlement behavior, schema compatibility.
- Sing integration tests: actual handler/repository application, SQL rollback and PostgreSQL/Supabase semantics, JSON/Protobuf parity, two-instance and profile lifecycle scenarios.

The reusable test harness is not a substitute for real Room/PostgreSQL evidence. Keep existing Sing SQL integration assertions; do not weaken or replace them with in-memory fakes.

## 10. Explicit decisions and deferred questions

1. **Recursive values supersede the earlier string-only sketch.** The accepted #3747 ADR described string-valued fields. This issue's audited implementation requirements and actual wire behavior require a recursive lossless JSON-compatible algebra with explicit null and decimal preservation. This spec is the more precise contract for implementation; update the ADR/documentation when implementing rather than retaining contradictory string-only language.
2. **No page-wide transaction promise.** The module-boundary inventory's shorthand about applying events and advancing cursor in one transaction is not accurate for current implementation. The guarantee is ordered apply then conditional cursor commit, idempotent replay, and incarnation guards.
3. **No blanket stop-on-retry.** Preserve existing independent-batch behavior. Dependency-aware stopping is deferred until a real dependency model exists.
4. **No generic seed source in v1.** Keep seed composition in Sing until a second consumer demonstrates a reusable orchestration requirement.
5. **No extra engine ports for app conveniences.** Connection probing, profile snapshots and remote config remain app adapters unless the engine's own algorithm requires them.
6. **No new persistence schema.** Existing Room database and tables remain in Sing.

## 11. Implementation boundary for issue #3

This issue delivers this specification only. It MUST NOT add public Kotlin API source files, engine algorithms, Room adapters, transport adapters, migrations or application refactors.

The follow-up contract implementation issue should translate this document into `:sync-contract` source and `commonTest` coverage without reopening architectural choices. If implementation discovers a contradiction or missing behavior, stop and amend this specification first; do not silently invent a new port or weaken an invariant.
