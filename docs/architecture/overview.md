# Architecture overview

## Purpose

Sync Engine owns reusable synchronization orchestration. It does not own an application's data model, authentication, network stack, dependency injection, scheduling policy, or database schema. The first independent consumer is SingularityApp; extraction must preserve existing behavior.

## Processing pipeline

```text
Fetch -> Validate -> Apply -> Commit
```

- Fetch obtains a bounded remote batch and continuation metadata; it does not mutate application state.
- Validate is split by ownership: the contract validates structural values and identifiers, the transport adapter decodes wire data and binds the authenticated session, the engine enforces page structural invariants, cursor progress and safe progression, and the consumer `SyncEventApplier` owns application-specific validation, document supportability and business rules. No separate validator port is introduced.
- Apply delegates each event to a consumer-provided event applier. App handlers own feature-specific writes and merge semantics.
- Commit advances the durable cursor only after all events covered by it have safe outcomes; invalid pages, no-progress pages and page-limit exhaustion with more data are held rather than reported committed.

Apply and cursor commit are separate operations. There is no page-wide transaction spanning arbitrary event handlers and cursor persistence. A crash after apply but before commit causes replay; event application must be idempotent. Both apply and commit validate the same captured scope-incarnation lease using value-based lease equality, never exception text or reference identity.

The push side separates two guarantees as well. The library owns the retry identity (`SyncPatch.patchId` survives every retry of the same logical operation) and the guarded local settlement (an outcome settles only against the exact in-flight marker and the original record scope). It does not own, and never claims, exactly-once server application: a stable client-side patch id is a precondition for server-side deduplication, and the server commits its deduplication result atomically with the business mutation.

## Production modules

### :sync-contract

Stable application-neutral types and suspend ports. No Room, Supabase, HTTP clients, Koin, Sing entities, UI types, Flow or JSON-library element types.

### :sync-engine

Orchestration, ordering, retry decisions, cancellation and recovery coordination. Depends on contract and coroutines, never on concrete storage or transport.

## Adapters

Concrete adapters live in consumer applications. SingularityApp's existing :core-database remains the Room adapter and :shared remains the application composition/transport adapter. Do not add a second database or adapter module during initial extraction.

Reusable fakes and scenarios live in commonTest source sets, not a third production module.

## Test support

The reusable deterministic fakes and scenarios of the two production modules live in their
commonTest source sets. They are not published and not visible to a consumer, and they are
not a separate artifact: a test-support module would be a third published module without a
runtime consumer. A consumer writes its own fakes for its own ports.

## The independent consumer

The proof that the library is reusable outside the source application is a separate Gradle
build outside the root project: samples/local-consumer. It resolves the two artifacts from a
local staging repository (no project substitution), implements its own transport, storage,
cursor, applier, scope and clock ports and runs one deterministic end-to-end scenario. The
Android consumer of the same build resolves the AAR variants and compiles against the public
API. The script scripts/test-local-consumer.sh runs the proof and the metadata check.

## Out of scope

- Application entities and mapping.
- Authentication, credentials, account/profile UI.
- Supabase client construction and network policy.
- Work scheduling and platform background execution.
- Backup/export wire formats.
- UI, DI containers and logging backends.
- Version graph/DAG without a concrete use case.
