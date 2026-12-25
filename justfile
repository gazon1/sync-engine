# =============================================================================
# Sync Engine — build recipes
#
# Run `just --list` for the available commands and `just check` before every
# commit. The recipes are grouped by the question they answer:
#
#   just setup               # install the pinned tools of mise.toml
#   just check               # the full local verification
#   just ci::gate            # every lane of the pull request
#   just tests::contract     # one test suite
#   just workflows           # regenerate the workflows from their Pkl sources
#
# Module recipes: just <module>::<recipe>
#   just tests::contract
#   just ci::static-checks
#   just scripts::test
#   just pkl-workflows::check
# =============================================================================

mod tests '.just/tests'
mod ci '.just/ci'
mod scripts '.just/scripts'
mod pkl-workflows '.just/pkl-workflows'

set shell := ["bash", "-uc"]
set unstable

# ==============================================================================
# Shortcuts
# ==============================================================================

# ----- Tests -----
alias tc := tests::contract
alias te := tests::engine
alias t := tests::all

# ----- Lint and format -----
alias lint := tests::lint
alias format := tests::format
alias detekt := tests::detekt

# ----- Workflows -----
# The workflows under .github/workflows/ are generated from the Pkl sources
# under .github/pkl/. The generate recipe writes them; the check recipe only
# reports that they are stale, and that is the one CI runs.
alias workflows := pkl-workflows::generate
alias workflows-check := pkl-workflows::check
alias workflows-test := pkl-workflows::test
alias actions-lock := pkl-workflows::lock

# ==============================================================================
# 🎯 DEFAULT
# ==============================================================================
[doc('Show the available commands')]
default:
    @just --list --list-heading $'Available commands:\n' --list-prefix '  • '

# ==============================================================================
# 🔧 Setup
# ==============================================================================
[doc('Install the pinned tools of mise.toml')]
[group('setup')]
setup:
    mise install

# ==============================================================================
# 🔨 Build and verify
# ==============================================================================
[doc('Build the library, the examples and the artifacts of the JVM')]
[group('build')]
build:
    ./gradlew build

# The full local verification: every lane of the pull request, and the coverage
# floor that no lane runs. The lanes run first, because they are the cheap ones
# and they answer the question "is this change acceptable?" before the Gradle
# build answers the slower one.
[doc('The full local verification: every CI lane and the coverage floor')]
[group('build')]
check: ci::gate
    ./gradlew check

[doc('Delete the build outputs')]
[group('build')]
clean:
    ./gradlew clean

# ==============================================================================
# 📚 Documentation
# ==============================================================================
[doc('Build the API documentation')]
[group('docs')]
docs:
    ./gradlew :docs:dokkaGeneratePublicationHtml
