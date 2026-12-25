# ADR 0004: GitHub Actions workflows are generated from Pkl with a pinned action lock

- Status: accepted
- Date: 2026-12-25

## Context

The repository maintained a single handwritten `build.yml`. As CI grows to a test matrix,
static checks, coverage, CodeQL and dependency submission, hand-edited YAML makes permissions,
triggers, timeouts and action pinning easy to drift. Mutable action tags (`@v6`) also allow an
action's code to change without review.

## Decision

- Every maintained workflow under `.github/workflows/` has a source under `.github/pkl/`.
- `.github/PklProject` pins the Pantry packages (`com.github.actions`, `pkl.pipe`) exactly and
  `.github/PklProject.deps.json` records the resolved checksums.
- `mise.toml` pins the Pkl CLI; `scripts/pkl-workflows.py` refuses to run on another version and
  provides `generate`, `check` and `test` modes. `just workflows` regenerates deterministically;
  `just workflows-check` fails when committed YAML differs from its source.
- `.github/pkl/actions.lock.yml` is the registry of third-party actions, mapping each action base
  to an immutable full commit SHA and a readable release tag. The Pkl renderer writes references as
  `owner/repo@<sha> # <version>`. `scripts/check-action-pins.py` rejects any unpinned or unlocked
  reference. `scripts/update-actions-lock.py` adds or updates entries from upstream tags.
- `scripts/tests/test_workflow_contracts.py` asserts required triggers, permissions, concurrency,
  timeouts, the required `CI gate` status name, action pin coverage and generated-file parity.
  `actionlint` with ShellCheck and `yamllint` validate the generated YAML in the static lane.
- Renovate remains the only dependency bot. It reads the action lock file (`github-actions`
  manager) and the pinned `pkl` CLI in `mise.toml`, and ignores generated workflows.

## Update procedure

For a Pantry package update (Renovate cannot read `.github/PklProject`):

1. Change the exact version in `.github/PklProject`.
2. Run `cd .github && pkl project resolve` to rewrite `.github/PklProject.deps.json`.
3. Run `just workflows`, then `just workflows-test`, `just scripts::test`, `actionlint` and `yamllint`.
4. Commit the pin, dependency lock and regenerated YAML together. Revert that commit to roll back.

## Consequences

- The committed YAML is an artifact GitHub executes; the Pkl source is the source of truth.
- CI fails if the YAML is stale or an action is not pinned to a locked commit.
- The first PR gate remains simple and does not depend on the Pkl toolchain for test/build lanes;
  the Pkl checks live in the static lane.
