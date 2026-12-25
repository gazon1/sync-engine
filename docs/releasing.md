# Releasing Sync Engine

This document is the maintainer contract of the release process. It describes what is
published, how a version is calculated, how a release is verified and how a failed release is
recovered. The consumer contract (how to depend on the artifacts) is in
[README.md](../README.md).

`semantic-release` is the single release authority: it is the only thing that calculates a
version, creates a tag and writes the release notes. There is no manual version bump, no manual
tag and no second upload path.

## Published artifacts

Exactly two modules are published as runtime artifacts:

| Module | Responsibility | Published as |
| --- | --- | --- |
| `:sync-contract` | Public ports and types (transport, persistence, clock, outcomes, policy) | `sync-contract` (KMP metadata), `sync-contract-jvm` (jar), `sync-contract-android` (AAR) |
| `:sync-engine` | Platform-independent orchestration and state machine | `sync-engine` (KMP metadata), `sync-engine-jvm` (jar), `sync-engine-android` (AAR) |

`:examples` and `:docs` are **not** published. They are an example application and
documentation respectively; publishing them as runtime artifacts would make consumers depend
on modules that are not part of the library. There is no test-support artifact at all: the
reusable fakes of the engine tests live in the commonTest source sets of the two production
modules. The publication plugin
`maven-publish` is applied in exactly two build files (`sync-contract/build.gradle.kts` and
`sync-engine/build.gradle.kts`), and the release policy test asserts that no other module
publishes anything.

The dependency direction is preserved: `:sync-engine` depends on `:sync-contract` and nothing
else in the repository. The POM of `sync-engine` therefore carries exactly one internal
dependency.

### Publication identity

The shared convention `gradle/library-publication.gradle.kts` gives both modules the same
identity:

| Property | Value | Source |
| --- | --- | --- |
| Maven group (local build) | `io.github.gazon1.syncengine` | `gradle/library-publication.gradle.kts` |
| Version (local build) | the `version` property of `gradle.properties` | `gradle.properties`, written by the release automation |
| POM name / description | `Sync Engine <module>` plus a per-module description | the two module build files |
| License | Apache License 2.0 | `gradle/library-publication.gradle.kts` |
| SCM / developers | `https://github.com/gazon1/sync-engine` | `gradle/library-publication.gradle.kts` |

The version of a publication is never written by hand: `scripts/release/semantic-release-version-sync.cjs`
copies the version calculated by `semantic-release` into `gradle.properties`, and the
publication convention reads that property. JitPack overrides it for the on-demand build with
`-Pversion=<requested tag>`, so the published version and the requested tag always agree.

## JitPack coordinate mapping

JitPack does not publish the Maven coordinates of the build unchanged. It rewrites the group to
`com.github.gazon1.<repository>` and the version to the requested tag (or commit SHA), including
the coordinates of inter-module dependencies in the generated POMs. This was verified against a
real JitPack build of a multi-module Kotlin Multiplatform project of the same owner:

```text
https://jitpack.io/com/github/gazon1/kmpworkmanager/3d14579/build.log
```

That build published its modules as `com.github.gazon1.kmpworkmanager:<module>:3d14579`, and the
inter-module dependency in the published POM was rewritten to the same group and version:

```xml
<dependency>
  <groupId>com.github.gazon1.kmpworkmanager</groupId>
  <artifactId>kmpworkmanager-core</artifactId>
  <version>3d14579</version>
</dependency>
```

The Gradle Module Metadata keeps working after the rewrite: a consumer that asks for
`com.github.gazon1.kmpworkmanager:kmpworkmanager-core:3d14579` is redirected by the `available-at`
entry to `com.github.gazon1.kmpworkmanager:kmpworkmanager-core-jvm:3d14579`, and the variant jar
is resolved from `https://jitpack.io`. The same mechanism publishes the JVM and the Android
variant of the two Sync Engine modules.

The build environment of this repository was verified on JitPack as well: the build of an
existing commit of this repository succeeded with JDK 21, the checked-in Gradle Wrapper 9.8.2
and the Android and JVM targets:

```text
https://jitpack.io/com/github/gazon1/sync-engine/fb07f49/build.log
```

The resulting consumer coordinates of this repository are therefore:

| Module | Consumer coordinate | Resolved variants |
| --- | --- | --- |
| `:sync-contract` | `com.github.gazon1.sync-engine:sync-contract:<tag>` | `sync-contract-jvm` (jar), `sync-contract-android` (AAR) |
| `:sync-engine` | `com.github.gazon1.sync-engine:sync-engine:<tag>` | `sync-engine-jvm` (jar), `sync-engine-android` (AAR) |

The local Maven group `io.github.gazon1.syncengine` is **not** the JitPack group. It is the
identity of the build; the consumer always sees the rewritten group. Do not document
`io.github.gazon1.syncengine` as a consumer coordinate.

JitPack may publish an additional fallback artifact under the plain group `com.github.gazon1`
for the repository itself (it did so for an earlier commit of this repository, see the build log
above). That artifact is not a Sync Engine artifact and must not be used: the two consumer
coordinates are the ones with the `com.github.gazon1.sync-engine` group.

The JitPack build log of a release is public and can be used to audit what JitPack built:

```text
https://jitpack.io/com/github/gazon1/sync-engine/<tag>/build.log
```

### Repository setup for consumers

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

```kotlin
// build.gradle.kts of a JVM or Android consumer
dependencies {
    implementation("com.github.gazon1.sync-engine:sync-contract:<tag>")
    implementation("com.github.gazon1.sync-engine:sync-engine:<tag>")
}
```

Only the modules a consumer uses have to be declared; `:sync-engine` pulls `:sync-contract`
transitively through the Gradle Module Metadata of the publication.

## Release pipeline

```text
push to main
   |
   +-- build          : ./gradlew build check spotlessCheck detekt koverXmlReport
   +-- release-policy : commitlint + scripts/test-release-policy.sh
   |
   +-- CI gate        : aggregate status check (fails if any job above failed)
   |
   +-- release        : .github/workflows/semantic-release.yml (publish: true)
          |
          +-- resolve the release state (normal, recovery or completed)
          +-- verify the release state again immediately before the release
          +-- semantic-release: version, changelog, release commit, tag (deploy key),
          |                     GitHub Release (workflow token)
          +-- verify the tag from clean external JitPack consumers (JVM and Android)

verify-release.yml (manual): verify an already published tag again, without publishing
```

The release job is the only publishing path. It exists only for a push to `main`, it needs the
`CI gate` aggregate status check, and the reusable workflow refuses to publish from any other
event. A manual run of the reusable workflow (`workflow_dispatch`) is a **dry run**: it analyses
the commits, prints the version and the notes and writes nothing - there is no input that turns
it into a publication.

### Release credential

The release commit and the release tag are pushed with a **repository-scoped deploy key**, not
with the workflow token. The key is stored in the `RELEASE_DEPLOY_KEY` secret; the GitHub Release
itself is created with the workflow token (`contents: write`), and the dry run gets a read-only
token and no secret at all.

The workflow token cannot push the release commit, and that is not a matter of permissions:

* `main` is protected by the required `CI gate` status check. GitHub does not run workflows for
  pushes that were made with `GITHUB_TOKEN`, so the release commit would never carry that
  check, and every push would be rejected with `Required status check "CI gate" is expected`.
  A commit pushed to a protected branch can only satisfy a required check that was reported for
  that branch, and the release commit does not exist on `main` before the push.
* A tag pushed with `GITHUB_TOKEN` does not trigger other workflows, so tag-triggered workflows
  would silently never run.

A deploy key solves both: it is write-only for this repository, it is allowed to push to the
protected `main`, and a push with it triggers workflows. The release commit therefore gets its
own CI run (the `CI gate` is reported for it after the push), and the pushed tag can start
tag-triggered workflows.

The release configuration pins the SSH URL of the repository (`repositoryUrl` in
`.releaserc.json`), because `semantic-release` would otherwise take the HTTPS URL of
`package.json` and replace it with an HTTPS URL that carries the workflow token. The workflow
verifies that the deploy key can push before the release starts, so a broken credential fails
with an actionable message instead of a rejected push of the protected branch.

This is a deliberate deviation from the reference implementation and from a plain
`GITHUB_TOKEN` release, and it is recorded in
[ADR 0003](adr/0003-jitpack-semantic-release.md). Two properties keep the deviation small:

* the key cannot read anything, cannot reach the API and cannot touch any other repository, so
  it is strictly weaker than a personal access token or a GitHub App installation token;
* the release still *depends* on the required gate: the release job runs only after the `CI gate`
  aggregate check succeeded for the commit it releases, and it verifies that state again right
  before `semantic-release` runs. The bypass affects the single push of the release commit, not
  the decision to release.

No release credential is ever exposed to a pull request, in particular not to a pull request
from a fork: the release job exists only for a push to `main` and the manual path is a dry run
that needs no credential.

#### Provisioning and rotating the credential

The deploy key of the repository is a pair of SSH keys. The public key is registered as a
deploy key with write access, the private key is stored as the `RELEASE_DEPLOY_KEY` secret:

```bash
ssh-keygen -t ed25519 -C release-deploy-key -f ./release-deploy-key
gh api repos/gazon1/sync-engine/keys -X POST \
  -f title="release-deploy-key" \
  -f key="$(cat ./release-deploy-key.pub)" \
  -F read_only=false
gh secret set RELEASE_DEPLOY_KEY < ./release-deploy-key
```

The private key never leaves the secret store. To rotate it, register a new deploy key, update
the secret, and delete the old deploy key:

```bash
gh secret set RELEASE_DEPLOY_KEY < ./new-release-deploy-key
gh api repos/gazon1/sync-engine/keys --jq '.[] | select(.title == "release-deploy-key") | .id' \
  | xargs -I{} gh api repos/gazon1/sync-engine/keys/{} -X DELETE
```

If the secret is missing, the release fails closed with an explicit error instead of publishing
half a release.

## Version policy

Versions follow [Conventional Commits](https://www.conventionalcommits.org/). The commit
analyzer is configured with the `angular` preset and explicit release rules:

| Commit | Release | Version effect |
| --- | --- | --- |
| `feat: ...` | minor | `0.1.0` -> `0.2.0` |
| `fix: ...` | patch | `0.1.0` -> `0.1.1` |
| `perf: ...` | patch | `0.1.0` -> `0.1.1` |
| `feat!: ...` or a `BREAKING CHANGE:` footer | major | `0.2.0` -> `1.0.0` |
| `docs: ...` | none | no release |
| `chore: ...` | none | no release |
| `ci: ...` | none | no release |
| `spec: ...` | none | no release |
| `revert: ...` | none | no release |

The breaking-change rule is a **major** release even below `1.0.0`: a breaking change is a
breaking change, and the version number says so. Every rule above is asserted by
`scripts/tests/test-release-policy.cjs`, including the no-release commits and the idempotent
rerun.

The commit messages are checked by `commitlint` with the Conventional Commits rules and the
`spec` type of the table above; the configuration is `commitlint.config.js`. Two kinds of
messages are not part of that check, because they carry no Conventional Commits type and take
no part in the release calculation either:

* merge commits, which GitHub and the branch automation of this repository write;
* the placeholder messages (a single `.` or `,`) that the branch automation wrote for the
  commits of the working branches.

The length of the header is not limited: the `header-max-length` rule of the Conventional
Commits preset is the only rule that is switched off, and every other rule of the preset - the
type, the subject and the format of the message - stays in force.

### The pre-1.0 policy

The public API of Sync Engine is **pre-stable**. The artifacts are versioned and distributed,
but:

* a version below `1.0.0` carries no compatibility guarantee - a minor or patch release may
  change the public API;
* the version number `1.0.0` alone does **not** declare the API stable. Stability is a separate,
  explicit decision that belongs to the API governance work
  ([issue #10](https://github.com/gazon1/sync-engine/issues/10));
* a published version is a distribution coordinate, not a promise.

The pre-1.0 policy is stated in the README, in this document, in the changelog header and in the
release notes template of the repository, so no consumer can read a version number as a
compatibility promise.

## Changelog versus GitHub release notes

The decision is explicit: **one** committed changelog, one writer.

* `CHANGELOG.md` is committed to the repository and written by `@semantic-release/changelog`.
* The GitHub Release body carries the same generated notes.
* No other tool writes a changelog, and no second section is ever generated for the same
  version.

The changelog plugin runs before `@semantic-release/git`, so the release commit contains the
new changelog section, and the release notes limit plugin runs after the git plugin, so the body
of the GitHub Release is bounded by the size GitHub accepts (125000 characters) and says so when
it was cut.

## Baseline tag migration

`semantic-release` calculates the next version from the latest Git tag. Without any tag it
would publish the first release as `1.0.0`, which would wrongly signal a stable API. The
repository therefore starts from an explicit baseline:

```bash
git tag v0.1.0 <the commit the release automation starts from>
git push origin v0.1.0
```

The tag points at the state before the release automation took over. It is a migration marker,
not a published release: nothing is built from it by the pipeline. Both jobs of the release
workflow **fail closed** when the tag is missing:

```text
git rev-parse -q --verify "refs/tags/v0.1.0"
```

After the migration, release tags are created only by `semantic-release`. Do not create a tag by
hand; a hand-made tag would make `semantic-release` calculate a version from an unintended base.

## Idempotency and recovery

The release is designed to be safe to rerun:

* the release workflow is serialised per branch (`concurrency`, no cancellation), so two runs
  never calculate a version for the same commits at the same time;
* `semantic-release` finds the existing tag and does nothing on a rerun of the same commit;
* if a run dies between the release commit (pushed by `@semantic-release/git`) and the tag, the
  next run detects the unfinished release: `scripts/release/semantic-release-release-state.cjs`
  accepts exactly one commit on top of the verified CI commit whose message is
  `chore(release): X.Y.Z [skip ci]`, whose `gradle.properties` version is `X.Y.Z` and whose tag
  does not exist yet. Every other shape - an unrelated commit, several commits, a wrong message,
  a version mismatch - is rejected;
* the recovery run reuses the existing release commit and changelog entry instead of creating a
  second one;
* if the tag exists and points at that release commit, the release is **completed**: the run
  publishes nothing and only verifies the published release again. The state resolves to the
  release commit even when `main` moved on afterwards, because a later commit does not change
  the release contract. A tag that points at another commit is rejected.

To recover manually:

1. Check the state of the repository:

   ```bash
   node scripts/release/semantic-release-release-state.cjs resolve --target-sha <the CI sha>
   ```

   The output states whether the state is `normal`, `recovery` or `completed`.
2. If the state is `recovery`, rerun the release job of the push that produced the release commit
   (or rerun `npx semantic-release` locally on that commit with the same `RELEASE_*` variables
   that the workflow sets).
3. Never delete or move an existing release tag. The recovery path refuses to touch one.

### Verifying a published release again

A release is only as good as its verification. The publication verifies the tag it published
right after the release, but that verification can fail for a reason that is not a defect of the
release itself: a JitPack outage, a rate limit, a consumer proof that has to be repeated. Two
paths cover that case, and neither of them publishes anything:

* **rerun the release run.** A rerun of a failed release run resolves the state as `completed`,
  skips the publication, checks that the GitHub Release of the tag exists and verifies the tag
  from clean JitPack consumers again. Note that a rerun uses the workflow file of the original
  commit, so this path exists only for releases whose workflow file already knows the
  `completed` state;
* **verify the tag manually.** The `Verify a published release` workflow
  (`.github/workflows/verify-release.yml`) takes the tag as its only input and runs exactly the
  same consumer proof:

  ```bash
  gh workflow run verify-release.yml --repo gazon1/sync-engine -f tag=v0.2.0
  ```

  The workflow checks out the tag, resolves the published coordinates from `https://jitpack.io`
  only, compiles and tests the JVM and the Android consumer and verifies every resolved
  classpath. It has a read-only token and no release credential.

The first published release, `v0.2.0`, was verified this way after the publication run hit a
JitPack rate limit (`HTTP 429`) in its post-release verification; the artifacts of the tag
resolve and the consumer tests pass.

## Troubleshooting

| Symptom | Cause | Action |
| --- | --- | --- |
| `the RELEASE_DEPLOY_KEY secret is missing` | the release credential was not provisioned or was deleted | provision the deploy key as described in "Release credential" |
| `Required status check "CI gate" is expected` | the release commit was pushed with the workflow token, which can never satisfy a required check of the protected branch | make sure the release job pushes with the deploy key; a `GITHUB_TOKEN` push cannot land on the protected `main` |
| `the migration baseline tag v0.1.0 is missing` | the baseline tag was not pushed | create it as described above |
| `origin/main ... is neither the verified commit ... nor a single release commit` | `main` moved while the release was in flight, or an unrelated commit was pushed | rerun the pipeline on the new tip; the release of the old commit is intentionally dropped |
| `release commit ... names version X but its gradle.properties version is Y` | the release commit was edited by hand | fix the commit or reset `main` to the verified CI commit and rerun |
| `release tag vX.Y.Z points at ..., not at the release commit ...` | the tag was created outside the pipeline or points at another commit | keep the tag, investigate the tag's commit; never move it |
| `the tag vX.Y.Z exists but its GitHub release is missing` | the publication died between the tag and the GitHub Release | create the release with `gh release create vX.Y.Z --generate-notes` and rerun the workflow |
| JitPack answers `HTTP 429 Too Many Requests` | JitPack rate-limited the verification | wait and verify the tag again with the `Verify a published release` workflow; the release itself is unaffected |
| JitPack build fails | the build of the tag failed on JitPack | read `https://jitpack.io/com/github/gazon1/sync-engine/<tag>/build.log`, fix the build, publish a new version - tags are immutable |
| the consumer resolves a stale version | the version was cached | rerun the consumer with `--refresh-dependencies` |

## External consumer verification

The release is not complete when `semantic-release` succeeded: a created tag is not validated
merely because the release job exited with zero. The release workflow therefore verifies the tag
from clean external consumers right after the publication:

```bash
JITPACK_VERSION=vX.Y.Z scripts/test-jitpack-consumer.sh
```

The verification uses `samples/jitpack-consumer`, a standalone Gradle build that is not part of
the root build and resolves the published coordinates exclusively from `https://jitpack.io`:
no Maven Local, no local staging repository, no `project(...)` dependency, no included build and
no checkout of this repository. It compiles and tests JVM and Android consumer code and asserts
the resolved variants, the transitive dependency and the requested version on every main and
test classpath.

The same script can be run by hand against any tag:

```bash
JITPACK_VERSION=<tag> scripts/test-jitpack-consumer.sh
```

The same proof runs in CI: the publication verifies the tag it published, and the
`Verify a published release` workflow verifies an already published tag on demand (see
"Verifying a published release again").

## Scope

This document covers the distribution of the two production artifacts. It does not cover:

* the local publication and consumer proof of the synchronization contract
  ([issue #9](https://github.com/gazon1/sync-engine/issues/9)) - that work stays local and is not
  replaced by the JitPack pipeline;
* the API governance, the compatibility promise and the deprecation policy
  ([issue #10](https://github.com/gazon1/sync-engine/issues/10)).

The decision to publish through JitPack, the deviations from the implementation this repository
ported and the alternatives that were rejected are recorded in
[ADR 0003](../docs/adr/0003-jitpack-semantic-release.md).
