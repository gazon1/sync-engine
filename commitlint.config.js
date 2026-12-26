// Commitlint configuration of the release automation.
//
// The commit messages are the input of the release calculation, so they follow the
// Conventional Commits rules that `semantic-release` uses as well.
//
// Two kinds of messages are not part of that policy:
//
// * merge commits, which GitHub and the branch automation of this repository write, and
// * the placeholder messages (a single `.` or `,`) that the branch automation wrote for
//   the commits of the working branches.
//
// Neither of them carries a Conventional Commits type, so neither of them takes part in
// the release calculation either. Every other message - including an empty one - is
// checked as usual.
module.exports = {
    extends: ["@commitlint/config-conventional"],
    ignores: [
        (message) => /^Merge /.test(String(message).trim()),
        (message) => /^[,.]+$/.test(String(message).trim()),
    ],
    rules: {
        // The length of the header is not a rule of this repository. The
        // Conventional Commits preset limits the header to 100 characters, and
        // that limit blocks a pull request whose title states the whole subject
        // of the change. Only the length rule is switched off: the format of
        // the message, its type and every other rule of the preset stay in
        // force, and a message that is not a conventional commit still fails.
        "header-max-length": [0, "always"],
        // `spec` marks the changes of the normative sync contract specification. The
        // type takes no part in the release calculation, exactly like `docs` and `ci`.
        "type-enum": [
            2,
            "always",
            [
                "build",
                "chore",
                "ci",
                "docs",
                "feat",
                "fix",
                "perf",
                "refactor",
                "revert",
                "spec",
                "style",
                "test",
            ],
        ],
    },
};
