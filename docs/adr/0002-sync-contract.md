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
- Scope is local persistence partition; server identity comes from authenticated transport session. A push cycle for the active profile includes pending same-owner account-scope records in one batch, excludes other owners and non-account profiles, and preserves each outbox record's original scope through settlement, retry, dead-letter and release.
- Missing field differs from explicit null; values use recursive lossless algebra. Number.raw uses the canonical decimal grammar and never converts through floating-point or precision-losing parsing.
- Push outcomes are per patch: accepted, conflict, terminal rejection, retryable failure, ambiguous delivery. Mixed-scope batches settle each outcome in its record's original shadow/outbox/dead-letter partition.
- Enqueue + shadow marker is one atomic operation joining consumer UnitOfWork.
- Pull is Fetch -> Validate -> Apply -> Commit. Apply and cursor commit are separate; replay after crash is idempotent and both validate same scope incarnation lease.
- Pull classification and cursor policy: the engine classifies every pulled event as applied, superseded, safe skip, transient failure, unsupported, corrupt or scope gone, and asks one exhaustive policy table what the cursor does with the event and how the event is counted. The table is the only place that decides, so an outcome cannot be added in one place and forgotten in another, and a classification without a policy does not compile.
- The confirmed shadow state follows the server: after an applied inbound event the pull confirms the confirmed version and the confirmed fields of that document through the storage port, under the captured lease. The confirmation writes the confirmed state only, inserts a missing shadow, preserves the in-flight marker and the in-flight fields, refuses to overwrite a newer confirmed version and writes nothing when the scope is gone. It is the only writer of the confirmed state of an inbound document, so there is one source of truth.
- Cursor commit granularity: the pull commits the cursor of a page once every event of that page is safe, and holds the cursor at the boundary of the last committed page when an event is unsafe. The source application commits one position at the end of the cycle. The difference is the replay cost and not the safety: both hold the cursor before the unsafe event, both keep apply and commit separate, and the crash window of the per-page commit is the narrower one. Holding the cursor immediately before an unsafe event would need a position per event, and the contract forbids a cursor that the engine derives from the content of an event.
- Pull page/cursor semantics: null nextCursor means no cursor advancement; empty terminal page may complete without write; non-empty page or hasMore=true requires advancing cursor; invalid pages and maxPages exhaustion with hasMore=true are HELD, never COMMITTED; commit failure classifies stale lease only through the captured lease check.
- Validation ownership is split: contract checks structural values/identifiers, transport adapter decodes wire format and session, engine checks page/cursor invariants and safe progression, and SyncEventApplier owns application-specific validation and business rules; no separate validator port.
- Push and pull transport requests, outbox claim/release, dead-letter shelving, push settlement and cursor commit carry the captured scope incarnation lease. Lease equality is value-based for the same immutable incarnation token (not reference identity), remains opaque and non-authorizing; the push lease guards the active profile and included same-owner account scope, storage atomically rejects stale lease mutations and preserves per-record scope, and transport binds the lease to the authenticated session so old cycles cannot mutate a recreated scope.
- Stale in-flight response cannot confirm or clear newer shadow state: compare uses the original record scope, matching outbox document identity and exact expected marker; missing outbox/shadow/marker or mismatch skips that outcome without mutating retry/dead-letter state. The expected marker is a named type, not a bare string, because the operation identity that keys the settlement maps and the marker the shadow must carry are different concepts. The marker of a claimed patch is always that patch's id — the engine builds `SyncInFlightMarker(patchId)`, matching Sing's `in_flight_patch_id = :patchId` guard; the adapter stores the claimed patch id in the shadow's in-flight marker and the settlement compares exactly those two values. The marker type is public and publicly constructible, so it guarantees nothing about its own value; that guarantee belongs to the engine's construction, and the adapter remains responsible for comparing the supplied marker against the stored one rather than trusting it.
- The request cursor and the page cursor never share a meaning: a null request cursor is the adapter's initial position (Sing's `last_lsn = 0`), while a null `nextCursor` means the page advances nothing.
- Diagnostics are observational: ordinary observer Exception is isolated, fatal Error propagates, correlation ids are opaque/scope-safe and payload-free; diagnostics never carry credentials or personal data.
- Wall clock is for persisted timestamps/HLC; monotonic clock is for elapsed duration.
- No blanket stop-on-first-retry or generic dependency graph.

Detailed normative signatures, guarantees, source mapping and tests live in the specification. Any change requires explicit ADR/spec update before implementation.
