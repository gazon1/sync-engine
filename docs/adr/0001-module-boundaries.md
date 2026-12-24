# ADR 0001: Keep synchronization contracts, orchestration, and adapters separate

- Status: Accepted
- Date: 2026-12-24

## Context

The synchronization implementation is being extracted from SingularityApp into a reusable Kotlin Multiplatform library. The application currently owns important persistence, protocol, profile lifecycle, and scheduling semantics. A direct copy of application modules would preserve accidental dependencies and make the extracted engine difficult to reuse.

## Decision

Use three initial library modules:

- `:sync-contract`: application-neutral API and ports.
- `:sync-engine`: platform-independent orchestration, depending on the contract.
- `:sync-testkit`: deterministic test support for implementations and consumers.

Keep concrete Room/database and transport adapters outside the core. Add `:sync-room` only when the persistence contract and supported Room variants are defined by a real integration requirement.

The supported targets are Android and JVM. No iOS or other native targets are included in this repository's initial scope.

## Consequences

- Core modules cannot import Room, Supabase, Koin, Android framework APIs, or SingularityApp packages.
- The consumer provides persistence, transport, clock, and application-specific mapping.
- The first extraction must preserve existing semantics; API design cannot silently change cursor, retry, tombstone, profile, or outbox behavior.
- Public API stability and Maven Central publication are deferred until an independent consumer validates the contract.
