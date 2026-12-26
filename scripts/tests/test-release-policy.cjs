// Release policy tests for semantic-release and the local plugins.
//
// Runs offline: the semantic-release integration scenarios use a temporary git repository
// and a local bare remote (file://), with the GitHub publishing plugin removed from the
// copied config. Everything else (commit analyzer, release-notes generator, changelog,
// version sync, git commit/push, notes limit, tag) is the real release toolchain.
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { spawnSync } = require("node:child_process");

const ROOT = path.resolve(__dirname, "..", "..");
const read = (relative) => fs.readFileSync(path.join(ROOT, relative), "utf8");
const readJson = (relative) => JSON.parse(read(relative));

const versionSync = require(path.join(ROOT, "scripts/release/semantic-release-version-sync.cjs"));
const notesLimit = require(path.join(ROOT, "scripts/release/semantic-release-notes-limit.cjs"));

const BASELINE_TAG = "v0.1.0";

let passed = 0;
function pass(name) {
    console.log(`ok   - ${name}`);
    passed += 1;
}

async function test(name, fn) {
    try {
        await fn();
        pass(name);
    } catch (error) {
        console.error(`FAIL - ${name}`);
        console.error(error && error.stack ? error.stack : error);
        process.exitCode = 1;
    }
}

function loadReleaserc() {
    return readJson(".releaserc.json");
}

function pluginEntry(config, pluginName) {
    return (config.plugins || []).find((entry) =>
        Array.isArray(entry) ? entry[0] === pluginName : entry === pluginName
    );
}

function pluginConfig(config, pluginName) {
    const entry = pluginEntry(config, pluginName);
    assert.ok(entry, `missing plugin ${pluginName}`);
    return Array.isArray(entry) ? entry[1] || {} : {};
}

function runProcess(command, args, options = {}) {
    const result = spawnSync(command, args, {
        encoding: "utf8",
        ...options,
    });
    if (result.error) {
        throw result.error;
    }
    return result;
}

// A temporary git repository with a local bare remote. It carries the real release
// configuration and the real local plugins, so the scenarios below exercise the same code
// path as a publication run - only the GitHub publication plugin is removed, because there
// is no GitHub release to create in a test.
function createReleaseFixture() {
    const temp = fs.mkdtempSync(path.join(os.tmpdir(), "sync-engine-release-"));
    const work = path.join(temp, "work");
    const origin = path.join(temp, "origin.git");
    fs.mkdirSync(work, { recursive: true });
    const env = { ...process.env, NODE_ENV: "development" };
    for (const variable of [
        "CI",
        "GITHUB_ACTIONS",
        "GITHUB_TOKEN",
        "GH_TOKEN",
        "GITHUB_REF",
        "GITHUB_EVENT_NAME",
    ]) {
        delete env[variable];
    }
    const git = (args, allowFailure = false) => {
        const result = runProcess("git", args, { cwd: work, env });
        if (result.status !== 0 && !allowFailure) {
            throw new Error(`git ${args.join(" ")} failed:\n${result.stdout}\n${result.stderr}`);
        }
        return result.stdout.trim();
    };
    const config = loadReleaserc();
    config.plugins = config.plugins.filter((entry) => {
        const name = Array.isArray(entry) ? entry[0] : entry;
        return name !== "@semantic-release/github";
    });
    // The release configuration pushes with the deploy key of the repository, so the
    // scenario runs against the local bare remote instead.
    config.repositoryUrl = origin;
    fs.writeFileSync(path.join(work, ".releaserc.json"), JSON.stringify(config, null, 2));
    const gitPlugin = pluginConfig(config, "@semantic-release/git");
    for (const file of gitPlugin.assets) {
        const target = path.join(work, file);
        fs.mkdirSync(path.dirname(target), { recursive: true });
        fs.copyFileSync(path.join(ROOT, file), target);
    }
    fs.mkdirSync(path.join(work, "scripts"), { recursive: true });
    fs.cpSync(path.join(ROOT, "scripts/release"), path.join(work, "scripts/release"), {
        recursive: true,
    });
    git(["init", "-q", "-b", "main"]);
    git(["config", "user.email", "release-test@example.invalid"]);
    git(["config", "user.name", "release test"]);
    git(["add", "-A"]);
    git(["commit", "-q", "-m", "chore: baseline"]);
    git(["tag", BASELINE_TAG]);
    const bareInit = runProcess(
        "git",
        ["init", "-q", "--bare", "--initial-branch=main", origin],
        { env }
    );
    assert.equal(bareInit.status, 0, bareInit.stderr);
    git(["remote", "add", "origin", `file://${origin}`]);
    git(["push", "-q", "origin", "main", "--tags"]);

    let fileIndex = 0;
    const commit = (message, files = {}) => {
        const entries = Object.entries(files);
        if (entries.length === 0) {
            fileIndex += 1;
            fs.writeFileSync(path.join(work, `change-${fileIndex}.txt`), `${fileIndex}\n`);
        } else {
            for (const [relative, content] of entries) {
                fs.writeFileSync(path.join(work, relative), content);
            }
        }
        git(["add", "-A"]);
        git(["commit", "-q", "-m", message]);
    };
    const release = (extraEnv = {}) =>
        runProcess(
            path.join(ROOT, "node_modules/.bin/semantic-release"),
            ["--no-ci", "-r", `file://${origin}`],
            { cwd: work, env: { ...env, ...extraEnv }, timeout: 180000 }
        );
    const runState = (mode, args = []) =>
        runProcess(
            process.execPath,
            [path.join(ROOT, "scripts/release/semantic-release-release-state.cjs"), mode, ...args],
            { cwd: work, env, timeout: 120000 }
        );
    const cleanup = () => fs.rmSync(temp, { recursive: true, force: true });
    return { work, origin, env, git, commit, release, runState, cleanup };
}

async function main() {
    await test("pinned release toolchain and lockfile are consistent", () => {
        const pkg = readJson("package.json");
        const lock = readJson("package-lock.json");
        assert.equal(pkg.private, true);
        assert.equal(pkg.repository.url, "https://github.com/gazon1/sync-engine.git");
        assert.equal(pkg.engines.node, ">=26.13.0");
        assert.deepEqual(pkg.scripts, {
            release: "semantic-release",
            "release:dry-run": "semantic-release --dry-run --no-ci",
            "lint:commits": "commitlint --from origin/main --to HEAD",
        });
        assert.equal(pkg.commitlint, undefined, "the commitlint config lives in commitlint.config.js");
        assert.deepEqual(pkg.devDependencies, {
            "@commitlint/cli": "21.3.0",
            "@commitlint/config-conventional": "21.3.0",
            "@semantic-release/changelog": "8.0.0",
            "@semantic-release/commit-analyzer": "14.0.0",
            "@semantic-release/git": "12.0.0",
            "@semantic-release/github": "13.0.0",
            "@semantic-release/release-notes-generator": "15.0.1",
            "semantic-release": "26.0.2",
        });
        assert.equal(lock.lockfileVersion, 3);
        assert.deepEqual(lock.packages[""].devDependencies, pkg.devDependencies);
        assert.equal(lock.packages[""].engines.node, pkg.engines.node);
        for (const [name, version] of Object.entries(pkg.devDependencies)) {
            const entry = lock.packages[`node_modules/${name}`];
            assert.ok(entry, `lockfile is missing ${name}`);
            assert.equal(entry.version, version, `lockfile pins ${name} to ${entry.version}`);
        }
        assert.match(read("mise.toml"), /^\s*node\s*=\s*"26\.15\.0"\s*$/m);
        assert.match(read("CONTRIBUTING.md"), /Conventional Commits/);
    });

    await test("the commitlint policy accepts the messages of this repository", () => {
        const config = require(path.join(ROOT, "commitlint.config.js"));
        assert.deepEqual(config.extends, ["@commitlint/config-conventional"]);
        assert.deepEqual(config.rules["type-enum"][2], [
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
        ]);
        const ignored = (message) => config.ignores.some((rule) => rule(message));
        assert.equal(ignored("."), true, "a placeholder message is ignored");
        assert.equal(ignored(","), true, "a placeholder message is ignored");
        assert.equal(ignored("Merge branch 'main' into 4-5"), true, "a merge commit is ignored");
        assert.equal(ignored("feat(sync-engine): push a patch"), false, "a real message is checked");
        assert.equal(ignored(""), false, "an empty message is checked");

        const lint = (message) =>
            runProcess(path.join(ROOT, "node_modules/.bin/commitlint"), [], {
                cwd: ROOT,
                input: `${message}\n`,
                encoding: "utf8",
            });
        assert.equal(lint("feat(sync-engine): push a patch").status, 0, "a conventional message passes");
        assert.equal(lint("spec(sync-contract): close an API edge case").status, 0, "the spec type passes");
        assert.notEqual(lint("push a patch").status, 0, "a message without a type fails");
        assert.notEqual(lint("").status, 0, "an empty message fails");
    });

    await test("the commitlint policy does not limit the length of the header", () => {
        const config = require(path.join(ROOT, "commitlint.config.js"));
        assert.deepEqual(
            config.rules["header-max-length"],
            [0, "always"],
            "the length of the header is the only rule that is switched off",
        );
        assert.deepEqual(
            config.extends,
            ["@commitlint/config-conventional"],
            "the Conventional Commits preset stays in force",
        );

        const lint = (message) =>
            runProcess(path.join(ROOT, "node_modules/.bin/commitlint"), [], {
                cwd: ROOT,
                input: message + "\n",
                encoding: "utf8",
            });

        // A header that states the whole subject of the change is longer than
        // the 100 characters the preset allows, and it is accepted.
        const longHeader =
            "feat(sync-engine): a very long subject that states the whole subject of the " +
            "change and goes well past one hundred characters to prove the limit is gone";
        assert.ok(longHeader.length > 100, "the header of the case is longer than 100 characters");
        assert.equal(lint(longHeader).status, 0, "a long conventional header passes");
        assert.equal(lint("feat(sync-engine): a patch").status, 0, "a short header still passes");

        // Every other rule of the preset still holds: the message has to be a
        // conventional commit, and only the length of its header is free.
        assert.notEqual(lint("push a patch").status, 0, "a message without a type fails");
        assert.notEqual(
            lint("unknown(sync-engine): a patch").status,
            0,
            "a message with a type outside the list fails",
        );
        assert.notEqual(lint("feat(sync-engine):").status, 0, "a message without a subject fails");
        assert.notEqual(
            lint("feat(sync-engine): a patch.").status,
            0,
            "a subject with a full stop fails",
        );
        assert.notEqual(
            lint("feat(sync-engine): a patch\n\n" + "x".repeat(150)).status,
            0,
            "a long line of the body still fails",
        );
    });

    await test("no competing manual release mechanism exists", () => {
        for (const removed of [
            ".github/workflows/release.yml",
            ".github/workflows/publish.yml",
            "cliff.toml",
            "scripts/release-version.sh",
            "scripts/test-release-version.sh",
        ]) {
            assert.equal(fs.existsSync(path.join(ROOT, removed)), false, `${removed} must not exist`);
        }
        const build = read(".github/workflows/build.yml");
        assert.doesNotMatch(build, /release-version\.sh/);
        assert.match(build, /release-policy:/);
        assert.match(build, /scripts\/test-release-policy\.sh/);
        // The release job calls the reusable workflow, and only for a push to main.
        assert.match(
            build,
            /release:\n\s+name: Semantic release\n\s+if: github\.event_name == 'push' && github\.ref == 'refs\/heads\/main'\n\s+uses: \.\/\.github\/workflows\/semantic-release\.yml/
        );
        // The release job consumes the required CI gate, it does not replace it, and the
        // gate waits for the release policy lane as well.
        assert.match(build, /name: CI gate/);
        const gate = build.slice(build.indexOf("  ci-gate:"));
        assert.match(gate, /needs:\n(?:\s+- [a-z-]+\n)*\s+- release-policy/);
        const release = build.slice(build.indexOf("  release:"));
        assert.match(release, /needs:\n\s+- ci-gate/);
    });

    await test(".releaserc.json encodes the release policy", () => {
        const config = loadReleaserc();
        assert.deepEqual(config.branches, ["main"]);
        assert.equal(config.tagFormat, "v${version}");
        // The release pushes with the deploy key of the repository, so the release uses the
        // SSH URL of the repository and not an HTTPS URL with a token in it.
        assert.equal(config.repositoryUrl, "git@github.com:gazon1/sync-engine.git");
        const analyzer = pluginConfig(config, "@semantic-release/commit-analyzer");
        assert.equal(analyzer.preset, "angular");
        assert.deepEqual(analyzer.releaseRules, [
            { type: "feat", release: "minor" },
            { type: "fix", release: "patch" },
            { type: "perf", release: "patch" },
            { breaking: true, release: "major" },
            { type: "docs", release: false },
            { type: "chore", release: false },
            { type: "ci", release: false },
            { revert: true, release: false },
        ]);
        const parserOpts = {
            headerPattern: "^(\\w*)(?:\\(([\\w$@.\\-*/ ]*)\\))?: (.*)$",
            headerCorrespondence: ["type", "scope", "subject"],
            breakingHeaderPattern: "^(\\w*)(?:\\(([\\w$@.\\-*/ ]*)\\))?!: (.*)$",
        };
        assert.deepEqual(analyzer.parserOpts, parserOpts);
        assert.deepEqual(
            pluginConfig(config, "@semantic-release/release-notes-generator").parserOpts,
            parserOpts
        );

        // The changelog decision is explicit: one committed changelog, one writer.
        const changelog = pluginConfig(config, "@semantic-release/changelog");
        assert.equal(changelog.changelogFile, "CHANGELOG.md");
        const changelogFile = read("CHANGELOG.md");
        assert.ok(
            changelogFile.startsWith(changelog.changelogTitle),
            "the committed changelog must start with the configured changelogTitle"
        );
        assert.match(changelog.changelogTitle, /pre-stable/);

        assert.ok(pluginEntry(config, "./scripts/release/semantic-release-version-sync.cjs"));
        const git = pluginConfig(config, "@semantic-release/git");
        for (const required of [
            "gradle.properties",
            "README.md",
            "CHANGELOG.md",
            ...versionSync.VERSIONED_DOCS.filter((file) => file !== "README.md"),
        ]) {
            assert.ok(git.assets.includes(required), `git assets must include ${required}`);
        }
        assert.match(git.message, /chore\(release\):/);
        assert.match(git.message, /\[skip ci\]/);

        assert.ok(pluginEntry(config, "./scripts/release/semantic-release-notes-limit.cjs"));
        const github = pluginConfig(config, "@semantic-release/github");
        assert.equal(github.draftRelease, false);
        assert.equal(github.successComment, false);
        assert.equal(github.failComment, false);
        assert.deepEqual(github.assets, []);

        const pluginIndex = (name) =>
            config.plugins.findIndex((entry) =>
                Array.isArray(entry) ? entry[0] === name : entry === name
            );
        // The changelog is written from the full notes; the git commit updates gitHead and
        // regenerates notes; the limit plugin runs last so the GitHub release body is bounded.
        assert.ok(pluginIndex("@semantic-release/changelog") < pluginIndex("@semantic-release/git"));
        assert.ok(
            pluginIndex("./scripts/release/semantic-release-recovery-guard.cjs") <
                pluginIndex("@semantic-release/changelog"),
            "recovery guard must run before the changelog prepare hook"
        );
        assert.ok(
            pluginIndex("@semantic-release/git") <
                pluginIndex("./scripts/release/semantic-release-notes-limit.cjs")
        );
        assert.ok(
            pluginIndex("./scripts/release/semantic-release-notes-limit.cjs") <
                pluginIndex("@semantic-release/github")
        );
    });

    await test("the release workflow separates dry run from publication", () => {
        const workflow = read(".github/workflows/semantic-release.yml");
        assert.match(workflow, /workflow_call:/);
        assert.match(workflow, /publish:/);
        assert.match(workflow, /workflow_dispatch:/);
        assert.match(workflow, /Only a push to main may publish/);
        assert.match(workflow, /npx semantic-release --dry-run --no-ci/);
        assert.match(workflow, /npx semantic-release/);
        assert.match(workflow, /contents: read/);
        assert.match(workflow, /contents: write/);
        assert.match(workflow, /fetch-depth: 0/);
        assert.match(workflow, /cancel-in-progress: false/);
        // The baseline tag is required: without it semantic-release would calculate 1.0.0.
        assert.match(workflow, /Require the migration baseline tag/);
        assert.match(workflow, /refs\/tags\/v0\.1\.0/);
        assert.match(workflow, /Resolve release state/);
        assert.match(workflow, /semantic-release-release-state\.cjs resolve/);
        assert.match(workflow, /Check out the verified or recovery commit/);
        assert.match(workflow, /git checkout --detach/);
        assert.match(workflow, /Verify release state immediately before release/);
        assert.match(workflow, /semantic-release-release-state\.cjs verify/);
        assert.match(workflow, /RELEASE_MODE:/);
        assert.match(workflow, /RELEASE_TARGET_SHA:/);
        assert.match(workflow, /RELEASE_MAIN_TIP:/);
        assert.match(workflow, /RELEASE_CHECKOUT_SHA:/);
        assert.match(workflow, /RELEASE_VERSION:/);
        // A release that is already published is verified, never published a second time.
        assert.match(workflow, /if: steps\.release-state\.outputs\.mode != 'completed'/);
        assert.match(workflow, /name: Ensure the GitHub release exists/);
        const resolveIndex = workflow.indexOf("semantic-release-release-state.cjs resolve");
        const checkoutIndex = workflow.indexOf("git checkout --detach");
        const verifyIndex = workflow.indexOf("semantic-release-release-state.cjs verify");
        const createIndex = workflow.indexOf("name: Create the release");
        assert.ok(resolveIndex >= 0, "workflow must resolve the release state before publishing");
        assert.ok(resolveIndex < checkoutIndex, "workflow must check out the resolved commit");
        assert.ok(checkoutIndex < verifyIndex, "workflow must verify state after the checkout");
        assert.ok(verifyIndex < createIndex, "workflow must verify state before semantic-release");
        const dispatchSection = workflow.slice(
            workflow.indexOf("  workflow_dispatch:"),
            workflow.indexOf("\nconcurrency:")
        );
        assert.doesNotMatch(
            dispatchSection,
            /inputs:/,
            "manual dispatch must remain a dry run without publish inputs"
        );
        // The post-release verification is part of the release, not a separate manual step.
        assert.match(workflow, /Verify the tagged release from a clean JitPack consumer/);
        assert.match(workflow, /JITPACK_VERSION="\$TAG" scripts\/test-jitpack-consumer\.sh/);
        assert.match(workflow, /git describe --tags --exact-match HEAD/);
        assert.match(workflow, /socketTimeout=300000/);
        // No second distribution path, no signing, no Maven Central.
        assert.doesNotMatch(
            workflow,
            /RELEASE_APP|create-github-app-token|Maven Central|SONATYPE|SIGNING_|packages: write/
        );
    });

    await test("a published release can be verified again without publishing anything", () => {
        const workflow = read(".github/workflows/verify-release.yml");
        assert.match(workflow, /workflow_dispatch:/);
        assert.match(workflow, /contents: read/);
        // The verification writes nothing: it is not a second publication path.
        assert.doesNotMatch(workflow, /contents: write/);
        assert.doesNotMatch(workflow, /semantic-release|RELEASE_DEPLOY_KEY|deploy key/);
        // Only a release tag may be verified, and the tag is the checkout.
        assert.ok(
            workflow.includes("'^v[0-9]+\\.[0-9]+\\.[0-9]+$'"),
            "the verification must accept a release tag only"
        );
        assert.match(workflow, /ref: \$\{\{ inputs\.tag \}\}/);
        // The proof is the same one the publication runs.
        assert.match(workflow, /JITPACK_VERSION="\$RELEASE_TAG" scripts\/test-jitpack-consumer\.sh/);
        assert.match(workflow, /socketTimeout=300000/);
        // The retry path is documented, not only implemented.
        const releasing = read("docs/releasing.md");
        assert.match(releasing, /verify-release\.yml/);
        assert.match(releasing, /completed/);
        assert.match(read("docs/ci.md"), /verify-release\.yml/);
    });

    await test("the release publishes with a repository-scoped deploy key", () => {
        const workflow = read(".github/workflows/semantic-release.yml");
        const dryRun = workflow.slice(
            workflow.indexOf("  dry-run:"),
            workflow.indexOf("  release:")
        );
        const publication = workflow.slice(workflow.indexOf("  release:"));

        // The release commit and the release tag are pushed with the deploy key of the
        // repository: a commit pushed with the workflow token can never satisfy the
        // required "CI gate" check of the protected branch, because GitHub runs no
        // workflows for pushes made with that token.
        assert.match(publication, /secrets\.RELEASE_DEPLOY_KEY/);
        assert.match(publication, /core\.sshCommand/);
        assert.match(
            publication,
            /git remote set-url origin "git@github\.com:\$\{\{ github\.repository \}\}\.git"/
        );
        // A broken credential fails with an actionable message before the release starts.
        assert.match(publication, /git push --dry-run --no-verify -- origin/);
        // No workflow credential may remain able to push the release.
        assert.match(publication, /persist-credentials: false/);
        assert.match(publication, /extraheader/);

        // The dry run writes nothing and therefore gets no secret at all, and no pull
        // request - in particular no fork - can reach a release credential.
        assert.doesNotMatch(dryRun, /secrets\./);
        assert.doesNotMatch(workflow, /pull_request:/);

        // The reusable workflow declares the secret it needs, and the caller passes it
        // on: a secret of the repository is not visible to a called workflow unless it is
        // declared and forwarded.
        assert.match(workflow, /secrets:\n\s+RELEASE_DEPLOY_KEY:/);
        assert.match(
            read(".github/workflows/build.yml"),
            /RELEASE_DEPLOY_KEY: \$\{\{ secrets\.RELEASE_DEPLOY_KEY \}\}/
        );

        // The GitHub Release itself is still created with the workflow token.
        assert.match(publication, /GITHUB_TOKEN: \$\{\{ github\.token \}\}/);

        // The credential model and the deviation from the reference implementation are
        // documented, not left to the workflow file.
        const releasing = read("docs/releasing.md");
        assert.match(releasing, /RELEASE_DEPLOY_KEY/);
        assert.match(releasing, /deploy key/i);
        assert.match(releasing, /Required status check "CI gate" is expected/);
        assert.match(read("docs/adr/0003-jitpack-semantic-release.md"), /deploy key/i);
    });

    await test("the release policy is documented, including the pre-1.0 policy", () => {
        const releasing = read("docs/releasing.md");
        assert.match(releasing, /Conventional Commits/);
        assert.match(releasing, /feat.*minor/s);
        assert.match(releasing, /fix.*patch/s);
        assert.match(releasing, /breaking.*major/is);
        assert.match(releasing, /pre-1\.0|pre-stable/i);
        assert.match(
            releasing,
            /https:\/\/jitpack\.io\/com\/github\/gazon1\/sync-engine\/<tag>\/build\.log/
        );
        assert.match(releasing, /com\.github\.gazon1\.sync-engine:sync-contract/);
        assert.match(releasing, /com\.github\.gazon1\.sync-engine:sync-engine/);
        assert.match(read("README.md"), /pre-stable|pre-1\.0/i);
    });

    await test("version-sync rewrites the Gradle version and the current release references", () => {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), "sync-engine-version-sync-"));
        try {
            const write = (relative, content) => {
                const target = path.join(dir, relative);
                fs.mkdirSync(path.dirname(target), { recursive: true });
                fs.writeFileSync(target, content);
            };
            write("gradle.properties", "version=0.1.0-SNAPSHOT\nother=value\n");
            write(
                "README.md",
                [
                    "# Sync Engine",
                    "",
                    versionSync.RELEASE_BLOCK_START,
                    "No tagged release has been published yet.",
                    versionSync.RELEASE_BLOCK_END,
                    "",
                    '    implementation("com.github.gazon1.sync-engine:sync-contract:v0.1.0")',
                    '    implementation("com.github.gazon1.sync-engine:sync-engine:v0.1.0")',
                    '    // historical note: dev.brewkits:sync-engine:2.5.1',
                ].join("\n") + "\n"
            );
            write(
                "docs/releasing.md",
                'The coordinate is `com.github.gazon1.sync-engine:sync-contract:v0.1.0`.\n'
            );

            const changed = versionSync.prepare(
                {},
                { cwd: dir, nextRelease: { version: "9.8.7" }, logger: null }
            );
            assert.deepEqual(changed.sort(), ["README.md", "docs/releasing.md", "gradle.properties"].sort());

            assert.equal(
                fs.readFileSync(path.join(dir, "gradle.properties"), "utf8"),
                "version=9.8.7\nother=value\n"
            );

            const readme = fs.readFileSync(path.join(dir, "README.md"), "utf8");
            assert.match(readme, /sync-contract:v9\.8\.7/);
            assert.match(readme, /sync-engine:v9\.8\.7/);
            assert.match(readme, /The latest published release is \*\*v9\.8\.7\*\*/);
            // Unrelated references are never touched.
            assert.match(readme, /dev\.brewkits:sync-engine:2\.5\.1/);
            assert.doesNotMatch(readme, /No tagged release has been published yet/);

            assert.match(
                fs.readFileSync(path.join(dir, "docs/releasing.md"), "utf8"),
                /sync-contract:v9\.8\.7/
            );

            // The operation is idempotent: a rerun of the release must not change a file.
            assert.deepEqual(
                versionSync.prepare({}, { cwd: dir, nextRelease: { version: "9.8.7" }, logger: null }),
                []
            );
        } finally {
            fs.rmSync(dir, { recursive: true, force: true });
        }
    });

    await test("every current documentation coordinate is covered by version-sync", () => {
        for (const file of versionSync.VERSIONED_DOCS) {
            const content = read(file);
            const synced = versionSync.syncCoordinates(content, "9.9.9");
            // Every coordinate that carries a concrete version is rewritten; a coordinate that
            // carries a placeholder (<tag>) is left alone, because it is not a version claim.
            for (const match of content.matchAll(
                /com\.github\.gazon1\.sync-engine:[A-Za-z0-9._-]+:v?(\d+\.\d+\.\d+)/g
            )) {
                assert.match(
                    synced,
                    new RegExp(
                        `com\\.github\\.gazon1\\.sync-engine:[A-Za-z0-9._-]+:v9\\.9\\.9`
                    ),
                    `${file} still carries the coordinate ${match[0]} after version-sync`
                );
            }
        }

        // The README block is written by the release automation only, and it names the two
        // published modules - no other module may appear in a consumer coordinate.
        const block = versionSync.renderCurrentRelease("1.2.3");
        assert.match(block, /com\.github\.gazon1\.sync-engine:sync-contract:v1\.2\.3/);
        assert.match(block, /com\.github\.gazon1\.sync-engine:sync-engine:v1\.2\.3/);
        assert.doesNotMatch(block, /sync-testkit|sync-examples/);

        // The documented consumer coordinates are the JitPack ones, not the build ones.
        const releasing = read("docs/releasing.md");
        assert.match(releasing, /com\.github\.gazon1\.sync-engine:sync-contract/);
        assert.match(releasing, /com\.github\.gazon1\.sync-engine:sync-engine/);
        assert.match(releasing, /io\.github\.gazon1\.syncengine/);
    });

    await test("notes-limit applies in the standard plugin hook signature", () => {
        assert.equal(notesLimit.BODY_LIMIT, 125000);
        assert.equal(notesLimit.SAFE_LIMIT, 120000);

        const shortContext = { nextRelease: { gitTag: "v1.0.0", notes: "short notes" } };
        notesLimit.prepare({}, shortContext);
        assert.equal(shortContext.nextRelease.notes, "short notes");

        const longNotes = `${"line of notes\n".repeat(20000)}tail`;
        const longContext = {
            nextRelease: { gitTag: "v1.0.0", notes: longNotes },
            logger: { warnings: [], warn(message) { this.warnings.push(message); } },
        };
        notesLimit.prepare({}, longContext);
        assert.ok(longContext.nextRelease.notes.length <= notesLimit.SAFE_LIMIT + 300);
        assert.match(longContext.nextRelease.notes, /longer than the body GitHub accepts/);
        assert.equal(longContext.logger.warnings.length, 1);
        assert.notEqual(longContext.nextRelease.notes, longNotes);
        assert.ok(!longContext.nextRelease.notes.endsWith("line of no"));
    });

    await test("release state accepts a normal tip and rejects an unrelated commit", () => {
        const normal = createReleaseFixture();
        try {
            const target = normal.git(["rev-parse", "HEAD"]);
            const resolved = normal.runState("resolve", ["--target-sha", target]);
            assert.equal(resolved.status, 0, resolved.stderr);
            assert.match(resolved.stdout, /^mode=normal$/m);
            assert.match(resolved.stdout, new RegExp(`^main_tip=${target}$`, "m"));
            assert.match(resolved.stdout, /^version=$/m);
        } finally {
            normal.cleanup();
        }

        const unrelated = createReleaseFixture();
        try {
            const target = unrelated.git(["rev-parse", "HEAD"]);
            unrelated.commit("feat: an unrelated change");
            unrelated.git(["push", "-q", "origin", "main"]);
            const resolved = unrelated.runState("resolve", ["--target-sha", target]);
            assert.notEqual(resolved.status, 0, "an unrelated commit must be rejected");
            assert.match(
                `${resolved.stdout}\n${resolved.stderr}`,
                /neither the verified commit|single release commit|not a recognized release commit/i
            );
        } finally {
            unrelated.cleanup();
        }
    });

    await test("semantic-release publishes, tags, syncs the version and is rerunnable", async () => {
        const repo = createReleaseFixture();
        try {
            const tags = () => repo.git(["tag", "--sort=-v:refname"]).split("\n").filter(Boolean);
            const release = () => {
                const result = repo.release();
                assert.equal(
                    result.status,
                    0,
                    `semantic-release failed:\n${result.stdout}\n${result.stderr}`
                );
                return result;
            };

            repo.commit("feat: add the first feature");
            release();
            const head = repo.git(["rev-parse", "HEAD"]);
            assert.deepEqual(tags(), ["v0.2.0", BASELINE_TAG]);
            assert.equal(repo.git(["rev-parse", "v0.2.0"]), head);
            assert.equal(
                repo.git(["show", "-s", "--format=%s", "HEAD"]),
                "chore(release): 0.2.0 [skip ci]"
            );
            assert.match(
                fs.readFileSync(path.join(repo.work, "gradle.properties"), "utf8"),
                /^version=0\.2\.0$/m
            );
            // The user-facing version reference is synchronized from the same version.
            assert.match(
                fs.readFileSync(path.join(repo.work, "README.md"), "utf8"),
                /com\.github\.gazon1\.sync-engine:sync-contract:v0\.2\.0/
            );
            const changelog = fs.readFileSync(path.join(repo.work, "CHANGELOG.md"), "utf8");
            const changelogTitle = pluginConfig(loadReleaserc(), "@semantic-release/changelog").changelogTitle;
            assert.ok(changelog.startsWith(changelogTitle));
            // The heading level of a generated entry is the one of the `angular` preset
            // (a minor release is written as an H1, a patch release as an H2).
            assert.match(changelog, /^#+ \[0\.2\.0\]/m);
            assert.match(changelog, /add the first feature/);
            assert.equal(repo.git(["status", "--porcelain"]), "");

            // A rerun of the same commit publishes nothing.
            release();
            assert.equal(repo.git(["rev-parse", "HEAD"]), head);
            assert.deepEqual(tags(), ["v0.2.0", BASELINE_TAG]);

            // fix -> patch.
            repo.commit("fix: repair the release workflow");
            release();
            assert.equal(tags()[0], "v0.2.1");

            // docs and chore -> no release.
            const before = tags();
            repo.commit("docs: describe the release process");
            const docsHead = repo.git(["rev-parse", "HEAD"]);
            release();
            assert.equal(repo.git(["rev-parse", "HEAD"]), docsHead, "a docs commit must not release");
            assert.deepEqual(tags(), before);

            repo.commit("chore: tidy the repository");
            const choreHead = repo.git(["rev-parse", "HEAD"]);
            release();
            assert.equal(repo.git(["rev-parse", "HEAD"]), choreHead, "a chore commit must not release");
            assert.deepEqual(tags(), before);

            // A breaking change is a major release, also below 1.0.0.
            repo.commit("feat!: drop the old contract");
            release();
            assert.equal(tags()[0], "v1.0.0");
            assert.match(
                fs.readFileSync(path.join(repo.work, "gradle.properties"), "utf8"),
                /^version=1\.0\.0$/m
            );
            assert.equal(repo.git(["status", "--porcelain"]), "");
        } finally {
            repo.cleanup();
        }
    });

    await test("an unfinished release is recovered instead of published twice", () => {
        const repo = createReleaseFixture();
        try {
            repo.commit("feat: add the first feature");
            repo.commit("fix: repair the release workflow");
            const target = repo.git(["rev-parse", "HEAD"]);

            const first = repo.release();
            assert.equal(first.status, 0, `${first.stdout}\n${first.stderr}`);
            const releaseCommit = repo.git(["rev-parse", "HEAD"]);
            assert.equal(repo.git(["rev-parse", "v0.2.0"]), releaseCommit);
            const changelogBefore = fs.readFileSync(path.join(repo.work, "CHANGELOG.md"), "utf8");
            const propertiesBefore = fs.readFileSync(path.join(repo.work, "gradle.properties"), "utf8");
            const commitCountBefore = repo.git(["rev-list", "--count", "HEAD"]);

            // Model the failure between the release commit (pushed by @semantic-release/git)
            // and the tag: the release commit is on origin/main, the tag does not exist.
            repo.git(["tag", "-d", "v0.2.0"]);
            repo.git(["push", "-q", "origin", ":refs/tags/v0.2.0"]);

            const resolved = repo.runState("resolve", ["--target-sha", target]);
            assert.equal(resolved.status, 0, resolved.stderr);
            assert.match(resolved.stdout, /^mode=recovery$/m);
            assert.match(resolved.stdout, /^version=0\.2\.0$/m);
            const state = Object.fromEntries(
                resolved.stdout
                    .trim()
                    .split("\n")
                    .map((line) => line.split("="))
            );

            const recovered = repo.release({
                RELEASE_MODE: state.mode,
                RELEASE_TARGET_SHA: target,
                RELEASE_MAIN_TIP: state.main_tip,
                RELEASE_CHECKOUT_SHA: state.checkout_sha,
                RELEASE_VERSION: state.version,
            });
            assert.equal(recovered.status, 0, `${recovered.stdout}\n${recovered.stderr}`);
            assert.equal(repo.git(["rev-parse", "HEAD"]), releaseCommit, "no second release commit");
            assert.equal(repo.git(["rev-list", "--count", "HEAD"]), commitCountBefore);
            assert.equal(repo.git(["rev-parse", "v0.2.0"]), releaseCommit, "the tag is created again");
            assert.equal(
                fs.readFileSync(path.join(repo.work, "CHANGELOG.md"), "utf8"),
                changelogBefore,
                "the changelog must not be duplicated"
            );
            assert.equal(
                fs.readFileSync(path.join(repo.work, "gradle.properties"), "utf8"),
                propertiesBefore
            );
            assert.equal(repo.git(["status", "--porcelain"]), "");
        } finally {
            repo.cleanup();
        }
    });

    await test("a completed release is resolved as completed and never published twice", () => {
        const repo = createReleaseFixture();
        try {
            repo.commit("feat: add the first feature");
            const target = repo.git(["rev-parse", "HEAD"]);

            const release = repo.release();
            assert.equal(release.status, 0, `${release.stdout}\n${release.stderr}`);
            const releaseCommit = repo.git(["rev-parse", "HEAD"]);
            assert.equal(repo.git(["rev-parse", "v0.2.0"]), releaseCommit);

            // The release exists: the state is completed, not a recovery.
            const resolved = repo.runState("resolve", ["--target-sha", target]);
            assert.equal(resolved.status, 0, resolved.stderr);
            assert.match(resolved.stdout, /^mode=completed$/m);
            assert.match(resolved.stdout, /^version=0\.2\.0$/m);
            assert.match(resolved.stdout, /^tag=v0\.2\.0$/m);
            const state = Object.fromEntries(
                resolved.stdout
                    .trim()
                    .split("\n")
                    .map((line) => line.split("="))
            );
            assert.equal(
                state.checkout_sha,
                releaseCommit,
                "the verification runs on the release commit"
            );

            // The state is verified again immediately before the verification, exactly as
            // the workflow does it before a publication.
            const verified = repo.runState("verify", [
                "--target-sha", target,
                "--expected-mode", state.mode,
                "--expected-main-tip", state.main_tip,
                "--expected-checkout-sha", state.checkout_sha,
                "--expected-version", state.version,
            ]);
            assert.equal(verified.status, 0, verified.stderr);

            // Later commits on main do not change the release contract: the release commit
            // and its tag still carry the release.
            repo.commit("docs: describe the release process");
            repo.git(["push", "-q", "origin", "main"]);
            const afterDocs = repo.runState("resolve", ["--target-sha", target]);
            assert.equal(afterDocs.status, 0, afterDocs.stderr);
            const docsState = Object.fromEntries(
                afterDocs.stdout
                    .trim()
                    .split("\n")
                    .map((line) => line.split("="))
            );
            assert.equal(docsState.mode, "completed");
            assert.equal(docsState.checkout_sha, releaseCommit);
            assert.notEqual(docsState.main_tip, releaseCommit);

            // A tag that points at another commit is not a completed release of this commit.
            repo.git(["tag", "-f", "v0.2.0", target]);
            repo.git(["push", "-q", "--force", "origin", "refs/tags/v0.2.0"]);
            const broken = repo.runState("resolve", ["--target-sha", target]);
            assert.notEqual(broken.status, 0, "a tag on another commit must be rejected");
            assert.match(`${broken.stdout}\n${broken.stderr}`, /points at/);
        } finally {
            repo.cleanup();
        }
    });

    await test("only the two production artifacts are published", () => {
        const published = [];
        for (const module of ["sync-contract", "sync-engine", "examples", "docs"]) {
            const buildFile = path.join(ROOT, module, "build.gradle.kts");
            assert.ok(fs.existsSync(buildFile), `${module} must have a build file`);
            const content = fs.readFileSync(buildFile, "utf8");
            const applies = /id\("maven-publish"\)/.test(content);
            if (applies) {
                published.push(module);
            } else {
                assert.doesNotMatch(
                    content,
                    /publishing\s*\{/,
                    `${module} must not declare publications`
                );
            }
        }
        assert.deepEqual(published, ["sync-contract", "sync-engine"]);

        // The publication convention is shared, so the two modules cannot drift apart.
        const convention = read("gradle/library-publication.gradle.kts");
        assert.match(
            convention,
            /providers\.gradleProperty\("group"\)\.getOrElse\("io\.github\.gazon1\.syncengine"\)/
        );
        assert.match(convention, /providers\.gradleProperty\("version"\)/);

        // The build group is not the consumer group, and the root project is not published.
        assert.doesNotMatch(read("gradle.properties"), /^group=/m);
        assert.doesNotMatch(read("build.gradle.kts"), /maven-publish/);

        // The consumer fixture only knows the two published modules.
        for (const consumer of [
            "samples/jitpack-consumer/consumer-jvm/build.gradle.kts",
            "samples/jitpack-consumer/consumer-android/build.gradle.kts",
        ]) {
            const content = read(consumer);
            assert.match(content, /val jitpackGroup = "com\.github\.gazon1\.sync-engine"/);
            assert.match(content, /\$jitpackGroup:sync-contract:\$jitpackVersion/);
            assert.match(content, /\$jitpackGroup:sync-engine:\$jitpackVersion/);
            assert.doesNotMatch(content, /sync-testkit/);
            assert.doesNotMatch(content, /mavenLocal\(\)|project\("/);
        }
    });

    if (process.exitCode) {
        console.error(`\n${passed} test(s) passed, failures above`);
        process.exit(process.exitCode);
    }
    console.log(`\nall ${passed} release policy tests passed`);
}

main().catch((error) => {
    console.error(error && error.stack ? error.stack : error);
    process.exitCode = 1;
});
