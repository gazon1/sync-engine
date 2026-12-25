// Resolves the safe release state for a publish run and verifies it again immediately
// before semantic-release runs.
//
// Three states are allowed:
//   1. normal   - origin/main is the verified CI commit (github.sha);
//   2. recovery - origin/main is exactly one commit whose only parent is the verified CI
//                  commit, whose message is "chore(release): X.Y.Z [skip ci]", whose
//                  gradle.properties version matches X.Y.Z, and whose tag vX.Y.Z does
//                  not exist yet.
//   3. completed - the same release commit exists and its tag vX.Y.Z exists as well, so
//                  the release was published and only the post-release verification is
//                  missing. The release commit may be followed by further commits on
//                  main; the state still resolves to the release commit, because that is
//                  the commit the release contract belongs to.
//
// Anything else is rejected. The same inspectReleaseState function is used by both the
// resolve and verify CLI modes (and by scripts/release/semantic-release-recovery-guard.cjs),
// so the state contract lives in one place.
const { spawnSync } = require("node:child_process");

const RELEASE_MESSAGE_PATTERN =
    /^chore\(release\): ((?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)) \[skip ci\]$/;

function runGit(cwd, args, { allowFailure = false } = {}) {
    const result = spawnSync("git", args, { cwd, encoding: "utf8" });
    if (result.error) {
        throw result.error;
    }
    if (result.status !== 0 && !allowFailure) {
        const detail = (result.stderr || result.stdout || "").trim();
        throw new Error(`git ${args.join(" ")} failed: ${detail}`);
    }
    return result;
}

function gitOutput(cwd, args) {
    return runGit(cwd, args).stdout.trim();
}

function fetchRemoteState(cwd) {
    runGit(cwd, [
        "fetch",
        "--prune",
        "--force",
        "origin",
        "+refs/heads/main:refs/remotes/origin/main",
    ]);
    runGit(cwd, ["fetch", "--force", "--tags", "origin"]);
}

function parseReleaseMessage(message) {
    const trimmed = String(message).trim();
    const match = RELEASE_MESSAGE_PATTERN.exec(trimmed);
    if (!match) {
        return null;
    }
    return { version: match[1], tag: `v${match[1]}`, message: trimmed };
}

function tagExists(cwd, tag) {
    const result = runGit(
        cwd,
        ["show-ref", "--verify", "--quiet", `refs/tags/${tag}`],
        { allowFailure: true }
    );
    return result.status === 0;
}

// The commit a tag points at. A tag may be annotated, so the peeled commit is read.
function tagCommit(cwd, tag) {
    const result = runGit(cwd, ["rev-list", "-n", "1", `refs/tags/${tag}`], {
        allowFailure: true,
    });
    if (result.status !== 0) {
        return null;
    }
    const commit = result.stdout.trim();
    return commit || null;
}

// The version of a commit, read from the `version` property of its gradle.properties.
// That property is the single version source of every publication of this repository and
// is kept in sync by scripts/release/semantic-release-version-sync.cjs.
function versionNameAt(cwd, commit) {
    const result = runGit(cwd, ["show", `${commit}:gradle.properties`], {
        allowFailure: true,
    });
    if (result.status !== 0) {
        return null;
    }
    const match = /^version=(.*)$/m.exec(result.stdout);
    return match ? match[1].trim() : null;
}

function inspectReleaseState({ cwd, targetSha, fetch = false, mainRef = "refs/remotes/origin/main" }) {
    if (!targetSha) {
        throw new Error("target SHA (github.sha) is required");
    }
    if (fetch) {
        fetchRemoteState(cwd);
    }
    const mainTip = gitOutput(cwd, ["rev-parse", "--verify", mainRef]);
    if (mainTip === targetSha) {
        return {
            mode: "normal",
            targetSha,
            mainTip,
            checkoutSha: mainTip,
            version: "",
            tag: "",
        };
    }

    // The release commit is the first commit after the verified CI commit on main. Later
    // commits (a documentation commit, a merge commit) may follow it: they do not change
    // the release, and the release contract of the tag belongs to the release commit.
    const afterTarget = gitOutput(cwd, ["rev-list", "--reverse", `${targetSha}..${mainTip}`])
        .split("\n")
        .filter(Boolean);
    if (afterTarget.length === 0) {
        throw new Error(
            `origin/main ${mainTip} is neither the verified commit ${targetSha} nor a commit after it`
        );
    }
    const releaseCommit = afterTarget[0];

    // The release commit is only allowed directly on top of the verified SHA.
    const parentsLine = gitOutput(cwd, ["rev-list", "--parents", "-n", "1", releaseCommit]);
    const fields = parentsLine.split(/\s+/).filter(Boolean);
    if (fields.length !== 2 || fields[1] !== targetSha) {
        throw new Error(
            `origin/main ${mainTip} is neither the verified commit ${targetSha} nor a single ` +
                `release commit whose only parent is ${targetSha}`
        );
    }

    const rawMessage = runGit(cwd, ["log", "-1", "--format=%B", releaseCommit]).stdout;
    const parsed = parseReleaseMessage(rawMessage);
    if (!parsed) {
        throw new Error(
            `origin/main ${mainTip} is not a recognized release commit: expected message ` +
                `"chore(release): X.Y.Z [skip ci]", found ${JSON.stringify(rawMessage.trim())}`
        );
    }
    const versionName = versionNameAt(cwd, releaseCommit);
    if (versionName !== parsed.version) {
        throw new Error(
            `release commit ${releaseCommit} names version ${parsed.version} but its ` +
                `gradle.properties version is ${versionName === null ? "(missing)" : versionName}`
        );
    }

    if (tagExists(cwd, parsed.tag)) {
        // The release was published: the tag exists. The run may only verify it, never
        // publish it a second time.
        const tagged = tagCommit(cwd, parsed.tag);
        if (tagged !== releaseCommit) {
            throw new Error(
                `release tag ${parsed.tag} points at ${tagged || "(unknown)"}, not at the ` +
                    `release commit ${releaseCommit}; refusing to continue`
            );
        }
        return {
            mode: "completed",
            targetSha,
            mainTip,
            checkoutSha: releaseCommit,
            version: parsed.version,
            tag: parsed.tag,
        };
    }

    // An unfinished release is only recoverable while it is the tip of main: semantic-release
    // continues from the tip of main and pushes the tag from there.
    if (releaseCommit !== mainTip) {
        throw new Error(
            `release commit ${releaseCommit} is not the tip of origin/main (${mainTip}); ` +
                `an unfinished release can only be recovered from the tip of main`
        );
    }

    return {
        mode: "recovery",
        targetSha,
        mainTip,
        checkoutSha: releaseCommit,
        version: parsed.version,
        tag: parsed.tag,
    };
}

function verifyReleaseState({
    cwd,
    targetSha,
    expectedMode,
    expectedMainTip,
    expectedCheckoutSha,
    expectedVersion,
    fetch = true,
}) {
    const state = inspectReleaseState({ cwd, targetSha, fetch });
    if (state.mode !== expectedMode) {
        throw new Error(
            `release state changed from ${expectedMode} to ${state.mode}; refusing to continue`
        );
    }
    if (state.mainTip !== expectedMainTip) {
        throw new Error(
            `origin/main moved from ${expectedMainTip} to ${state.mainTip}; refusing to continue the release`
        );
    }
    if (state.checkoutSha !== expectedCheckoutSha) {
        throw new Error(
            `resolved checkout commit ${state.checkoutSha} does not match expected ${expectedCheckoutSha}`
        );
    }
    if (state.version !== (expectedVersion || "")) {
        throw new Error(
            `release version changed from ${expectedVersion || "(none)"} to ` +
                `${state.version || "(none)"}; refusing to continue`
        );
    }
    const head = gitOutput(cwd, ["rev-parse", "HEAD"]);
    if (head !== expectedCheckoutSha) {
        throw new Error(
            `HEAD ${head} is not the resolved release commit ${expectedCheckoutSha}`
        );
    }
    return state;
}

function parseArgs(argv) {
    const args = {};
    for (let index = 0; index < argv.length; index += 1) {
        const token = argv[index];
        if (!token.startsWith("--")) {
            throw new Error(`unexpected argument ${token}`);
        }
        const name = token.slice(2);
        const next = argv[index + 1];
        if (next === undefined) {
            throw new Error(`missing value for --${name}`);
        }
        args[name] = next;
        index += 1;
    }
    return args;
}

function printState(state) {
    process.stdout.write(
        [
            `mode=${state.mode}`,
            `main_tip=${state.mainTip}`,
            `checkout_sha=${state.checkoutSha}`,
            `version=${state.version}`,
            `tag=${state.tag}`,
        ].join("\n") + "\n"
    );
}

if (require.main === module) {
    try {
        const [mode, ...rest] = process.argv.slice(2);
        const args = parseArgs(rest);
        if (mode === "resolve") {
            const state = inspectReleaseState({
                cwd: process.cwd(),
                targetSha: args["target-sha"],
                fetch: true,
            });
            printState(state);
        } else if (mode === "verify") {
            const state = verifyReleaseState({
                cwd: process.cwd(),
                targetSha: args["target-sha"],
                expectedMode: args["expected-mode"],
                expectedMainTip: args["expected-main-tip"],
                expectedCheckoutSha: args["expected-checkout-sha"],
                expectedVersion: args["expected-version"],
                fetch: true,
            });
            printState(state);
        } else {
            throw new Error(
                "usage: semantic-release-release-state.cjs <resolve|verify> --target-sha <sha> ..."
            );
        }
    } catch (error) {
        process.stderr.write(`release-state: ${error.message}\n`);
        process.exit(1);
    }
}

module.exports = {
    RELEASE_MESSAGE_PATTERN,
    fetchRemoteState,
    gitOutput,
    inspectReleaseState,
    parseReleaseMessage,
    runGit,
    tagCommit,
    tagExists,
    verifyReleaseState,
    versionNameAt,
};
