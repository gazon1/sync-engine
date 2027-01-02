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
8. The confirmed shadow state follows the server: an applied inbound document confirms its confirmed version and fields through the storage port, under the captured lease. A superseded event confirms too - its state is already in the local state, and the confirmation may be exactly what a crash between the apply and the confirmation lost, so the redelivery of such an event completes the confirmation. The confirmation writes the confirmed state only - it inserts a missing shadow, preserves the in-flight marker and the in-flight fields, never overwrites a newer confirmed version and never writes to a scope that is gone. A deleted event and an event without a document confirm nothing, and a safe skip confirms nothing.

## Identity and delivery

9. Scope identifies a local persistence partition, not server authorization. Server identity comes from the authenticated transport session. A push cycle may include pending same-owner account-scope records with active-profile records in one combined batch; other owners and non-account profiles are excluded, and each record's `SyncOutboxRecord.scope` remains authoritative and unchanged through claim, settlement, retry, dead-letter and release.
10. Retry preserves stable operation identity and the record's original scope.
11. Ambiguous delivery differs from definitive rejection; timeout after send is not proof of rejection.
12. Partial batch results are per operation and independent across scopes; batch success or failure cannot hide individual failures or mix shadow, outbox, dead-letter or claim partitions.
13. Missing, duplicate or unknown patch results are protocol failures, never success.
14. A stale in-flight response cannot overwrite or confirm a newer local mutation in any shadow scope. Settlement identifies the shadow by original record scope, matching outbox document type/id and exact expected in-flight marker; a missing outbox record, shadow or marker, or a mismatch, skips the outcome without modifying shadow, outbox, attempt or dead-letter state.

## Transactions and ordering

15. Local entity mutation, outbox enqueue and shadow marker share the consumer UnitOfWork transaction.
16. Enqueue plus shadow marker is one atomic storage operation.
17. Ordered work stops at retry only when later work explicitly depends on it. No blanket stop-on-first-retry.
18. Cancellation is not successful commit and must not lose claimed work.
19. Old-incarnation work cannot mutate a recreated scope; outbox claim/release, dead-letter shelving and push settlement validate the captured lease atomically at storage for the active profile and included same-owner account scope, event application validates it atomically in the consumer event-applier transaction, and fetch and cursor commit reject stale leases. Lease comparison is value-based for the same immutable incarnation token. Stale release cannot clear claims of a new incarnation.
20. Concurrent triggers on the same engine instance are supported and coalesce into at most one follow-up cycle. The single-flight guarantee is instance-local: it does not serialize two engine instances, two coordinators or two processes that write the same storage. A consumer routes every trigger through one shared engine instance per persistence context.
21. The pending trigger of the active scope must not be lost by a late registration of an outdated scope. The scoped requests are ordered by a sequence number that is allocated when the request enters the coordinator, before the scope is resolved, so the order of the requests is the order in which they entered the coordinator and not the order in which their resolutions finished. A request whose resolution is processed after a newer request was processed is outdated and is dropped without touching the pending work and without running a cycle of a scope that is gone. A request that resolved no active scope advances the order of the processed requests, drops the pending scoped work of the older requests and runs no cycle, so that an older request cannot restore the pending scope that is gone. A cycle that is already running is not cancelled by it; only the work that waits for the runner is dropped. The invalidation also covers the work that the running cycle has already taken: the failure of that cycle does not restore it, so the invalidated scope does not run a cycle afterwards. The invalidation concerns the scoped requests only; the scope-less request cycle of the coordinator carries no sequence number of its own and survives it.
22. The scope incarnation lease expresses the incarnation and the liveness of a scope only. It is not a writer-ownership or fencing token, and it does not decide which writer may mutate the storage. Every protected mutation still validates the captured lease atomically at the mutation boundary. Multi-writer or multi-process access to the same storage needs a separate storage-level mechanism that this library does not provide.
23. The resolution of the scope runs without any internal lock of the coordinator. A suspending, slow or failing scope provider can neither block the running cycle nor hold back the requests that follow it. An exception of the resolver propagates to the caller unchanged, and a request that is cancelled before it registers leaves no ticket behind and does not advance the order of the processed requests. The order of the requests is therefore the order of their entry into the coordinator, not the order of the completion of their resolutions.

## Recovery and observability

24. Restart/recovery is deterministic and tested at phase boundaries.
25. Retry-budget exhaustion, terminal rejection and unreadable inbound remain distinct.
26. Diagnostics expose outcomes/provenance without credentials, owner/profile identifiers, document ids, payloads or sensitive personal data; correlation ids are opaque and scope-safe. Ordinary observer `Exception` is isolated and cannot change results or mask failures; fatal `Error` propagates.
27. Wall clock is for persisted timestamps/HLC; monotonic clock is for elapsed duration/deadlines.

## Compatibility

28. Extraction is behavior-preserving. Protocol formats, persisted state, migration behavior and lifecycle semantics do not change merely to make the API cleaner.
29. JSON and Protobuf paths satisfy the same behavioral scenarios when both are used.
30. `SyncValue.Number.raw` preserves exact text and is validated by the canonical decimal grammar without floating-point or precision-losing conversion.
