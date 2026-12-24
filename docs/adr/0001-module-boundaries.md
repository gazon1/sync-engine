# ADR 0001: Keep synchronization contracts, orchestration, and adapters separate

- Status: Accepted
- Date: 2026-12-24 (clarified by ADR 0002)

## Decision

Use exactly two production modules:

- :sync-contract: application-neutral API and ports.
- :sync-engine: platform-independent orchestration, depending on the contract.

Concrete database and transport adapters stay outside the core. SingularityApp's existing :core-database implements persistence ports using the existing Room database; :shared composes the engine and owns application/transport adapters.

Reusable deterministic fakes and scenarios live in the two modules' commonTest source sets. They are not a third production module. Do not add :sync-room or a Supabase adapter module for the initial extraction.

Targets are Android and JVM only. No iOS or other native targets.

## Consequences

- Core modules cannot import Room, Supabase, Koin, Android APIs, or SingularityApp packages.
- Consumer provides persistence, transport, clocks, event application and app-specific mapping.
- Extraction preserves cursor, retry, tombstone, profile and outbox semantics.
- Maven publication and public API stability are deferred until an independent consumer validates the contract.
- Normative types and guarantees are specified in [ADR 0002](0002-sync-contract.md) and [the contract specification](../spec/sync-contract.md).
