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

There are exactly two production artifacts. There is no test-support artifact: reusable fakes
and deterministic scenarios live in the `commonTest` source sets of the two production
modules, where they are neither published nor visible to a consumer. Concrete persistence and
transport adapters live in consumer applications; core modules must not depend on Room.

The repository additionally carries two **fixtures that are not modules of the library**:

| Fixture | Purpose |
| --- | --- |
| `samples/local-consumer` | An independent consumer: a separate Gradle build outside the root project that resolves the published artifacts and runs one deterministic end-to-end scenario with its own ports. |
| `samples/jitpack-consumer` | The verification of an already published release from clean external JitPack consumers. |

## Architecture

The processing pipeline is:

```text
Fetch -> Validate -> Apply -> Commit
```

The cursor advances only after the corresponding remote changes have been safely applied. Fetching remote data and mutating local state are separate operations. Validation ownership and page/cursor safety are defined in the contract specification.

See [contract specification](docs/spec/sync-contract.md), [architecture overview](docs/architecture/overview.md), [behavioral invariants](docs/architecture/invariants.md), [ADR 0001](docs/adr/0001-module-boundaries.md), and [ADR 0002](docs/adr/0002-sync-contract.md).

A consumer implements the ports of the contract and gets the orchestration of the engine. The
[consumer guide](docs/consumer-guide.md) describes the ports, the required atomicity and
liveness, the guarantees and the limitations; the
[API governance](docs/api-governance.md) states the pre-stable policy and the validation of
the public API. The [source-test traceability matrix](docs/architecture/source-test-traceability.md)
records where every regression scenario of the source application lives now.

## Build

Requirements: JDK 21 and [mise](https://mise.jdx.dev/) for the pinned CLI tools (`ktlint`, Pkl, `actionlint`, ShellCheck, `yamllint`, Node).
The Gradle Wrapper pins Gradle 9.8.2 and verifies its distribution checksum.

```bash
mise install
just --list
./gradlew build
./gradlew check
./gradlew detektAll
python3 scripts/ktlint-lint.py --require
./gradlew :koverXmlReport :koverHtmlReport :koverVerify
./gradlew checkKotlinAbi                    # the public API matches the committed baseline
scripts/test-local-consumer.sh              # the independent consumer resolves the artifacts
```

The public API of the two production modules is validated against a committed binary API
baseline (`sync-contract/api/jvm/sync-contract.api`, `sync-engine/api/jvm/sync-engine.api`).
An intentional API change updates the baseline with
`./gradlew :sync-contract:updateKotlinAbi :sync-engine:updateKotlinAbi`.

Coverage is aggregated only for the production modules (`:sync-contract` and `:sync-engine`).

Format Kotlin and Gradle Kotlin DSL with `python3 scripts/ktlint-lint.py --format` (or `./gradlew ktlintFormat`).
The recipes of the repository live in the `justfile` and in the modules under `.just/`; `just --list`
shows them all. Run `just check` to run the local equivalent of the CI verification lanes.

GitHub Actions workflows are generated from Pkl sources under `.github/pkl/`; edit the source and run `just workflows`.
See [workflow sources](docs/architecture/workflow-sources.md).

## Supported targets

- Android library
- JVM

No iOS, Kotlin/Native, JS, or Wasm targets are configured.

## Compatibility and releases

The API of Sync Engine is **pre-stable**. A published version is a distribution coordinate, not a
promise of API stability: versions below `1.0.0` carry no compatibility guarantee, and the
`1.0.0` version number alone does not declare the API stable. API governance and the
compatibility promise are a separate decision (see
[issue #10](https://github.com/gazon1/sync-engine/issues/10)).

Release automation is owned by `semantic-release`; see [docs/releasing.md](docs/releasing.md)
for the release policy, the baseline-tag migration and the recovery path, and
[docs/ci.md](docs/ci.md) for the CI pipeline.

## Installation

The two production artifacts are distributed through [JitPack](https://jitpack.io/) as ordinary
Gradle dependencies. The coordinates below are published by the release pipeline, and every
published tag is verified from clean JVM and Android consumers before the release is announced.
The JitPack build of a release is public at
`https://jitpack.io/com/github/gazon1/sync-engine/<tag>/build.log`. The repository setup is:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

The dependency coordinates of the two published modules are:

| Module | Coordinate |
| --- | --- |
| `:sync-contract` | `com.github.gazon1.sync-engine:sync-contract:<tag>` |
| `:sync-engine` | `com.github.gazon1.sync-engine:sync-engine:<tag>` |

`<tag>` is the Git tag of a release (`vX.Y.Z`). The Kotlin Multiplatform metadata selects the
variant: a JVM consumer resolves `sync-contract-jvm` and `sync-engine-jvm` (jars), an Android
consumer resolves `sync-contract-android` and `sync-engine-android` (AARs). `:sync-engine`
depends on `:sync-contract`, so only `:sync-engine` has to be declared explicitly.

<!-- sync-engine:current-release:start -->
The latest published release is **v1.0.0**.

```kotlin
dependencies {
    implementation("com.github.gazon1.sync-engine:sync-contract:v1.0.0")
    implementation("com.github.gazon1.sync-engine:sync-engine:v1.0.0")
}
```
<!-- sync-engine:current-release:end -->
