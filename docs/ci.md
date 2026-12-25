# CI of Sync Engine

The CI of this repository proves that a commit is green before it is released, and keeps the
release policy itself under test. The release process itself is documented in
[releasing.md](releasing.md).

Every workflow is generated from a Pkl source under `.github/pkl/` (see
[workflow sources](architecture/workflow-sources.md)); the committed YAML is an artifact that
GitHub executes, and the action references in it are pinned to locked commits.

## Workflows

| Workflow | File | Trigger | Purpose |
| --- | --- | --- | --- |
| CI | `.github/workflows/build.yml` | push to `main`, pull request, manual | test, build, static checks, release policy, CI gate, release |
| CodeQL | `.github/workflows/codeql.yml` | push to `main`, weekly schedule, manual | code scanning |
| Coverage | `.github/workflows/coverage.yml` | push to `main`, manual | Kover coverage report and coverage verification |
| Dependency submission | `.github/workflows/dependency-submission.yml` | push to `main`, manual | dependency graph for GitHub |
| Semantic release | `.github/workflows/semantic-release.yml` | called by the CI workflow, or manual | dry run or publication of a release |
| Verify a published release | `.github/workflows/verify-release.yml` | manual | verify an already published tag from clean JitPack consumers again |

## The CI workflow

The CI workflow contains these jobs:

| Job | Name in the UI | What it does |
| --- | --- | --- |
| `contract-tests` | Contract common tests | `:sync-contract:jvmTest` and the verification of the executed tests |
| `engine-tests` | Engine common tests | `:sync-engine:jvmTest` and the verification of the executed tests |
| `jvm-build` | JVM build | builds the JVM artifacts and the examples |
| `android-compile` | Android compilation | compiles the Android targets of both production modules |
| `static-checks` | Static checks | ktlint, Detekt, the workflow parity checks, the action pins, actionlint and yamllint |
| `consumer` | Independent consumer | publishes the two production artifacts into a staging repository and resolves them from an isolated consumer build outside the root project; the lane rejects a forbidden dependency in the published metadata, in the compile graph and in the runtime graph of both targets |
| `api-and-docs` | Public API and documentation | verifies the binary API baseline and generates the API documentation from the KDoc |
| `release-policy` | Release automation policy | `commitlint` over the commits and the pull request title, and `scripts/test-release-policy.sh` |
| `ci-gate` | **CI gate** | aggregate status check: succeeds only when every required lane succeeded |
| `release` | Semantic release | publishes a release, only on a push to `main` after the CI gate succeeded |

`CI gate` is the required status check of the `main` branch. It runs with `if: always()` and
fails when one of the jobs it depends on did not succeed, so the required status is always
reported and never reports success for a broken build. The release job needs exactly this gate:
the release can therefore only be published from a commit whose CI was green.

The `release` job calls the reusable release workflow instead of running steps of its own; a
job that calls a reusable workflow has no runner, no steps and no timeout of its own, and the
called workflow owns all three.

## The release-policy job

The release policy is tested like any other behaviour of this repository:

* `commitlint` checks the commit messages of the push (and the pull request title) against the
  Conventional Commits rules that `semantic-release` uses to calculate a version; the
  configuration is `commitlint.config.js`, which ignores the merge commits and the placeholder
  messages of the branch automation, because those carry no Conventional Commits type. The
  length of the header is not limited: the `header-max-length` rule of the preset is the only
  rule that is switched off, so a pull request title may state the whole subject of the change;
* `scripts/test-release-policy.sh` runs `scripts/tests/test-release-policy.cjs`, which asserts the
  release rules, the version synchronization, the changelog decision, the guarded workflow, the
  release state machine and an end-to-end `semantic-release` run against a temporary local Git
  remote (no network, nothing is published).

The job needs Node; the version is pinned in `mise.toml` and the toolchain is installed from the
committed `package-lock.json` with `npm ci`.

## Local reproduction

```bash
just check                                          # the local equivalent of the CI lanes
just ci::contract-tests                             # the contract-tests lane
just ci::engine-tests                               # the engine-tests lane
just ci::jvm-build                                  # the jvm-build lane
just ci::android-compile                            # the android-compile lane
just ci::static-checks                              # the static-checks lane
just ci::consumer                                   # the consumer lane
just ci::api-and-docs                               # the api-and-docs lane
just ci::release-policy                             # the release-policy lane
./gradlew build check                               # the build and test lanes
./gradlew detektAll                                 # the Detekt part of the static lane
python3 scripts/ktlint-lint.py --require            # the ktlint part of the static lane
python3 scripts/pkl-workflows.py check              # the workflow parity part of the static lane
just scripts::release-policy                    # the release-policy job
```

Every lane of the pull request has a recipe of its own, and the recipe names the job it
mirrors: `just ci::static-checks` answers the question the `static-checks` job answers. The
recipes live in the `justfile` and in the modules under `.just/`; `just --list` shows them all.

The policy test needs `git` and a writable temporary directory; it creates a temporary
repository with a local `file://` remote and removes it afterwards.

## Coverage aggregation

The root project aggregates the coverage of the production modules (`:sync-contract` and
`:sync-engine`). Every aggregated module applies the Kover plugin itself, and the root project
has a group of its own: without them the coverage aggregation cannot resolve the project
dependencies, because the aggregator and a module would share the same component identity. The
group of the published artifacts is a separate concern and lives in
`gradle/library-publication.gradle.kts`.

## The release workflow

`.github/workflows/semantic-release.yml` is reusable and has two modes:

* **dry run** (manual dispatch): analyses the commits, prints the version and the notes and
  writes nothing. There is no input that turns it into a publication.
* **publication**: only the `release` job of the CI workflow can start it, only for a push to
  `main`. It checks out the full history and the tags, resolves the release state (normal run or
  recovery of an unfinished release), verifies that state again immediately before the release,
  runs `semantic-release` and finally verifies the published tag from clean external JitPack
  consumers.

The workflow is serialised per branch and never cancels a running release: a release that is
cancelled halfway would leave the repository in a state the recovery path has to repair.

## The verification workflow

`.github/workflows/verify-release.yml` verifies one published tag (`vX.Y.Z`) from clean external
JVM and Android consumers. It is the retry path for a post-release verification that failed for a
reason that is not a defect of the release itself - a JitPack outage or a rate limit. It writes
nothing: no version, no tag, no release, no artifact. The only input is the tag, the token is
read-only and the only output is the run summary.

## Permissions

The workflows use the least privilege they need:

* the dry run and the read-only jobs use `contents: read`;
* the publication uses `contents: write` because it creates the GitHub Release; the release
  commit and the release tag are pushed with the repository-scoped deploy key of the release
  credential, which is write-only and cannot use the API (see
  [docs/releasing.md](releasing.md), "Release credential");
* no release credential is available to a pull request, in particular not to a fork.

There is no Maven Central, Sonatype, signing or GitHub Packages credential anywhere in the CI.
