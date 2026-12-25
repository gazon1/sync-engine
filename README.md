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
The latest published release is **v0.2.0**.

```kotlin
dependencies {
    implementation("com.github.gazon1.sync-engine:sync-contract:v0.2.0")
    implementation("com.github.gazon1.sync-engine:sync-engine:v0.2.0")
}
```
<!-- sync-engine:current-release:end -->
