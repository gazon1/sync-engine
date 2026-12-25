# ADR 0001: Keep synchronization contracts, orchestration, and adapters separate

- Status: Accepted
- Date: 2026-12-24 (clarified by ADR 0002)

## Decision

Use exactly two production modules:

- :sync-contract: application-neutral API and ports.
- :sync-engine: platform-independent orchestration, depending on the contract.

Concrete database and transport adapters stay outside the core. SingularityApp's existing :core-database implements persistence ports using the existing Room database; :shared composes the engine and owns application/transport adapters.

Reusable deterministic fakes and scenarios live in the two modules' commonTest source sets. They are not a third production module. Do not add :sync-room or a Supabase adapter module for the initial extraction.

The testkit scaffold that the contract specification described as temporary is removed: there is no test-support artifact, and the reusable helpers of the engine tests live in the commonTest source set of the two production modules, where they are neither published nor visible to a consumer.

The proof that the library is reusable outside the source application is an independent consumer: a Gradle build outside the root project (samples/local-consumer) that resolves the published artifacts from a local staging repository without a project dependency, implements the ports itself and runs one deterministic end-to-end scenario.

Targets are Android and JVM only. No iOS or other native targets.

## Consequences

- Core modules cannot import Room, Supabase, Koin, Android APIs, or SingularityApp packages.
- Consumer provides persistence, transport, clocks, event application and app-specific mapping.
- Extraction preserves cursor, retry, tombstone, profile and outbox semantics.
- Maven publication and public API stability are deferred until an independent consumer validates the contract.
- The public API is validated against a committed binary API baseline; the API stays pre-stable and a published version is a distribution coordinate, not a compatibility promise.
- Normative types and guarantees are specified in [ADR 0002](0002-sync-contract.md) and [the contract specification](../spec/sync-contract.md).
