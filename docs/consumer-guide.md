# Consumer guide

This guide is for an application that wants to synchronize with a server through Sync
Engine. It describes what the library does, what the consumer has to implement, and which
guarantees hold.

The library has exactly two production artifacts:

| Artifact | Responsibility |
| --- | --- |
| `:sync-contract` | The public types and the ports: transport, persistence, cursor, event applier, scope, clocks, outcomes and the diagnostics vocabulary. |
| `:sync-engine` | The platform-independent orchestration: the push phase, the pull phase, the coordinator and the cycle engine. |

The dependency graph is one-directional: `:sync-engine` depends on `:sync-contract`, and
nothing depends on a concrete database, a network client or an application model. The
consumer provides the adapters.

- Android and JVM are the supported targets. There is no iOS, Kotlin/Native, JS or Wasm
  target.
- The JSON and Protobuf codecs, the Supabase client and the Room database are **consumer
  owned**. The library never sees a wire format or a database.

The normative statements live in [the contract specification](spec/sync-contract.md), the
[architecture overview](architecture/overview.md) and the
[behavioral invariants](architecture/invariants.md). This guide explains how to use them.

## Installation

The artifacts are distributed through JitPack. The version is a distribution coordinate, not
a promise of API stability.

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

```kotlin
// build.gradle.kts
dependencies {
    implementation("com.github.gazon1.sync-engine:sync-contract:v0.3.0")
    implementation("com.github.gazon1.sync-engine:sync-engine:v0.3.0")
}
```

Only `:sync-engine` has to be declared explicitly: it depends on `:sync-contract`. The
Kotlin Multiplatform metadata selects the variant, so a JVM consumer resolves the
`-jvm` jars and an Android consumer resolves the `-android` AARs.

The API is **pre-stable**: see [API governance](api-governance.md) before you depend on a
shape of it.

## Quick Start

The complete, runnable version of this quick start is the independent consumer of this
repository: `samples/local-consumer`. It resolves the published artifacts from a local
staging repository and runs one deterministic end-to-end scenario
(`scripts/test-local-consumer.sh`).

The four steps of a consumer are:

1. Implement the ports.
2. Build the phases and the engine.
3. Trigger a cycle.
4. Observe the results.

### 1. Implement the ports

A consumer implements the ports of `:sync-contract`. The minimal set is:

```kotlin
import io.github.gazon1.syncengine.contract.*

// The scope of the active profile. The server identity does not come from here.
class LocalScopeProvider(private val session: Session) : SyncScopeProvider {
    override suspend fun currentScope(): SyncScope? = session.currentScope()
}

// The transport is bound to the authenticated session of the scope incarnation.
class LocalTransport(private val session: Session, private val server: Server) : SyncTransport {
    override suspend fun push(
        scope: SyncScope,
        patches: List<SyncScopedPatch>,
        lease: SyncScopeLease,
    ): PushBatchResult = server.push(patches, lease)

    override suspend fun pull(
        cursor: SyncCursor?,
        limit: Int,
        lease: SyncScopeLease,
    ): PullPage = server.pageAfter(cursor, limit, lease)
}

// The cursor advances only under the lease that was live at capture time.
class LocalCursorStore(private val session: Session) : SyncCursorStore {
    private val cursors = mutableMapOf<SyncScope, SyncCursor>()

    override suspend fun capture(scope: SyncScope): CursorCheckpoint? {
        val lease = session.liveLease() ?: return null
        return CursorCheckpoint(scope, cursors[scope], lease)
    }

    override suspend fun commit(checkpoint: CursorCheckpoint, nextCursor: SyncCursor) {
        if (!session.isLive(checkpoint.lease)) return
        cursors[checkpoint.scope] = nextCursor
    }
}

// The applier writes the event in the consumer's own transaction.
class LocalEventApplier(private val session: Session) : SyncEventApplier {
    override suspend fun apply(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
    ): ApplyOutcome {
        if (!session.isLive(lease)) return ApplyOutcome.ScopeGone
        // The write must be idempotent: a crash after the apply and before the cursor
        // commit replays the same event.
        documents[event.documentId] = event.payload
        return ApplyOutcome.Applied
    }
}
```

The persistence port additionally owns the outbox, the shadow and the dead letters; see
[the storage port](#the-storage-port) below.

### 2. Build the phases and the engine

```kotlin
import io.github.gazon1.syncengine.engine.*

val engine = SyncEngine(
    scopeProvider = LocalScopeProvider(session),
    pushPhase = PushPhase(
        transport = transport,
        storage = storage,
        cursorStore = cursorStore,
        wallClock = wallClock,
        diagnostics = diagnostics,
    ),
    pullPhase = PullPhase(
        transport = transport,
        cursorStore = cursorStore,
        applier = applier,
        storage = storage,
        wallClock = wallClock,
        diagnostics = diagnostics,
        monotonicClock = monotonicClock,
    ),
    monotonicClock = monotonicClock,
    diagnostics = diagnostics,
)
```

This is the construction of the independent consumer of this repository, so the quick start
is the code that actually runs:
[`LocalConsumerScenario`](../samples/local-consumer/consumer-jvm/src/main/kotlin/sample/local/consumer/LocalConsumerScenario.kt).

Every collaborator is a required parameter. There is no registry, no service locator and no
default implementation: a consumer that does not supply an applier cannot apply events.

### 3. Trigger a cycle

```kotlin
when (val result = engine.requestSync()) {
    SyncCycleResult.NoScope -> Unit                 // no eligible scope is active
    SyncCycleResult.Coalesced -> Unit              // another cycle is running
    is SyncCycleResult.Ran -> {
        val push = result.push                     // processed/accepted/retried/deadLettered
        val pull = result.pull                     // COMMITTED, HELD, FAILED or SCOPE_GONE
    }
}
```

The engine coalesces concurrent triggers: one cycle runs at a time, and the triggers that
arrive during it collapse into at most one follow-up cycle.

### 4. Observe the results

```kotlin
class LocalDiagnostics : SyncDiagnostics {
    override fun record(event: SyncDiagnosticEvent) {
        logger.info(
            "sync stage=${event.stage} outcome=${event.outcome} " +
                "cycle=${event.cycleId} operation=${event.operationId} " +
                "reason=${event.reasonCode} duration=${event.durationNanos}",
        )
    }
}
```

## The ports in detail

### The scope and the lease

`SyncScope` is a local persistence partition (`ownerId`, `profileId`); it is **not** an
authorization credential. The server identity always comes from the authenticated session
of the transport. An empty `profileId` denotes the account-wide scope; the adapter decides
what it means.

`SyncScopeLease` is an opaque incarnation token that the consumer mints. The library never
mints a lease, never inspects its content and never derives it from a scope. It carries the
token unchanged through claim, push, settlement, event application and cursor commit, and
compares it by value.

The rules for the consumer:

- The lease must be comparable by value. Two representations of the same incarnation have
  to be equal; two incarnations must not be.
- The lease is live while the profile exists and the session belongs to it. A profile switch
  rotates the incarnation, a profile deletion ends it.
- Every mutation that the engine asks for is guarded by the lease: the storage verifies it
  atomically with the mutation, and the cursor store verifies it before it advances the
  cursor. A stale lease must be rejected **without** any state change.
- A lease must not be derivable from, or reversible into, a scope identity.

### The storage port

```kotlin
interface SyncStorage {
    suspend fun enqueueWithShadow(outbox: SyncOutboxRecord, shadow: SyncShadowRecord)
    suspend fun claimOutbox(
        scope: SyncScope,
        limit: Int,
        nowEpochMillis: Long,
        lease: SyncScopeLease,
    ): List<SyncOutboxRecord>
    suspend fun settlePushOutcomes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    )
    suspend fun releaseClaims(scope: SyncScope, recordScopes: Map<String, SyncScope>, lease: SyncScopeLease)
    suspend fun confirmPulledDocument(
        scope: SyncScope,
        confirmation: SyncShadowConfirmation,
        lease: SyncScopeLease,
    ): SyncShadowConfirmationOutcome
    suspend fun shelve(scope: SyncScope, record: SyncDeadLetterRecord, lease: SyncScopeLease): Boolean
}
```

The required atomicity and liveness:

- **`enqueueWithShadow` is one atomic operation.** The outbox row and the shadow marker
  commit together or roll back together. It joins the consumer's existing unit of work: the
  local entity mutation, the outbox row and the shadow marker are one transaction. The
  library never calls it for a partial state.
- **`claimOutbox` verifies the lease atomically.** A stale lease claims nothing and returns
  an empty list. Pending profile records are followed by pending same-owner account-scope
  records in one combined batch bounded by `limit`; records of other owners and non-account
  profiles of the same owner are never included. Every returned record keeps its original
  `scope`.
- **`settlePushOutcomes` verifies the lease atomically and matches the in-flight marker.**
  For every outcome the adapter identifies the shadow by the original record scope and the
  document identity of the outbox record, and compares the shadow's `inFlightPatchId` directly with the outcome's `patchId`; the marker is always the stable patch id. A missing record, a missing shadow or a mismatching marker skips that
  outcome **without** changing the shadow, the outbox, the attempt, the retry or the
  dead-letter state. That is what protects a newer in-flight patch from an older response.
- **`releaseClaims` must not lose work.** A stale lease is a no-op; the outbox operation and
  its stable patch id survive.
- **`confirmPulledDocument` records that the server state is now the local state.** It is
  called after the engine has applied an inbound document or has seen an event that is
  already represented in the local state, so the shadow may be confirmed
  as up to date with the server. The adapter verifies the lease atomically and reports
  `ScopeGone` for a stale lease (and then changes nothing), `Superseded` when a newer
  confirmed version already exists (and then changes nothing), and `Confirmed` when the
  shadow now carries the confirmed version. A shadow that does not exist yet is inserted.
  A confirmed shadow keeps its in-flight marker and its fields, so a pending local push is
  not disturbed by an inbound apply.
- **`shelve` is compare-before-shelve.** For the outbound kinds the adapter finds the
  outbox record by operation id, verifies its scope, finds the shadow and requires
  `shadow.inFlightPatchId == record.operationId`; only then may it store the dead letter,
  remove the outbox record, clear the marker and release the claim. For
  `UNREADABLE_INBOUND` it stores the dead letter keyed by the event id and touches no
  outbound state.

### The cursor store

For a live scope, `capture` returns a checkpoint with its live lease. If the scope has
never committed a cursor, the checkpoint's `cursor` is null; this is the normal initial
position. `capture` returns null only when the scope has no live lease, such as after
deletion. `commit` advances the cursor **only** when the lease of the checkpoint is still
the live lease of the scope. The engine reuses the captured checkpoint for the commit of
the cycle, so a scope that was deleted or recreated in between makes the commit fail, and
the pull phase reports `SCOPE_GONE` instead of advancing the cursor of a new scope.

### The event applier

The applier owns the application semantics: which document types exist, which fields are
writable, what a merge is, and what an unsupported or corrupt event means. It applies the
events of a page in the order the server sent them.

- The lease check and the event write belong to the **same transaction or atomic boundary**.
  There is no page-wide transaction over the handlers.
- The write must be idempotent. A crash after the apply and before the cursor commit
  replays the events of that page.
- The outcomes are: `Applied`, `Skipped` and `Superseded` are safe and let the cursor
  advance; `RetryableFailure`, `Corrupt`, `Unsupported` and `ScopeGone` hold the
  cursor at the last safe checkpoint.
- `Superseded` means the state of the event is already in the local state, which includes
  the redelivery of an event that was already applied (the local version is then at least
  the version of the event). Such an event still confirms the shadow: a crash between the
  apply and the confirmation is recovered by the redelivery. `Skipped` means the event was
  deliberately not applied and confirms nothing.

### The clocks

`WallClock` supplies persisted timestamps: the creation time of an outbox record, the
timestamp of a dead letter and the physical time of the HLC. `MonotonicClock` supplies
elapsed time for diagnostics and in-process deadlines. The HLC uses only `WallClock`; code
measuring elapsed time reads `MonotonicClock` directly. A monotonic reading is never
persisted, and a wall clock jump never changes a duration.

## The push cycle

1. The engine captures the lease of the scope and claims up to the batch limit of pending
   records.
2. It sends one batch to the transport. The transport is bound to the authenticated
   session; it refuses a stale lease instead of answering with the state of a newer
   session.
3. It classifies every outcome and settles the per-patch results:

| Outcome | Meaning | Effect |
| --- | --- | --- |
| `Accepted` | The server took the patch. | The shadow is promoted to the confirmed state. |
| `Conflict` | A lost optimistic-concurrency race. | Not a terminal rejection; the record stays pending. |
| `RetryableFailure` | A transient failure. | The retry keeps the patch id, the scope and the budget. |
| `DeliveryUnknown` | The request may have reached the server. | Neither success nor rejection; the delivery and the application status are unknown; the retry keeps the identity. |
| `TerminalRejected` | A definitive rejection. | The record is dead-lettered and is not retried. |

4. A record whose retry budget is exhausted is dead-lettered as
   `RETRY_BUDGET_EXHAUSTED`; a definitive rejection is dead-lettered as
   `TERMINAL_OUTBOUND_REJECTION`; an inbound event that could not be read is dead-lettered
   as `UNREADABLE_INBOUND`. The three kinds stay distinguishable.
5. The claims are released on every exit, including a cancellation.

A missing, duplicate or unknown patch id in a response is a protocol failure: the whole
response is treated as `DeliveryUnknown` for the patches that were sent, never as success.

## Patch delivery, retries and server deduplication

Two guarantees are easy to conflate, so this section separates them.
The normative statements are in
[the contract specification](spec/sync-contract.md#61-push-delivery-retry-identity-and-server-deduplication-obligations).

### What the library guarantees

- **Retry identity.** A retry of the same logical operation carries the same
  `SyncPatch.patchId`. The library never mints a new identity for an operation whose delivery
  status is unknown, and it keeps the original scope and the retry budget across the attempt.
- **Ambiguity is not rejection.** `DeliveryUnknown` means that the delivery and the
  application status of the patch are unknown. A timeout after the request was sent is not
  evidence of rejection, and the engine settles such an outcome as neither success nor
  rejection.
- **Guarded local settlement.** An outcome settles only against the exact in-flight marker and
  the original record scope, so an older response can neither confirm nor clear a newer
  in-flight patch.

### What the library does not guarantee

There is **no exactly-once delivery guarantee**, and the client half cannot produce one. A
stable client-side patch id is the *precondition* for server-side deduplication, not a
substitute for it: a server that applies the business mutation and crashes before it records
the deduplication state applies the patch twice on the retry, whatever the client did. The
library therefore claims retry identity and guarded local settlement, and claims nothing
about how many times the server applied a patch. Even with a deduplicating server, that
protection is bounded by the server's retention horizon: a request that arrives after the
retention period is outside the deduplication guarantee.

### What the transport adapter must do

- Send `SyncPatch.patchId` unchanged. The adapter never rewrites, regenerates or coalesces the
  identity of a patch, and a retry of the same operation carries the same id.
- Never use `SyncScope.ownerId` or `SyncScope.profileId` as the identity the server
  deduplicates on. Those are local partition metadata; the server identity comes from the
  authenticated session.
- Report the outcome of a replayed patch under the same patch id: a server that replays the
  original result of a duplicate request answers for the original patch id, and the adapter
  maps that answer to an outcome of that patch.
- Report a deterministic refusal of the server (for example the reuse of a patch identity with
  a different payload) as the outcome of that patch and never as a success. A malformed
  response - a missing, duplicate or unknown patch id - stays a protocol failure of the whole
  batch, as described above.

### Server proof obligations

A compatible server has to satisfy all of the following. They are obligations of the server,
not of this library.

| obligation | requirement |
| --- | --- |
| Deduplication key | Deduplicate by the authenticated server identity (the tenant/owner as the server knows it) plus the patch identity. A client-supplied local scope is never the authorization identity nor the deduplication identity. |
| Atomicity | Commit the deduplication record and its result atomically with the business mutation. |
| Replay | A replay of the same patch identity with the same payload returns the original result and does not reapply the mutation. |
| Identity reuse | A reuse of a patch identity with a different payload is a deterministic protocol error. |
| Retention | Retain the deduplication state for at least the maximum supported client retry and recovery horizon, so that a repeated operation within that horizon does not cause a second application. The guarantee ends with the horizon: a request that arrives after the retention period is outside it, and the concrete duration is the consumer/server's decision. |

### Where the evidence lives

The client half is proved by the tests of this repository:

- the retry preserves the identity, the scope and the budget:
  [`PushPhaseTest.retryableAndUnknownOutcomesPreserveIdentityScopeAndAttemptsAcrossScopes`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt),
  [`PushPhaseTest.mixedScopeDeliveryUnknownRetainsOriginalScopesForSafeRetry`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt);
- an ambiguous delivery is neither success nor rejection:
  [`PushOutcomeTest.ambiguousDeliveryIsNotSuccessRetryableOrTerminalRejection`](../sync-contract/src/commonTest/kotlin/io/github/gazon1/syncengine/contract/PushOutcomeTest.kt);
- an older response settles nothing:
  [`PushPhaseTest.staleInFlightResponseCannotConfirmNewerShadow`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt).

The server obligations are **not** engine tests. The atomic deduplication, the replayed
result and the retention horizon are verified by the consumer/server integration tests of
the consumer repository, against the real server. This repository contains no server schema,
no deduplication table and no server-side idempotency store.

## The pull cycle

1. The engine captures the checkpoint (cursor and lease).
2. It fetches one bounded page. A null request cursor means "the adapter has no stored
   cursor", which is the authoritative initial position and never an error.
3. It validates the page: `hasMore == true` or a page with events requires an advancing
   cursor; a null or repeated cursor in those cases is a protocol error and holds the
   cursor without applying, committing or refetching the same page.
4. It applies the events in server order through the applier. The first unsafe outcome
   stops the page: the cursor is held at the last safe checkpoint and the events of that
   page are offered again by the next pull.
5. It commits the cursor of the page under the captured lease, and continues with the next
   page.
6. Reaching the page bound while more pages remain is `HELD`, never `COMMITTED`.

Apply and commit are separate operations. There is no page-wide transaction across the
handlers and the cursor persistence, and the documentation never claims one. The guarantee
is the safe, idempotent replay: a crash between apply and commit replays the events of the
last page, and the applier has to be idempotent.

## Cancellation, retries and recovery

- Cancelling the scope of the caller cancels the cycle. A cancellation is never reported as
  a successful commit; the claims of the cancelled push are released and the outbox work
  survives.
- A retry preserves the operation identity (the patch id), the original scope of the record
  and the retry budget. The engine never changes the scope of a record.
- Ordered work stops at a retry only when the later work explicitly depends on it. There is
  no blanket stop-on-first-retry.
- A restart is deterministic: the phases resume at their boundaries, and the durable state
  of the consumer (outbox, shadow, cursor, dead letters) is the only input.

## Diagnostics and redaction

`SyncDiagnostics` is an optional observer of typed, payload-free events. The events carry
the cycle id, the operation id (the patch id of a push event, the event id of a pull event),
the stage, the outcome, an optional duration and a stable reason code.

The observer is observational only:

- An ordinary exception of the observer is isolated: it can neither change the result of a
  cycle nor mask a failure the cycle was already reporting.
- A `CancellationException` from the observer propagates as cancellation; it is not treated
  as an ordinary observer failure.
- A fatal error (for example an `AssertionError`) propagates immediately.
- The observer must not trigger sync work recursively.

The events never contain an owner id, a profile id, a document id, a payload, a credential
or any other personal data. The correlation ids are opaque and scope-safe. The reason codes
of the engine are a stable vocabulary; the reason code of an adapter stays with the adapter
and never enters an event.

## Guarantees

Every guarantee links to the test that proves it.

| Guarantee | Evidence |
| --- | --- |
| The cursor advances only after the changes it covers were safely applied. | [`PullPhaseTest.safeEventsCommitCursorAndHasMoreFetchesFromNewCursor`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PullPhaseTest.kt), [`PullPhaseStagesTest.theStagesRunInTheOrderFetchValidateApplyCommit`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PullPhaseStagesTest.kt) |
| Fetch and apply are separate phases; a fetch never mutates the local state. | [`PullPhaseStagesTest.anInvalidPageIsRejectedAfterTheFetchAndBeforeAnyApply`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PullPhaseStagesTest.kt) |
| The events of a page are applied in the order of the server. | [`PullCursorHoldsAtUnreadableEventTest.theEventsBeforeAnUnreadableEventAreAppliedButNotCommitted`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PullCursorHoldsAtUnreadableEventTest.kt) |
| A stale in-flight response can neither confirm nor clear a newer in-flight patch. | [`PushPhaseTest.staleInFlightResponseCannotConfirmNewerShadow`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt), [`PushPhaseTest.staleAcceptedResponseCannotSettleShadowWithNullInFlightMarker`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt) |
| A stale lease can neither mutate nor advance a recreated scope. | [`PullPhaseTest.staleLeaseAtCommitIsRejectedAndCursorDoesNotAdvance`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PullPhaseTest.kt), [`PushPhaseTest.claimOutboxRejectsStaleLeaseAtStorageBoundaryAndLeavesNewIncarnationWork`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt) |
| A cancelled cycle is not a successful commit and loses no claimed work. | [`PushPhaseTest.cancellationReleasesClaimsWithoutLosingOutboxWork`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt), [`PullPhaseTest.fetchCancellationIsRethrownWithoutCommit`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PullPhaseTest.kt) |
| A retry preserves the operation identity, the original scope and the retry budget. | [`PushPhaseTest.retryableAndUnknownOutcomesPreserveIdentityScopeAndAttemptsAcrossScopes`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt), [`PushPhaseTest.mixedScopeDeliveryUnknownRetainsOriginalScopesForSafeRetry`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt) |
| The library provides retry identity and guarded local settlement, and claims no exactly-once delivery. | [`PushPhaseTest.deliveryUnknownFromTransportExceptionPreservesIdAndIsNotSuccessOrRejection`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt), [`PushPhaseTest.settlementMarkerMapIsKeyedByOperationIdentityAndCarriesTheClaimedPatchId`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt) |
| The same document id in different scopes never collides. | [`PushPhaseTest.sameDocumentIdInDifferentScopesIsIsolated`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt), [`ScopeLeaseTest.recordsWithSameDocumentIdInDifferentScopesAreNotEqual`](../sync-contract/src/commonTest/kotlin/io/github/gazon1/syncengine/contract/ScopeLeaseTest.kt) |
| Two concurrent triggers never run overlapping cycles, and two concurrent pushes never send the same record twice. | [`CoordinatorAndEngineTest.concurrentTriggersCoalesceAndCyclesNeverOverlap`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/CoordinatorAndEngineTest.kt), [`PushCycleBoundaryTest.twoConcurrentPushesNeverSendTheSameRecordTwice`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushCycleBoundaryTest.kt) |
| A record enqueued while a push is in flight belongs to the next cycle. | [`PushCycleBoundaryTest.aRecordEnqueuedDuringAnInFlightPushIsDeliveredByTheNextCycle`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushCycleBoundaryTest.kt) |
| Ordinary diagnostics exceptions are isolated; cancellation and fatal errors propagate. | [`DiagnosticsAndTimeTest.anObserverFailureBeforeAndAfterASuccessfulOperationDoesNotChangeTheResult`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/DiagnosticsAndTimeTest.kt), [`DiagnosticsAndTimeTest.anObserverFailureDuringASyncFailureDoesNotMaskTheOriginalFailure`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/DiagnosticsAndTimeTest.kt), [`DiagnosticsAndTimeTest.observerCancellationIsNotSuppressedAsAnOrdinaryFailure`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/DiagnosticsAndTimeTest.kt) |

## Non-guarantees

| Non-guarantee | Evidence |
| --- | --- |
| There is no page-wide transaction across the applier and the cursor store. | [`PullPhaseStagesTest.aCommitFailureLeavesTheAppliedEventsUncommittedAndReplayable`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PullPhaseStagesTest.kt) |
| There is no ordering guarantee between the writes of different consumers of the same documents; the applier owns the merge semantics. | The applier is a consumer port: [`SyncEventApplier.apply`](../sync-contract/src/commonMain/kotlin/io/github/gazon1/syncengine/contract/SyncPorts.kt) |
| There is no guarantee that a `DeliveryUnknown` patch was not applied by the server. | [`PushOutcomeTest.ambiguousDeliveryIsNotSuccessRetryableOrTerminalRejection`](../sync-contract/src/commonTest/kotlin/io/github/gazon1/syncengine/contract/PushOutcomeTest.kt) |
| There is no exactly-once delivery guarantee: a stable client-side patch id alone does not prove that the server applied the patch once. Server-side atomic deduplication, the replayed result and the retention horizon are consumer/server integration obligations, not engine tests. | [`PushPhaseTest.retryableAndUnknownOutcomesPreserveIdentityScopeAndAttemptsAcrossScopes`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt) (the client half only) |
| There is no global order of the pushes of two different scopes. | [`PushPhaseTest.staleMixedScopeResponseDoesNotAffectValidNeighborRecord`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt) |
| The library does not retry the transport: the adapter decides whether a failure is retryable, and the engine only classifies the outcome of the response. | [`PushPhaseTest.deliveryUnknownFromTransportExceptionPreservesIdAndIsNotSuccessOrRejection`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PushPhaseTest.kt) |

## Known limitations

- The pull phase commits the cursor per page. The replay window is therefore the last
  page, not the whole cycle; see
  [the traceability matrix](architecture/source-test-traceability.md#the-cursor-commit-timing-of-the-pull-phase)
  and [`PullPaginationTest.thePageLimitIsPerCycleAndTheNextCycleResumesFromTheCommittedCursor`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PullPaginationTest.kt).
- The scope of a cycle is the active profile; a push may additionally include the
  same-owner account scope, but the engine has no account-selection policy of its own.
- The page limit of a cycle is a bound, not a guarantee: a feed that is always busy is
  pulled again in the next cycle from the committed cursor
  ([`PullPaginationTest.aCycleThatReachesThePageLimitIsNeverReportedAsCommitted`](../sync-engine/src/commonTest/kotlin/io/github/gazon1/syncengine/engine/PullPaginationTest.kt)).

## Testing a consumer

The library ships no test-support artifact. The reusable deterministic fakes and scenarios
live in the `commonTest` source sets of the two production modules, where they are not
published and not visible to a consumer. A consumer writes its own fakes for its own ports,
exactly like `samples/local-consumer` does: a fixed wall clock, a counting monotonic clock,
an in-memory storage and a scripted transport.

The rules for a deterministic test:

- No wall-clock sleeps. Use a test scheduler and a controllable clock.
- A test of the concurrency behavior asserts the observable result (the summary, the
  cursor, the state of the storage), not the timing.

## See also

- [The contract specification](spec/sync-contract.md) - the normative types and
  guarantees.
- [The behavioral invariants](architecture/invariants.md) - the constraints every change
  has to respect.
- [API governance](api-governance.md) - the pre-stable policy and the API validation.
- [The architecture overview](architecture/overview.md) - the module boundaries.
- [ADR 0001](adr/0001-module-boundaries.md) - why there are exactly two production modules.
