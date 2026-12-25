# ADR 0002: Define a transport-neutral synchronization contract

- Status: Accepted for the first extraction
- Date: 2026-12-24
- Related: [sync-contract specification](../spec/sync-contract.md), [SingularityApp #3744](https://github.com/gazon1/sing/issues/3744), [SingularityApp #3747](https://github.com/gazon1/sing/issues/3747)

## Context

SingularityApp's sync implementation contains reusable orchestration but is coupled to app documents, Room, Supabase, authentication and profile lifecycle. Copying modules wholesale preserves accidental dependencies; rewriting risks changing delivery, cursor, shadow and lifecycle behavior.

## Decision

Define exactly two production modules: :sync-contract (application-neutral immutable types and suspend ports) and :sync-engine (orchestration depending on contract and coroutines). The contract has no Flow dependency and exposes no JSON-library element types.

The consumer provides storage, transport, event application, scope selection, clocks, HLC persistence and diagnostics. SingularityApp's existing :core-database remains the Room adapter; :shared owns application/transport composition. No second database or adapter module is introduced during first extraction. Reusable deterministic fakes/scenarios live in commonTest, not a third production module.

Behavioral decisions:
- Scope is local persistence partition; server identity comes from authenticated transport session.
- Missing field differs from explicit null; values use recursive lossless algebra.
- Push outcomes are per patch: accepted, conflict, terminal rejection, retryable failure, ambiguous delivery.
- Enqueue + shadow marker is one atomic operation joining consumer UnitOfWork.
- Pull is Fetch -> Validate -> Apply -> Commit. Apply and cursor commit are separate; replay after crash is idempotent and both validate same scope incarnation lease.
- Push and pull transport requests, outbox claim/release, dead-letter shelving, push settlement and cursor commit carry the captured scope incarnation lease; storage atomically rejects stale lease mutations and transport binds it to the authenticated session so old cycles cannot mutate a recreated scope.
- Stale in-flight response cannot confirm newer shadow.
- Wall clock is for persisted timestamps/HLC; monotonic clock is for elapsed duration.
- No blanket stop-on-first-retry or generic dependency graph.

Detailed normative signatures, guarantees, source mapping and tests live in the specification. Any change requires explicit ADR/spec update before implementation.
