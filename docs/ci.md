# CI of Sync Engine

The CI of this repository has one job: prove that a commit is green before it is released, and
keep the release policy itself under test. The release process itself is documented in
[releasing.md](releasing.md).

## Workflows

| Workflow | File | Trigger | Purpose |
| --- | --- | --- | --- |
| Build | `.github/workflows/build.yml` | push to `main`, pull request to `main`, manual | build, test, lint, coverage, release policy, CI gate, release |
| Semantic release | `.github/workflows/semantic-release.yml` | called by the Build workflow, or manual | dry run or publication of a release |
| Verify a published release | `.github/workflows/verify-release.yml` | manual | verify an already published tag from clean JitPack consumers again |

The Build workflow contains these jobs:

| Job | Name in the UI | What it does |
| --- | --- | --- |
| `build` | Build and test | `./gradlew build check spotlessCheck detekt koverXmlReport` on JDK 21 |
| `release-policy` | Release automation policy | `commitlint` over the commits and the pull request title, and `scripts/test-release-policy.sh` |
| `ci-gate` | **CI gate** | aggregate status check: succeeds only when every required job succeeded |
| `dependency-submission` | Submit dependency graph | Gradle dependency submission for GitHub's dependency graph |
| `release` | Semantic release | publishes a release, only on a push to `main` after the CI gate succeeded |

`CI gate` is the required status check of the `main` branch. It runs with `if: always()` and
fails when one of the jobs it depends on did not succeed, so the required status is always
reported and never reports success for a broken build. The release job needs exactly this gate:
the release can therefore only be published from a commit whose CI was green.

## The release-policy job

The release policy is tested like any other behaviour of this repository:

* `commitlint` checks the commit messages of the push (and the pull request title) against the
  Conventional Commits rules that `semantic-release` uses to calculate a version;
* `scripts/test-release-policy.sh` runs `scripts/tests/test-release-policy.cjs`, which asserts the
  release rules, the version synchronization, the changelog decision, the guarded workflow, the
  release state machine and an end-to-end `semantic-release` run against a temporary local Git
  remote (no network, nothing is published).

The job needs Node; the version is pinned in `mise.toml` and the toolchain is installed from the
committed `package-lock.json` with `npm ci`.

## Local reproduction

```bash
./gradlew build check spotlessCheck detekt   # the build job
npm ci                                       # the release toolchain
scripts/test-release-policy.sh               # the release-policy job
```

The policy test needs `git` and a writable temporary directory; it creates a temporary
repository with a local `file://` remote and removes it afterwards.

## Coverage aggregation

The root project aggregates the coverage of the modules (`kover(project(...))`). Every
aggregated module applies the Kover plugin itself, and the root project has a group of its own:
without them the coverage aggregation cannot resolve the project dependencies, because the
aggregator and a module would share the same component identity. The group of the published
artifacts is a separate concern and lives in `gradle/library-publication.gradle.kts`.

## The release workflow

`.github/workflows/semantic-release.yml` is reusable and has two modes:

* **dry run** (manual dispatch): analyses the commits, prints the version and the notes and
  writes nothing. There is no input that turns it into a publication.
* **publication**: only the `release` job of the Build workflow can start it, only for a push to
  `main`. It checks out the full history and the tags, resolves the release state (normal run or
  recovery of an unfinished release), verifies that state again immediately before the release,
  runs `semantic-release` and finally verifies the published tag from clean external JitPack
  consumers.

The workflow is serialised per branch and never cancels a running release.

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
