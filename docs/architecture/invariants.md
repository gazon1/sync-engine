# Behavioral invariants

These are design constraints, not optional implementation preferences. Any change that affects one must identify the impact and add a deterministic test.

## Apply and cursor safety

1. Fetching remote data must not mutate local application state.
2. The cursor/checkpoint advances only after the corresponding batch has been safely applied.
3. If validation or apply fails, the cursor remains at the last safely committed position.
4. If local entity changes and sync metadata must be atomic for a consumer, the persistence port must expose that transaction boundary explicitly.

## Identity and delivery

5. Retrying an operation preserves its stable identity.
6. Ambiguous delivery is distinct from definitive rejection. A timeout after sending is not proof that the remote side rejected the operation.
7. Partial batch results are represented per operation; a batch-level success must not hide individual failures.
8. Coalescing may combine equivalent pending work only when it preserves the externally observable result and operation identity requirements.

## Ordering and concurrency

9. Ordered work stops at the first result that requires retry when later work depends on it.
10. A stale in-flight response must not overwrite a newer local mutation.
11. Cancellation must not be reported as successful commit.
12. Scope/profile isolation is explicit: work from one scope must never be applied to another.

## Recovery and observability

13. Restart/recovery behavior is deterministic and tested at phase boundaries.
14. Terminal failure and retry-budget exhaustion remain distinguishable from transient retry.
15. Diagnostics expose outcomes and provenance without logging credentials or sensitive payloads.

## Compatibility

16. Extraction from SingularityApp is behavior-preserving. Protocol formats, persisted state, migration behavior, and existing lifecycle semantics are not changed merely to make the library API cleaner.
17. JSON and Protobuf paths must continue to satisfy the same behavioral scenarios when both are used by a consumer.
