# ==============================================================================
# 📜 SCRIPTS — the checks of the repository scripts
# ==============================================================================
#
# The scripts of this repository carry behaviour of their own: they generate the
# workflows, they check the executed tests and they verify the release policy.
# Their tests are part of the verification set, not a part of the Kotlin build.

[group('scripts')]
[doc('Run the contract tests of the repository scripts')]
[working-directory(justfile_directory())]
test:
    python3 -m unittest discover -s scripts/tests -p 'test_*.py'

[group('scripts')]
[doc('Verify that every third-party action is pinned to a locked commit')]
[working-directory(justfile_directory())]
action-pins:
    python3 scripts/check-action-pins.py

# The release toolchain is installed from the committed lockfile, so this recipe
# installs it from the lockfile too: a toolchain that is not the pinned one
# would calculate a different version.
#
# `npm run lint:commits` compares the commits against `origin/main`, so the
# branch has to be fetched before the recipe can answer the question.
[group('scripts')]
[doc('Run the release policy: the commit messages and the release tooling')]
[working-directory(justfile_directory())]
release-policy:
    npm ci
    npm run lint:commits
    scripts/test-release-policy.sh
