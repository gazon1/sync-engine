#!/usr/bin/env bash
# Proves that the two production artifacts are consumable by an independent consumer.
#
# Usage:
#   scripts/test-local-consumer.sh
#
# The script publishes :sync-contract and :sync-engine into a temporary local Maven
# repository and then builds samples/local-consumer, a separate Gradle build outside the
# root project that resolves the artifacts from that repository. The consumer implements
# its own transport, storage, cursor, applier, scope and clock ports and runs one
# deterministic end-to-end scenario; the Android consumer of the same build resolves the
# AAR variants and compiles against the public API.
#
# No project dependency, no Maven Local, no source directory of this repository and no
# network artifact of the library is consulted: the consumer sees only the published
# metadata and the published binaries.
set -euo pipefail
cd "$(dirname "$0")/.."

version="$(sed -n 's/^version=//p' gradle.properties)"
if [ -z "$version" ]; then
    echo "the repository does not declare a version in gradle.properties" >&2
    exit 1
fi

staging="$(mktemp -d)"
cleanup() {
    rm -rf "$staging"
}
trap cleanup EXIT

echo "Local consumer: publishing the production artifacts into $staging"
./gradlew publishToLocalStaging -PlocalStagingRepo="$staging" --console=plain

echo "Local consumer: verifying the published metadata"
python3 scripts/check-local-consumer-metadata.py "$staging" "$version"

echo "Local consumer: building the isolated consumer"
./gradlew -p samples/local-consumer clean     :consumer-jvm:test     :consumer-jvm:verifyLocalConsumerClasspath     :consumer-android:compileDebugKotlin     :consumer-android:verifyLocalConsumerAndroidClasspath     -PstagingRepo="$staging"     -PlibraryVersion="$version"     -PforbiddenPolicy="$PWD/scripts/consumer-dependency-policy.json"     --console=plain

echo "Local consumer: verified $version from the staging repository"
