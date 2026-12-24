# Architecture overview

## Purpose

Sync Engine owns reusable synchronization orchestration. It does not own an application's data model, authentication, network stack, dependency injection, scheduling policy, or database schema. The first independent consumer is SingularityApp; extraction must preserve existing behavior.

## Processing pipeline

```text
Fetch -> Validate -> Apply -> Commit
```

- Fetch obtains a bounded remote batch and continuation metadata; it does not mutate application state.
- Validate checks scope, identity, ordering, version/precondition information and batch safety.
- Apply delegates each event to a consumer-provided event applier. App handlers own feature-specific writes and merge semantics.
- Commit advances the durable cursor only after all events covered by it have safe outcomes.

Apply and cursor commit are separate operations. There is no page-wide transaction spanning arbitrary event handlers and cursor persistence. A crash after apply but before commit causes replay; event application must be idempotent. Both apply and commit validate the same scope-incarnation lease.

## Production modules

### :sync-contract

Stable application-neutral types and suspend ports. No Room, Supabase, HTTP clients, Koin, Sing entities, UI types, Flow or JSON-library element types.

### :sync-engine

Orchestration, ordering, retry decisions, cancellation and recovery coordination. Depends on contract and coroutines, never on concrete storage or transport.

## Adapters

Concrete adapters live in consumer applications. SingularityApp's existing :core-database remains the Room adapter and :shared remains the application composition/transport adapter. Do not add a second database or adapter module during initial extraction.

Reusable fakes and scenarios live in commonTest source sets, not a third production module.

## Out of scope

- Application entities and mapping.
- Authentication, credentials, account/profile UI.
- Supabase client construction and network policy.
- Work scheduling and platform background execution.
- Backup/export wire formats.
- UI, DI containers and logging backends.
- Version graph/DAG without a concrete use case.
