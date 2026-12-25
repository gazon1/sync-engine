# Local consumer sample

The independent consumer of the library. It is a separate Gradle build with its own settings
file, outside the root project: it has no project dependency on `:sync-contract` or
`:sync-engine`, and it never sees a source directory of this repository. The two production
artifacts are resolved as ordinary Maven artifacts from a local staging repository that the
library build publishes into, so the consumer proves the *published* contract and not the
source tree.

```sh
scripts/test-local-consumer.sh
```

The script publishes the artifacts into a temporary repository, verifies the published metadata
and then builds this sample. It is the local form of the `consumer` lane of the pull request.

## What the sample proves

| Proof | How |
| --- | --- |
| The artifacts are consumable as artifacts | The group `io.github.gazon1.syncengine` is resolved through an `exclusiveContent` repository, so no project dependency and no substitution can serve it |
| The resolved files are the published files | The SHA-1 of every resolved artifact is compared with the `.sha1` file of the staging repository; the Gradle cache may serve the file, the checksum proves the provenance |
| No graph carries a foreign dependency | The resolved compile graph and the resolved runtime graph of the JVM consumer and of the Android consumer are each rejected if they contain test support, Room, Compose, a DI container, Supabase or an application module - directly or transitively |
| The published metadata is complete | `scripts/check-local-consumer-metadata.py` asserts that every artifact published a POM, Gradle module metadata, a JVM jar and an Android AAR, and that neither the POM nor any published variant of the Gradle module metadata declares a forbidden dependency |
| A consumer can implement the ports itself | `consumer-jvm` implements transport, storage, cursor store, event applier, scope provider, wall clock and monotonic clock on its own |
| The engine runs a real scenario | `consumer-jvm` pushes a local mutation, pulls a remote event, applies it and commits its own cursor |
| The Android variant carries the same API | `consumer-android` resolves the AAR variants and compiles against the public API of both artifacts |

## The scenario

`consumer-jvm` runs one deterministic cycle:

1. the consumer stores a local mutation in *its own* outbox with a shadow record;
2. the consumer's transport delivers the patch to the consumer's own fake server;
3. the server holds one remote event for the same scope;
4. the engine pushes the outbox and pulls the remote event;
5. the consumer's own applier writes the remote document and the consumer's own cursor store
   commits the cursor;
6. the scenario asserts the outcomes: the patch was accepted, the remote event was applied, the
   cursor advanced, the outbox is empty and the diagnostics describe the cycle.

Nothing in the scenario depends on the wall clock, on a network or on a database: the clocks
are deterministic fakes and the transport is an in-memory server.

## The layout

```text
consumer-jvm/      the JVM consumer: its own ports and the end-to-end scenario
consumer-android/  the Android consumer: an API probe against the AAR variants
settings.gradle.kts the isolated build; the staging repository is passed in as a property
```

The build needs two properties: `stagingRepo` (the path of the staging repository) and
`libraryVersion` (the version of the staged artifacts). `scripts/test-local-consumer.sh` passes
both.

The list of forbidden dependencies is not written in this build: it lives in
`scripts/consumer-dependency-policy.json`, the single source of truth that the metadata check
of the published artifacts reads as well. The build receives the path of the policy in the
`forbiddenPolicy` property; it defaults to the file of this repository.
