# ==============================================================================
# 🧪 TESTS — the test suites and the source checks of the library
# ==============================================================================
#
# The library has two production modules, and each of them has its own common
# test suite. They are separate recipes, because the suite of one module must
# not stand in for the suite of the other one.
#
# Every test recipe verifies that the tests really ran: a Gradle run that finds
# no test task is a green run that tested nothing, and the check of the executed
# tests is what tells the two apart.

[group('tests')]
[doc('Run the contract common tests and verify that they ran')]
[working-directory(justfile_directory())]
contract:
    ./gradlew :sync-contract:jvmTest --console=plain
    python3 scripts/check-test-results.py --label sync-contract --min-tests 1 --summary sync-contract/build/test-results/jvmTest

[group('tests')]
[doc('Run the engine common tests and verify that they ran')]
[working-directory(justfile_directory())]
engine:
    ./gradlew :sync-engine:jvmTest --console=plain
    python3 scripts/check-test-results.py --label sync-engine --min-tests 1 --summary sync-engine/build/test-results/jvmTest

[group('tests')]
[doc('Run the common tests of both production modules')]
[working-directory(justfile_directory())]
all: contract engine

[group('tests')]
[doc('Run the Detekt semantic analysis over the production modules')]
[working-directory(justfile_directory())]
detekt:
    ./gradlew detektAll --console=plain

[group('tests')]
[doc('Check the formatting of the Kotlin sources with the ktlint CLI')]
[working-directory(justfile_directory())]
ktlint-check:
    python3 scripts/ktlint-lint.py --require

[group('tests')]
[doc('Format the Kotlin sources with the ktlint CLI')]
[working-directory(justfile_directory())]
ktlint-format:
    python3 scripts/ktlint-lint.py --format

# The two halves of the same verdict: the formatting of the sources and their
# semantics. ktlint owns the formatting, Detekt owns the semantics, and the
# two are never one command.
[group('tests')]
[doc('Check the formatting and the semantics of the sources')]
[working-directory(justfile_directory())]
lint: ktlint-check detekt

[group('tests')]
[doc('Format the sources with the ktlint CLI')]
[working-directory(justfile_directory())]
format: ktlint-format
