#!/usr/bin/env bash
# Verifies one published JitPack version from clean external Gradle consumers.
#
# Usage:
#   JITPACK_VERSION=v0.1.1 scripts/test-jitpack-consumer.sh
#
# The standalone Gradle build in samples/jitpack-consumer resolves the documented
# com.github.gazon1.sync-engine coordinates exclusively from https://jitpack.io, compiles real
# JVM/Android main and test sources, runs their tests, and verifies all resolved main/test
# classpaths, variants (AAR/JVM jars), transitive dependencies and the single requested version.
# No local staging repository, Maven Local, project dependency or checkout of this repository is
# consulted.
set -euo pipefail
cd "$(dirname "$0")/.."

version="${1:-${JITPACK_VERSION:-}}"
if [ -z "$version" ]; then
    echo "usage: JITPACK_VERSION=<tag or commit> $0" >&2
    exit 1
fi

gradle_timeout_args=(
    -Dorg.gradle.internal.http.connectionTimeout=300000
    -Dorg.gradle.internal.http.socketTimeout=300000
)

echo "JitPack consumer: verifying version $version"

./gradlew -p samples/jitpack-consumer clean \
    :consumer-jvm:compileKotlin \
    :consumer-jvm:compileTestKotlin \
    :consumer-jvm:test \
    :consumer-jvm:verifyJitpackClasspaths \
    :consumer-android:compileDebugKotlin \
    :consumer-android:compileDebugUnitTestKotlin \
    :consumer-android:testDebugUnitTest \
    :consumer-android:verifyJitpackClasspaths \
    -PjitpackVersion="$version" \
    --refresh-dependencies --console=plain "${gradle_timeout_args[@]}"

echo "Verified the documented JitPack coordinates for $version: sync-contract, sync-engine"
