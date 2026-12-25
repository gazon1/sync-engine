// Copies the semantic-release version into every user-facing version reference.
//
// semantic-release is the only version calculator. This local prepare plugin
// takes `nextRelease.version` and writes it into:
//
//   * gradle.properties (`version`), which is the version source of every Gradle
//     publication of this repository (see gradle/library-publication.gradle.kts);
//   * the JitPack dependency coordinates in the installation documentation;
//   * the marked block of the README that names the current release and its coordinates.
//
// The coordinate rule is deliberately narrow: only the current JitPack coordinates
// (`com.github.gazon1.sync-engine:<module>:vX.Y.Z`, the exact Git tag) are rewritten.
// Historical notes, the migration baseline tag and prose that merely mentions a version
// are never touched, and the operation is idempotent.
//
// The plugin is a file of this repository, named by a path in .releaserc.json,
// just like the notes limit plugin. It adds no dependency to the release toolchain.
const fs = require("node:fs");
const path = require("node:path");

const VERSIONED_DOCS = [
    "README.md",
    "docs/releasing.md",
];

// JitPack versions are the exact Git tag, including the leading `v` of `vX.Y.Z`.
const COORDINATE_PATTERN =
    /(com\.github\.gazon1\.sync-engine:[A-Za-z0-9._-]+:)v?\d+\.\d+\.\d+/g;

// The README carries the coordinates of the current release in a marked block. The block is
// written by this plugin only, so there is exactly one writer for the user-facing version
// reference and the README never carries a version that was not published by a release.
const RELEASE_BLOCK_START = "<!-- sync-engine:current-release:start -->";
const RELEASE_BLOCK_END = "<!-- sync-engine:current-release:end -->";

// The block of the README that names the current release and its coordinates.
function renderCurrentRelease(version) {
    const tag = `v${version}`;
    return [
        `The latest published release is **${tag}**.`,
        "",
        "```kotlin",
        "dependencies {",
        `    implementation("com.github.gazon1.sync-engine:sync-contract:${tag}")`,
        `    implementation("com.github.gazon1.sync-engine:sync-engine:${tag}")`,
        "}",
        "```",
    ].join("\n");
}

// Rewrites the marked block, if the file has one. A file without the markers is left alone:
// the block is optional, the rewrite of the coordinates is not.
function syncCurrentReleaseBlock(content, version) {
    const start = content.indexOf(RELEASE_BLOCK_START);
    const end = content.indexOf(RELEASE_BLOCK_END);
    if (start < 0 || end < 0 || end < start) {
        return content;
    }
    const head = content.slice(0, start + RELEASE_BLOCK_START.length);
    const tail = content.slice(end);
    return `${head}\n${renderCurrentRelease(version)}\n${tail}`;
}

function syncGradleProperties(content, version) {
    if (!/^version=.*$/m.test(content)) {
        throw new Error("gradle.properties has no version line to update");
    }
    return content.replace(/^version=.*$/m, `version=${version}`);
}

function syncCoordinates(content, version) {
    const tag = `v${version}`;
    return content.replace(COORDINATE_PATTERN, (_match, prefix) => `${prefix}${tag}`);
}

function prepare(pluginConfig, context) {
    // semantic-release calls every lifecycle hook as (pluginConfig, context). Accept a
    // directly-invoked single context argument too, so the plugin stays easy to unit test.
    const resolvedContext = context === undefined ? pluginConfig : context;
    const version = resolvedContext && resolvedContext.nextRelease && resolvedContext.nextRelease.version;
    if (!version) {
        throw new Error("semantic-release-version-sync needs nextRelease.version");
    }
    const cwd = (resolvedContext && resolvedContext.cwd) || process.cwd();
    const logger = resolvedContext && resolvedContext.logger;

    const changed = [];
    const propertiesPath = path.join(cwd, "gradle.properties");
    const properties = fs.readFileSync(propertiesPath, "utf8");
    const nextProperties = syncGradleProperties(properties, version);
    if (nextProperties !== properties) {
        fs.writeFileSync(propertiesPath, nextProperties);
        changed.push("gradle.properties");
    }

    for (const file of VERSIONED_DOCS) {
        const filePath = path.join(cwd, file);
        if (!fs.existsSync(filePath)) {
            continue;
        }
        const content = fs.readFileSync(filePath, "utf8");
        const next = syncCurrentReleaseBlock(syncCoordinates(content, version), version);
        if (next !== content) {
            fs.writeFileSync(filePath, next);
            changed.push(file);
        }
    }

    if (logger && typeof logger.log === "function") {
        logger.log(`Synced version ${version} in ${changed.length} file(s): ${changed.join(", ")}`);
    }
    return changed;
}

module.exports = { prepare, syncGradleProperties, syncCoordinates };
module.exports.VERSIONED_DOCS = VERSIONED_DOCS;
module.exports.RELEASE_BLOCK_START = RELEASE_BLOCK_START;
module.exports.RELEASE_BLOCK_END = RELEASE_BLOCK_END;
module.exports.renderCurrentRelease = renderCurrentRelease;
module.exports.syncCurrentReleaseBlock = syncCurrentReleaseBlock;
