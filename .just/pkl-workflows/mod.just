# ==============================================================================
# 🧱 WORKFLOWS — the GitHub Actions workflows are generated from Pkl
# ==============================================================================
#
# The editable source of every workflow under `.github/workflows/` is a Pkl
# module under `.github/pkl/`. These recipes are the only supported way to
# change a workflow: edit the Pkl source, then regenerate.
#
#   just workflows          -> regenerate the committed YAML
#   just workflows-check    -> fail if the committed YAML is stale (read-only)
#   just actions-lock       -> pin an action to a commit in the lock file
#
# The generator writes to a temporary directory first and replaces the
# committed files only after every workflow has been produced and checked, so
# a failed evaluation never leaves half a workflow set behind. The check mode
# writes nothing at all: CI runs it, and a CI job that fixes the tree teaches
# nobody to run the generator.
#
# See `docs/architecture/workflow-sources.md` for the whole story.

[group('workflows')]
[doc('Regenerate the GitHub Actions workflows from their Pkl sources')]
[working-directory(justfile_directory())]
generate:
    python3 scripts/pkl-workflows.py generate

[group('workflows')]
[doc('Fail if the committed workflows are not what the Pkl sources produce')]
[working-directory(justfile_directory())]
check:
    python3 scripts/pkl-workflows.py check

[group('workflows')]
[doc('Run the Pkl tests of the workflow sources')]
[working-directory(justfile_directory())]
test:
    python3 scripts/pkl-workflows.py test

[group('workflows')]
[doc('Pin a third-party action to a commit (e.g. `just actions-lock actions/checkout@v7`)')]
[working-directory(justfile_directory())]
lock action="":
    python3 scripts/update-actions-lock.py {{action}}
