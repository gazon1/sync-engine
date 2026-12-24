# Architecture overview

## Purpose

Sync Engine owns reusable synchronization orchestration. It does not own an application's data model, authentication, network stack, dependency injection, scheduling policy, or database schema.

The first independent consumer is expected to be SingularityApp. Extraction must preserve its existing behavior before any redesign is considered.

## Processing pipeline

```text
Fetch -> Validate -> Apply -> Commit
```

- **Fetch** obtains a bounded remote batch and its continuation metadata. It does not mutate local application state.
- **Validate** checks scope, identity, ordering, version/precondition information, and whether the batch is safe to apply.
- **Apply** delegates atomic local mutation to a persistence port. Entity changes and corresponding local synchronization metadata must share the consumer's required transaction boundary.
- **Commit** advances the durable cursor/checkpoint only after apply has completed successfully.

A failed or cancelled apply must not advance the cursor. Replaying a fetched batch must be safe under the contract's idempotency rules.

## Module responsibilities

### `:sync-contract`

Owns stable, application-neutral types and ports. It must not know about Room, Supabase, HTTP clients, Koin, SingularityApp entities, or UI types.

### `:sync-engine`

Owns orchestration, ordering, retry decisions, cancellation, and recovery coordination. It depends on abstractions from `:sync-contract`, never on a concrete storage or transport implementation.

### `:sync-testkit`

Owns deterministic fakes, controllable clocks, scripted transport outcomes, and reusable contract/concurrency scenarios. Test support must not become a runtime dependency of production modules.

### Adapters

Concrete database and transport adapters live in separate modules or consumer applications. A Room adapter may be introduced as `:sync-room` after its exact responsibilities and supported Room targets are established.

## Deliberately out of scope

- Application entities and mapping.
- Authentication, credentials, and account/profile UI.
- Supabase client construction and network policy.
- Work scheduling and platform background execution.
- Backup/export wire formats.
- UI, DI containers, and logging backends.
- A version graph/DAG unless a concrete use case demonstrates the need.
