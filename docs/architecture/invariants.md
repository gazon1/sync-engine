# Behavioral invariants

These are design constraints, not optional preferences. Any change affecting one must identify the impact and add a deterministic test.

## Apply and cursor safety

1. Fetching remote data must not mutate local application state.
2. Validation ownership is split: contract checks structural values/identifiers, transport adapter decodes wire format and authenticated session, engine checks page/cursor structural invariants and safe progression, and SyncEventApplier owns application-specific supportability/business rules. Events are validated and applied in server order.
3. Cursor advances only after every event covered by the proposed cursor has a safe outcome. A non-empty page or `hasMore == true` requires an advancing cursor before apply/commit; invalid page/cursor combinations return `HELD` with stable reason without apply, commit or refetch; an empty final page without progress completes without writing the cursor; reaching `maxPages` while `hasMore == true` is `HELD` and never `COMMITTED`.
4. Apply and cursor commit are separate; do not claim a page-wide transaction across handlers and cursor persistence.
5. Crash after apply and before commit causes replay; replay must be idempotent.
6. Apply and cursor commit use the same captured scope-incarnation/liveness lease; event application checks the lease atomically in the same transaction or atomic boundary as the event mutation, without a page-wide transaction. Lease equality is value-based for the same immutable incarnation token, not reference identity; commit failure classifies stale lease only via the captured lease check.
7. Corrupt, unsupported, retryable or scope-gone outcomes hold cursor; never skip an unsafe event.

## Identity and delivery

8. Scope identifies a local persistence partition, not server authorization. Server identity comes from the authenticated transport session. A push cycle may include pending same-owner account-scope records with active-profile records in one combined batch; other owners and non-account profiles are excluded, and each record's `SyncOutboxRecord.scope` remains authoritative and unchanged through claim, settlement, retry, dead-letter and release.
9. Retry preserves stable operation identity and the record's original scope.
10. Ambiguous delivery differs from definitive rejection; timeout after send is not proof of rejection.
11. Partial batch results are per operation and independent across scopes; batch success or failure cannot hide individual failures or mix shadow, outbox, dead-letter or claim partitions.
12. Missing, duplicate or unknown patch results are protocol failures, never success.
13. A stale in-flight response cannot overwrite or confirm a newer local mutation in any shadow scope. Settlement identifies the shadow by original record scope, matching outbox document type/id and exact expected in-flight marker; a missing outbox record, shadow or marker, or a mismatch, skips the outcome without modifying shadow, outbox, attempt or dead-letter state.

## Transactions and ordering

14. Local entity mutation, outbox enqueue and shadow marker share the consumer UnitOfWork transaction.
15. Enqueue plus shadow marker is one atomic storage operation.
16. Ordered work stops at retry only when later work explicitly depends on it. No blanket stop-on-first-retry.
17. Cancellation is not successful commit and must not lose claimed work.
18. Old-incarnation work cannot mutate a recreated scope; outbox claim/release, dead-letter shelving and push settlement validate the captured lease atomically at storage for the active profile and included same-owner account scope, event application validates it atomically in the consumer event-applier transaction, and fetch and cursor commit reject stale leases. Lease comparison is value-based for the same immutable incarnation token. Stale release cannot clear claims of a new incarnation.

## Recovery and observability

19. Restart/recovery is deterministic and tested at phase boundaries.
20. Retry-budget exhaustion, terminal rejection and unreadable inbound remain distinct.
21. Diagnostics expose outcomes/provenance without credentials, owner/profile identifiers, document ids, payloads or sensitive personal data; correlation ids are opaque and scope-safe. Ordinary observer `Exception` is isolated and cannot change results or mask failures; fatal `Error` propagates.
22. Wall clock is for persisted timestamps/HLC; monotonic clock is for elapsed duration/deadlines.

## Compatibility

23. Extraction is behavior-preserving. Protocol formats, persisted state, migration behavior and lifecycle semantics do not change merely to make the API cleaner.
24. JSON and Protobuf paths satisfy the same behavioral scenarios when both are used.
25. `SyncValue.Number.raw` preserves exact text and is validated by the canonical decimal grammar without floating-point or precision-losing conversion.
