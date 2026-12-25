## What changed?

<!-- Describe the behavior or infrastructure change. -->

## Why?

<!-- Link the issue and explain the problem this solves. -->

## Invariants and boundaries

- [ ] Public API changes are documented.
- [ ] Module dependency boundaries are preserved.
- [ ] Cursor advancement still happens only after safe apply.
- [ ] Retry identity, ordering, and partial outcomes are preserved.
- [ ] Scope isolation and in-flight mutation behavior are covered where relevant.
- [ ] No application-specific dependency leaked into the core.

## Verification

- [ ] `just check` (or `./gradlew check`, `./gradlew detektAll`, `python3 scripts/ktlint-lint.py --require`)
- [ ] Workflow changes regenerated with `just workflows`; `just workflows-check` passes.
- [ ] Deterministic tests added/updated where behavior changed.
- [ ] Documentation and ADRs updated where needed.

<!-- State explicitly which checks were not run and why. -->
