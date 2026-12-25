# Contributing

Thanks for helping improve Sync Engine.

## Before changing code

1. Read [the architecture overview](docs/architecture/overview.md) and [behavioral invariants](docs/architecture/invariants.md).
2. Check the relevant issue and existing ADRs.
3. Keep changes within the module boundaries described in ADR 0001.
4. Add deterministic tests for behavior changes, especially ordering, retries, cancellation, concurrency, and recovery.

## Build and checks

Use JDK 21, the checked-in Gradle Wrapper, and the pinned CLI tools from `mise.toml`.

```bash
mise install
./gradlew build
./gradlew check
./gradlew detektAll
python3 scripts/ktlint-lint.py --require
```

Apply formatting with `python3 scripts/ktlint-lint.py --format` (or `./gradlew ktlintFormat`).
Run `make check` for the full local verification set, including workflow parity and contract tests.
When changing GitHub Actions, edit the Pkl source under `.github/pkl/workflows/` and run `make workflows`,
`make workflows-check` and `make workflows-test`.

## Pull requests

- Keep a PR focused and explain the behavior it changes.
- State which invariants are affected and how they are tested.
- Do not introduce application-specific models, credentials, DI, network clients, or Room dependencies into `:sync-contract` or `:sync-engine`.
- Do not claim a test was run unless it was actually run.
- Avoid unrelated dependency and formatting changes.

## Scope

The supported targets are Android and JVM. Do not add Kotlin/Native, iOS, JS, or Wasm targets without a separate architectural decision.
