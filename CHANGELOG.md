# Changelog

All notable changes to Sync Engine will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

**The public API of Sync Engine is pre-stable.** Versions below `1.0.0` carry no compatibility guarantee: a released version is a distribution coordinate, not a promise of API stability.

## Unreleased

### Changed

* **sync diagnostics:** add `TRANSPORT`, `FETCH` and `VALIDATE` stages and report terminal Pull outcomes and monotonic Push/Pull stage durations. Successful dead-letter shelving is now reported as successful local settlement.

### Breaking Changes

* **sync-contract:** `SyncDiagnosticStage` adds `TRANSPORT`, `FETCH` and `VALIDATE`; exhaustive `when` expressions in consumers must handle the new values.

# [1.0.0](https://github.com/gazon1/sync-engine/compare/v0.3.0...v1.0.0) (2026-12-26)

### Bug Fixes

* **release:** do not limit the length of the commit header ([fee4986](https://github.com/gazon1/sync-engine/commit/fee4986952b101bb796991d369eacdfbf5bec741))
* **sync-engine:** confirm the shadow for a superseded pull event ([b1556f5](https://github.com/gazon1/sync-engine/commit/b1556f5c86cc25b63a8fd0888729b024570d41c4))

### Features

* **sync-engine:** add the deterministic time and the stage-owned diagnostics seam ([47c0d12](https://github.com/gazon1/sync-engine/commit/47c0d1276090aa31e1c5ba0c47435b57bbc954f7))
* **sync-engine:** explicit pull policy and confirmed shadow state ([#25](https://github.com/gazon1/sync-engine/issues/25), [#26](https://github.com/gazon1/sync-engine/issues/26)) ([515cd01](https://github.com/gazon1/sync-engine/commit/515cd01d11eb6da7f9fcf3456745e98c768405ad)), references [#34](https://github.com/gazon1/sync-engine/issues/34)

### BREAKING CHANGES

* **sync-engine:** SyncStorage gains the required method confirmPulledDocument,
  so every consumer adapter has to implement the confirmation of a pulled
  document. PullResult gains the field dropped, and the pull counts the skipped
  and the transiently failed events with it.

# [0.3.0](https://github.com/gazon1/sync-engine/compare/v0.2.0...v0.3.0) (2026-12-25)

### Bug Fixes

* **sync-contract:** make the settlement marker normative as the claimed patch id ([354c174](https://github.com/gazon1/sync-engine/commit/354c174f5482995c0f859724498598b5acde8991))
* **workflows:** clean the temporary file of a failed preparation ([8835758](https://github.com/gazon1/sync-engine/commit/8835758191319b4148467beaac9860129efa34e9))
* **workflows:** close the descriptor of a failed restoration ([a94cd67](https://github.com/gazon1/sync-engine/commit/a94cd6796b53627458f52d1c392361511e189994))
* **workflows:** remove the workflows a failed publication created ([4716e76](https://github.com/gazon1/sync-engine/commit/4716e76bf14aa752c239b714eb025f981a48fe83))

### Features

* **sync-contract:** carry adapter data for events, shadows and dead letters ([7e312c2](https://github.com/gazon1/sync-engine/commit/7e312c23b804515673175e0fbfe9a98d54b05a65)), references [#6](https://github.com/gazon1/sync-engine/issues/6) [#7](https://github.com/gazon1/sync-engine/issues/7)
* **sync-contract:** carry per-patch scope on transport push ([446651b](https://github.com/gazon1/sync-engine/commit/446651b8e5eae76cced40ad7b3421f21a7303d0a)), references [#6](https://github.com/gazon1/sync-engine/issues/6) [#7](https://github.com/gazon1/sync-engine/issues/7)
* **sync-contract:** pass active push scope to transport ([cfb63e5](https://github.com/gazon1/sync-engine/commit/cfb63e509d3e49e2f224e3d7730f7ccc22700460)), references [#6](https://github.com/gazon1/sync-engine/issues/6) [#7](https://github.com/gazon1/sync-engine/issues/7)

# [0.2.0](https://github.com/gazon1/sync-engine/compare/v0.1.0...v0.2.0) (2026-12-25)

### Features

* **release:** publish sync artifacts through JitPack with semantic-release ([e628ecf](https://github.com/gazon1/sync-engine/commit/e628ecf71a43b75359334d424e5255d3f5b13347))

The `v0.1.0` tag is the migration baseline that semantic-release starts from; it marks the
state before the release automation took over and is not a published release.
