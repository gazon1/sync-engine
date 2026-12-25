# Sync Engine

Reusable Kotlin Multiplatform synchronization engine for **Android and JVM**.

> **Status: implementation foundation.** This repository contains the implemented public contract and synchronization engine with deterministic tests, but it is not yet a production-ready synchronization library and its API is not stable. Concrete persistence, transport and application-specific adapters remain consumer responsibilities.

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
| `:examples` | Small JVM usage examples, separate from production modules. |
| `:docs` | Aggregated API documentation and architecture material. |

Reusable fakes and deterministic scenarios live in `commonTest` source sets of the two production modules, not in a separate production module. Concrete persistence and transport adapters live in consumer applications; core modules must not depend on Room.

## Architecture

The processing pipeline is:

```text
Fetch -> Validate -> Apply -> Commit
```

The cursor advances only after the corresponding remote changes have been safely applied. Fetching remote data and mutating local state are separate operations. Validation ownership and page/cursor safety are defined in the contract specification.

See [contract specification](docs/spec/sync-contract.md), [architecture overview](docs/architecture/overview.md), [behavioral invariants](docs/architecture/invariants.md), [ADR 0001](docs/adr/0001-module-boundaries.md), and [ADR 0002](docs/adr/0002-sync-contract.md).

## Build

Requirements: JDK 21 and [mise](https://mise.jdx.dev/) for the pinned CLI tools (`ktlint`, Pkl, `actionlint`, ShellCheck, `yamllint`).
The Gradle Wrapper pins Gradle 9.8.2 and verifies its distribution checksum.

```bash
mise install
./gradlew build
./gradlew check
./gradlew detektAll
python3 scripts/ktlint-lint.py --require
./gradlew :koverXmlReport :koverHtmlReport :koverVerify
```

Coverage is aggregated only for the production modules (`:sync-contract` and `:sync-engine`).

Format Kotlin and Gradle Kotlin DSL with `python3 scripts/ktlint-lint.py --format` (or `./gradlew ktlintFormat`).
Run `make check` to run the local equivalent of the CI verification lanes.

GitHub Actions workflows are generated from Pkl sources under `.github/pkl/`; edit the source and run `make workflows`.
See [workflow sources](docs/architecture/workflow-sources.md).

## Supported targets

- Android library
- JVM

No iOS, Kotlin/Native, JS, or Wasm targets are configured.

## Compatibility and releases

The API is not stable yet. Semantic versioning and Maven Central publication will be enabled after the public contract has been exercised by an independent consumer.
