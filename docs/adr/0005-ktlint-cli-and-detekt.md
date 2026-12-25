# ADR 0005: ktlint CLI owns formatting; Detekt owns semantic analysis

- Status: accepted
- Date: 2026-12-25

## Context

The build applied an embedded Gradle Kotlin formatter plugin to every subproject, while Detekt
was configured separately and the root `detekt.yml` was never wired to the KMP source sets. That
left two overlapping formatting paths and a Detekt task that analyzed no sources.

## Decision

- Remove the embedded formatter plugin completely (plugin, version catalog entry, configuration
  and task references).
- Use the standalone pinned ktlint CLI (`mise.toml`) as the sole formatter and formatting gate.
  `scripts/ktlint-lint.py` discovers tracked and untracked `*.kt` / `*.kts` files via git,
  excludes ignored build output, supports `--format`, and fails closed with `--require` when
  ktlint is missing.
- `.editorconfig` is the single layout authority: `max_line_length = 100`, `ktlint_official`
  style, and the unused-import rule enabled.
- Detekt owns semantic and static analysis only (correctness, complexity, naming, exceptions,
  performance, coroutines, selected style). The shared `detekt.yml` is wired explicitly to every
  subproject. `detektAll` is derived from the registered Detekt source-set tasks of the
  production modules (`:sync-contract` and `:sync-engine`), so test infrastructure and examples
  are not part of that gate and new source sets are picked up automatically. Formatting rules
  such as line length, wildcard imports and trailing whitespace are owned by ktlint and disabled
  in Detekt.
- Detekt findings are fixed rather than baselined. Broad catches at port boundaries are named
  `expected*` to state that the catch is intentional; the cleanup path in `PushPhase` no longer
  throws from `finally`.
- Stable entry points: `./gradlew ktlintCheck`, `./gradlew ktlintFormat`, `./gradlew detektAll`
  (and `just tests::ktlint-check`, `just tests::ktlint-format`, `just tests::detekt`).
- CI runs the quality checks in one `static-checks` lane; test and build lanes do not repeat them.

## Consequences

- A formatting violation fails `ktlintCheck` and is fixed by `ktlintFormat`; Detekt never rewrites
  layout, so the two tools cannot oscillate.
- Missing ktlint in CI fails the lane instead of silently skipping the check.
- Local and CI runs share one tool version pin in `mise.toml`.
