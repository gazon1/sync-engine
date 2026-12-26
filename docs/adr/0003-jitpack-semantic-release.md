# ADR 0003: Publish the two production artifacts through JitPack, released by semantic-release

- Status: Accepted
- Date: 2026-12-25

## Context

Sync Engine has two production modules, `:sync-contract` and `:sync-engine`, and a Kotlin
Multiplatform build for Android and JVM. Consumers must be able to depend on them as ordinary
Gradle dependencies, and the repository needs a versioned distribution before the public
contract has been exercised by an independent consumer ([issue #9](https://github.com/gazon1/sync-engine/issues/9))
and before the API governance of the contract is settled ([issue #10](https://github.com/gazon1/sync-engine/issues/10)).

The issue asked for the release automation of `gazon1/kmpworkmanager#76` to be ported and
adapted, not redesigned. The relevant differences between the two repositories are:

| | KMP WorkManager | Sync Engine |
| --- | --- | --- |
| published modules | nine (core, worker, http, koin, ksp, testing, ...) | two (`:sync-contract`, `:sync-engine`) |
| version source | a `VERSION_NAME` property | the `version` property of `gradle.properties` |
| baseline tag | `v4.0.0` | `v0.1.0` (pre-stable API) |
| extra consumers | a KSP consumer | none |
| version policy | stable SemVer | pre-1.0: a breaking change is still a major release, but no stability promise |

## Decision

1. **JitPack is the distribution channel.** The artifacts are published by JitPack from the Git
   tags of this repository. No Maven Central, Sonatype, signing, GitHub Packages or second upload
   pipeline is introduced.
2. **The consumer coordinates are the rewritten JitPack coordinates.** JitPack rewrites the
   group to `com.github.gazon1.<repository>` and the version to the requested tag, including the
   inter-module dependency coordinates. The consumer coordinates are therefore
   `com.github.gazon1.sync-engine:sync-contract:<tag>` and
   `com.github.gazon1.sync-engine:sync-engine:<tag>`; the local build keeps the group
   `io.github.gazon1.syncengine`. The mapping was verified against a live multi-module build of
   the same owner (`https://jitpack.io/com/github/gazon1/kmpworkmanager/3d14579/build.log`), and
   the build environment of this repository was verified on JitPack
   (`https://jitpack.io/com/github/gazon1/sync-engine/fb07f49/build.log`).
3. **`semantic-release` is the single release authority.** It calculates the version, writes the
   changelog, creates the tag and creates the GitHub Release. There is no manual bump, no manual
   tag and no competing release path.
4. **The version has one source.** `gradle.properties` carries the version; the release
   automation writes it, and the publication convention reads it. The user-facing coordinates in
   the README are written by the same plugin.
5. **Only the two production artifacts are published.** `:examples` and `:docs` stay
   unpublished; there is no test-support artifact.
6. **The publication is guarded.** The release runs only from a push to `main`, only after the
   required `CI gate` status check succeeded. The release commit and the release tag are pushed
   with a repository-scoped deploy key, the GitHub Release is created with `contents: write`. A
   manual run is a dry run. The release state is resolved and verified again immediately before
   the release, so a rerun is idempotent and an unfinished release is recovered instead of
   duplicated. A release whose tag already exists is resolved as *completed*: it is verified
   again, never published a second time.
7. **A release is not valid until an external consumer resolved it.** The release workflow
   verifies the published tag from a standalone Gradle build that resolves the artifacts from
   `https://jitpack.io` only. A published tag can be verified again on demand by the
   `Verify a published release` workflow, which publishes nothing and needs no credential.
8. **The API stays pre-stable.** The version policy is documented, but a published version is a
   distribution coordinate, not a compatibility promise; the version number `1.0.0` alone does
   not declare the API stable. That decision belongs to issue #10.

### Deliberate deviations from `kmpworkmanager#76`

* the `VERSION_NAME` mechanism was replaced by the `version` property of `gradle.properties`,
  which is the version source of this repository;
* the baseline tag is `v0.1.0`, and the release fails closed when it is missing, so the first
  automated release cannot be calculated as `1.0.0` by accident;
* the KSP consumer of the reference implementation was not ported - Sync Engine has no compiler
  plugin;
* the artifact audit covers two modules instead of nine, and the consumer fixture verifies the
  JVM and the Android variant of each of them;
* the breaking-change rule stays `major` below `1.0.0`, while every document states that the API
  is pre-stable;
* the reference implementation published from a GitHub App installation token; this repository
  publishes from a repository-scoped **deploy key** instead. The reason is the branch protection
  of `main`: a commit pushed with `GITHUB_TOKEN` never carries the required `CI gate` status
  check, because GitHub does not run workflows for pushes made with `GITHUB_TOKEN`, so the
  release commit could never land on the protected branch. A deploy key is write-only for this
  repository, is allowed to push to the protected `main`, and does trigger workflows - the
  release commit gets its own CI run, and the pushed tag can start tag-triggered workflows. The
  deviation is documented in `docs/releasing.md` ("Release credential") and covered by the
  release policy tests.

## Alternatives considered

* **Maven Central / Sonatype.** Rejected: the issue explicitly keeps it out of scope, and it
  would require a signing key, a namespace verification and a second upload pipeline that this
  repository does not need yet.
* **GitHub Packages.** Rejected: it is a second distribution channel with a different audience
  and it would compete with JitPack.
* **A manual version bump script.** Rejected: it would be a second version calculator, which is
  exactly the failure mode the release policy test forbids.
* **Publishing all modules.** Rejected: `:examples` and `:docs` are not runtime
  artifacts of the library.
* **Keeping the Maven group of the build as the consumer group.** Rejected: JitPack rewrites the
  group; documenting the build group would document coordinates that do not exist.
* **A `1.0.0` first release.** Rejected: the API is pre-stable, and the version number alone must
  not be read as a stability promise. The baseline tag makes the first automated version `0.1.1`
  or later.
* **A GitHub App installation token** (as in the reference implementation). Rejected: an app has
  to be registered by hand, and it grants far more than the release needs - it can read the
  repository and use the API. A deploy key is write-only, is limited to this repository and
  cannot be used outside a `git push`.
* **Publishing the release commit with `GITHUB_TOKEN`.** Rejected: it cannot work on a protected
  branch. GitHub does not run workflows for pushes made with `GITHUB_TOKEN`, so the release commit
  has no `CI gate` status check, and every attempt to push it to `main` is rejected. The same
  restriction makes a `GITHUB_TOKEN` pushed tag unable to trigger workflows.
* **Opening a pull request for the release commit and merging it.** Rejected: the release would
  depend on a merge that a person or a merge queue has to perform, and a pull request opened by
  the workflow token does not trigger the CI that the merge needs. The release stays a single
  automated path.

## Consequences

* A consumer can depend on `:sync-contract` and `:sync-engine` from JitPack and gets the right
  KMP variant (a jar for JVM, an AAR for Android) with the transitive dependency intact.
* The release process has one version calculator, one changelog writer and one publishing path;
  the release policy is covered by automated tests instead of by convention.
* The repository gains a Node toolchain (pinned in `mise.toml`, locked in `package-lock.json`)
  and a set of release scripts that have to be maintained.
* The artifacts are versioned but not stable. Consumers must expect breaking changes below
  `1.0.0`; the governance of that expectation belongs to issue #10.
* The publication depends on JitPack's availability and on the Android SDK of the JitPack build
  environment; a failed JitPack build is diagnosed through the build log of the tag.
