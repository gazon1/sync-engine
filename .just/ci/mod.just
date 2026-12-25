# ==============================================================================
# 🧱 CI — the lanes of the pull request, locally
# ==============================================================================
#
# The pull request carries eight lanes, and the `CI gate` job aggregates their
# results. Every recipe below mirrors one lane of `.github/workflows/build.yml`
# and says which one, so a recipe that drifts from its job is visible in the
# diff of the same change that changed the job.
#
#   ci::contract-tests  -> the `contract-tests` lane
#   ci::engine-tests    -> the `engine-tests` lane
#   ci::jvm-build       -> the `jvm-build` lane
#   ci::android-compile -> the `android-compile` lane
#   ci::static-checks   -> the `static-checks` lane
#   ci::consumer        -> the `consumer` lane
#   ci::api-and-docs    -> the `api-and-docs` lane
#   ci::release-policy  -> the `release-policy` lane
#
# `ci::gate` is the local form of the `CI gate` job: it runs every lane and
# fails if one of them fails. The gate in the workflow aggregates results it
# was given; the gate here runs the lanes, because a local run cannot ask the
# workflow for results that were never produced.

[group('ci')]
[doc('The contract common tests (the `contract-tests` lane)')]
[working-directory(justfile_directory())]
contract-tests:
    just tests::contract

[group('ci')]
[doc('The engine common tests (the `engine-tests` lane)')]
[working-directory(justfile_directory())]
engine-tests:
    just tests::engine

[group('ci')]
[doc('Build the JVM artifacts and the examples (the `jvm-build` lane)')]
[working-directory(justfile_directory())]
jvm-build:
    ./gradlew :sync-contract:jvmJar :sync-engine:jvmJar :examples:assemble --console=plain

[group('ci')]
[doc('Compile the Android targets (the `android-compile` lane)')]
[working-directory(justfile_directory())]
android-compile:
    ./gradlew :sync-contract:compileAndroidMain :sync-engine:compileAndroidMain --console=plain

# The static checks of the workflow: the formatting and the semantics of the
# sources, the parity of the workflows with their Pkl sources, the policy tests
# of the repository scripts and the pins of the third-party actions.
#
# `actionlint` and `yamllint` come from mise.toml, so this lane needs the tools
# of `just setup`.
[group('ci')]
[doc('The static checks (the `static-checks` lane)')]
[working-directory(justfile_directory())]
static-checks:
    just tests::ktlint-check
    just tests::detekt
    just pkl-workflows::check
    just pkl-workflows::test
    just scripts::test
    just scripts::action-pins
    actionlint -shellcheck="$(command -v shellcheck)" .github/workflows/*.yml
    yamllint -c .yamllint.yml .github/workflows/*.yml

# The independent-consumer proof. The two production artifacts are published into
# a temporary staging repository and are then resolved by a separate Gradle build
# outside the root project, which implements its own ports and runs one
# deterministic end-to-end scenario. Nothing of this repository is on the
# consumer's classpath.
[group('ci')]
[doc('Resolve the published artifacts from an isolated consumer (the `consumer` lane)')]
[working-directory(justfile_directory())]
consumer:
    scripts/test-local-consumer.sh

# The shape of the public API and the API documentation. The binary API baseline
# is the review artifact of an intentional API change; the documentation is
# generated from the KDoc of the public declarations.
[group('ci')]
[doc('Verify the public API baseline and build the documentation (the `api-and-docs` lane)')]
[working-directory(justfile_directory())]
api-and-docs:
    ./gradlew checkKotlinAbi --console=plain
    ./gradlew :docs:dokkaGeneratePublicationHtml --console=plain

# The release policy of the workflow: the commit messages of the range against
# the Conventional Commits rules, and the policy tests of the release tooling.
# The range starts at `origin/main`, so the branch has to be fetched first.
[group('ci')]
[doc('The release automation policy (the `release-policy` lane)')]
[working-directory(justfile_directory())]
release-policy:
    just scripts::release-policy

[group('ci')]
[doc('Run every lane of the pull request (the local form of the `CI gate` job)')]
[working-directory(justfile_directory())]
gate: contract-tests engine-tests jvm-build android-compile static-checks consumer api-and-docs release-policy
