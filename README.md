# Sync Engine

Reusable Kotlin Multiplatform synchronization engine for **Android and JVM**.

> **Status: foundation in progress.** This repository currently contains project structure and build infrastructure. It is not yet a production-ready synchronization library. Public contracts and runtime behavior will be introduced incrementally, with tests and documented invariants.

## Goals

- Extract reusable synchronization mechanics from SingularityApp without importing application-specific behavior.
- Keep the core portable across Android and JVM.
- Make synchronization outcomes, retries, ordering, and recovery observable and testable.
- Preserve existing behavior during extraction; do not redesign the synchronization algorithm as part of a mechanical move.

## Modules

| Module | Responsibility |
| --- | --- |
| `:sync-contract` | Public types and ports: transport, persistence, clock, outcomes, and policy boundaries. No Android, Room, networking client, DI, or application models. |
| `:sync-engine` | Platform-independent orchestration and synchronization state machine. Depends on the contract, not on a concrete database or transport. |
| `:sync-testkit` | Deterministic fakes and reusable contract/concurrency test scenarios for consumers. |
| `:examples` | Small JVM usage examples, separate from production modules. |
| `:docs` | Aggregated API documentation and architecture material. |

A Room adapter is intentionally **not** part of the initial foundation. It will be added as a separate `:sync-room` module when its adapter contract and supported Room runtime variants are defined. Core modules must not depend on Room.

## Architecture

The intended processing boundary is:

```text
Fetch -> Validate -> Apply -> Commit
```

The cursor advances only after the corresponding remote changes have been safely applied. Fetching remote data and mutating local state are separate operations.

See [architecture overview](docs/architecture/overview.md), [behavioral invariants](docs/architecture/invariants.md), and [ADR 0001](docs/adr/0001-module-boundaries.md).

## Build

Requirements: JDK 21. The Gradle Wrapper pins Gradle 9.8.2 and verifies its distribution checksum.

```bash
./gradlew build
./gradlew check
./gradlew spotlessCheck detekt
./gradlew koverXmlReport koverHtmlReport
```

Format Kotlin and Gradle Kotlin DSL with `./gradlew spotlessApply`.

## Supported targets

- Android library
- JVM

No iOS, Kotlin/Native, JS, or Wasm targets are configured.

## Compatibility and releases

The API is not stable yet. Semantic versioning and Maven Central publication will be enabled after the public contract has been exercised by an independent consumer.
