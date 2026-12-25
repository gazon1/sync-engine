# Contributing

Thanks for helping improve Sync Engine.

## Before changing code

1. Read [the architecture overview](docs/architecture/overview.md) and [behavioral invariants](docs/architecture/invariants.md).
2. Check the relevant issue and existing ADRs.
3. Keep changes within the module boundaries described in ADR 0001.
4. Add deterministic tests for behavior changes, especially ordering, retries, cancellation, concurrency, and recovery.

## Build and checks

Use JDK 21 and the checked-in Gradle Wrapper.

```bash
./gradlew build
./gradlew check
./gradlew spotlessCheck detekt
```

Apply formatting with `./gradlew spotlessApply`.

## Pull requests

- Keep a PR focused and explain the behavior it changes.
- State which invariants are affected and how they are tested.
- Do not introduce application-specific models, credentials, DI, network clients, or Room dependencies into `:sync-contract` or `:sync-engine`.
- Do not claim a test was run unless it was actually run.
- Avoid unrelated dependency and formatting changes.

## Commit messages

Commit messages follow [Conventional Commits](https://www.conventionalcommits.org/), because
`semantic-release` calculates the released version from them:

| Prefix | Release |
| --- | --- |
| `feat:` | minor |
| `fix:` / `perf:` | patch |
| `feat!:` or a `BREAKING CHANGE:` footer | major |
| `docs:`, `chore:`, `ci:`, `revert:` | no release |

The commit messages and the pull request title are checked by `commitlint` in CI. The full
release policy, the baseline-tag migration and the recovery path are documented in
[docs/releasing.md](docs/releasing.md).

## Scope

The supported targets are Android and JVM. Do not add Kotlin/Native, iOS, JS, or Wasm targets without a separate architectural decision.
