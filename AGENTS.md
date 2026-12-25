# Instructions for coding agents

## Project boundaries

- This is a reusable Kotlin Multiplatform library for Android and JVM only.
- Read `docs/architecture/overview.md`, `docs/architecture/invariants.md`, and the relevant ADR before changing architecture.
- Keep `:sync-contract` independent of Android, Room, networking clients, dependency injection, and application models.
- Keep `:sync-engine` platform-independent; concrete persistence and transport adapters belong outside it.
- Reusable deterministic fakes and scenarios live in `commonTest`, not in a production module.
- There are exactly two production modules. There is no test-support artifact, no `:sync-room` and no Supabase adapter module.
- Do not add iOS, Kotlin/Native, JS, or Wasm targets.
- Do not add a module or abstraction without a concrete consumer and a clear boundary.
- The consumer-facing contract is documented in `docs/consumer-guide.md`; keep it correct when a port, a guarantee or a reason code changes.

## Behavioral invariants

- Remote fetch and local apply are separate phases.
- A synchronization cursor may advance only after the associated changes have been safely applied.
- Retries preserve operation identity and ordering.
- Partial batch outcomes remain distinguishable from ambiguous delivery and definitive rejection.
- In-flight local mutations must not be overwritten by stale synchronization responses.
- Scope isolation is explicit and covered by tests.
- Cancellation and restart/recovery behavior are deterministic and tested.

## Engineering

- Use JDK 21 and the checked-in Gradle Wrapper; external CLI tool pins live in `mise.toml`.
- Follow Kotlin coding conventions and `.editorconfig`. ktlint CLI owns formatting; Detekt owns semantic analysis.
- Prefer `kotlin.test` and deterministic fakes; avoid wall-clock sleeps in concurrency tests.
- Add tests with every behavior change.
- Keep `docs/architecture/source-test-traceability.md` truthful: a scenario of the source application that moves into this repository needs its disposition and its test updated.
- The public API is validated by the committed binary API baseline (`sync-*/api/jvm/*.api`). After an intentional API change run `./gradlew :sync-contract:updateKotlinAbi :sync-engine:updateKotlinAbi`; an accidental baseline change is a defect of the change.
- The independent consumer of `samples/local-consumer` proves that the library is usable outside this repository: `scripts/test-local-consumer.sh`.
- Run `just check` (or `./gradlew build check`, `./gradlew detektAll`, `python3 scripts/ktlint-lint.py --require`, the workflow checks `python3 scripts/pkl-workflows.py check`, `python3 scripts/pkl-workflows.py test`, `python3 scripts/check-action-pins.py`, and the release policy `scripts/test-release-policy.sh`) when possible and report checks not run.
- Do not commit or push changes automatically.
