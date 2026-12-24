# Workflow sources

The workflows under `.github/workflows/` are generated. Their editable source is Pkl under
`.github/pkl/`, and every generated file begins with:

```yaml
# Generated from Pkl. DO NOT EDIT.
```

## Source tree

| Path | Purpose |
| --- | --- |
| `.github/PklProject` | Exact Pantry package pins (`com.github.actions`, `pkl.pipe`). |
| `.github/PklProject.deps.json` | Resolved package dependencies and checksums. |
| `.github/pkl/index.pkl` | Entry point mapping Pkl workflow modules to YAML files. |
| `.github/pkl/lib/Workflow.pkl` | Workflow/job model and YAML renderer. |
| `.github/pkl/lib/Policy.pkl` | Shared checkout, permissions, concurrency, setup and artifact helpers. |
| `.github/pkl/lib/ActionsLock.pkl` | Reads the action lock and renders pinned references. |
| `.github/pkl/lib/WorkflowDocuments.pkl` | Decodes generated YAML to JSON for checks and tests. |
| `.github/pkl/actions.lock.yml` | Registry of actions pinned to full commit SHAs plus release tags. |
| `.github/pkl/workflows/*.pkl` | One source module per workflow. |
| `.github/pkl/tests/*.test.pkl` | Pkl tests of the shared policy and lock rendering. |

## Commands

```bash
make workflows        # regenerate .github/workflows/*
make workflows-check  # fail if committed YAML differs from its sources
make workflows-test   # run the Pkl policy tests
make scripts-test     # run workflow contract tests and helper tests
```

`python3 scripts/pkl-workflows.py generate` evaluates into a temporary directory, validates the
result and only then replaces the committed files. `check` performs the same evaluation without
writing. The Pkl CLI version is pinned in `mise.toml`; the generator refuses a different version.

## Action pins

A workflow source names an action by its base (`actions/checkout`). The renderer reads
`.github/pkl/actions.lock.yml` and emits `actions/checkout@<40-hex-sha> # <version>`.
`python3 scripts/check-action-pins.py` fails for an unpinned reference or a reference missing from
the lock. `python3 scripts/update-actions-lock.py actions/checkout@v7` resolves an upstream tag to
its commit and updates the lock.

## Validation pipeline

| Check | Command |
| --- | --- |
| Generated YAML is current | `make workflows-check` |
| Pkl policy tests | `make workflows-test` |
| Workflow contracts and parity | `make scripts-test` |
| Action pins are locked commits | `python3 scripts/check-action-pins.py` |
| Valid GitHub Actions and shell | `actionlint -shellcheck="$(command -v shellcheck)" .github/workflows/*.yml` |
| Valid YAML structure | `yamllint -c .yamllint.yml .github/workflows/*.yml` |

## Updating pinned tools and packages

The Pkl CLI is pinned in `mise.toml`; Renovate tracks it through its `mise` manager. Pantry
packages are updated by hand because Renovate does not read `.github/PklProject`:

1. Change the version in `.github/PklProject`.
2. Run `cd .github && pkl project resolve`.
3. Run `make workflows` and then `make workflows-test` and `make scripts-test`.
4. Commit the pin, `.github/PklProject.deps.json` and regenerated YAML together.

Renovate owns `.github/pkl/actions.lock.yml` for action updates and ignores generated workflows.
