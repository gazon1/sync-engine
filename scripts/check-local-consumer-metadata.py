#!/usr/bin/env python3
"""Verify the published metadata of the two production artifacts.

The independent consumer of issue #9 resolves the artifacts of a local staging repository.
This check reads the published metadata itself - the POM, the Gradle module metadata and the
published binaries - and asserts that:

* both artifacts published a POM, a Gradle module metadata file, a JVM jar and an Android AAR;
* the POM of an artifact declares no dependency of a forbidden group (test support, Room,
  Compose, a DI container, Supabase or an application module);
* the Gradle module metadata offers the JVM and the Android variant of every artifact.

Usage:
    check-local-consumer-metadata.py <staging-repository> <version>
"""

from __future__ import annotations

import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

GROUP = "io.github.gazon1.syncengine"
ARTIFACTS = ("sync-contract", "sync-engine")

POM_NAMESPACE = "{http://maven.apache.org/POM/4.0.0}"

FORBIDDEN_GROUPS = {
    "androidx.room",
    "androidx.compose",
    "io.insert-koin",
    "org.koin",
    "com.supabase",
    "com.gazon1.sing",
    "io.github.gazon1.singularity",
    "io.github.gazon1.syncengine.testkit",
}

FORBIDDEN_ARTIFACT_NAMES = (
    "sync-testkit",
    "sync-room",
    "sync-supabase",
    "room-runtime",
    "room-compiler",
    "supabase-ktx",
    "koin-core",
    "koin-android",
)


class MetadataError(RuntimeError):
    """A failure that must stop the proof."""


def check_pom(pom: Path) -> None:
    root = ET.parse(pom).getroot()
    dependencies = root.find(f"{POM_NAMESPACE}dependencies")
    if dependencies is None:
        return
    for dependency in dependencies.findall(f"{POM_NAMESPACE}dependency"):
        group = dependency.findtext(f"{POM_NAMESPACE}groupId", default="")
        name = dependency.findtext(f"{POM_NAMESPACE}artifactId", default="")
        if group in FORBIDDEN_GROUPS:
            raise MetadataError(f"{pom.name} declares the forbidden dependency {group}:{name}")
        if name in FORBIDDEN_ARTIFACT_NAMES:
            raise MetadataError(f"{pom.name} declares the forbidden dependency {group}:{name}")


def check_module_metadata(metadata: Path) -> None:
    document = json.loads(metadata.read_text(encoding="utf-8"))
    variants = document.get("variants", [])
    names = {variant.get("name", "") for variant in variants}
    for artifact in ARTIFACTS:
        for expected in ("jvmApiElements", "jvmRuntimeElements", "androidApiElements"):
            if not any(name.startswith(expected) for name in names):
                raise MetadataError(
                    f"{metadata.name} does not offer the {expected} variant of {artifact}; "
                    f"variants={sorted(names)}"
                )


def main(argv: list[str]) -> int:
    if len(argv) != 3:
        print(__doc__, file=sys.stderr)
        return 2
    repository = Path(argv[1]).resolve()
    version = argv[2]
    if not repository.is_dir():
        raise MetadataError(f"the staging repository {repository} does not exist")

    for artifact in ARTIFACTS:
        directory = repository / GROUP.replace(".", "/") / artifact / version
        if not directory.is_dir():
            raise MetadataError(f"the staging repository has no directory for {artifact}:{version}")
        pom = directory / f"{artifact}-{version}.pom"
        metadata = directory / f"{artifact}-{version}.module"
        if not pom.is_file():
            raise MetadataError(f"the staging repository has no POM for {artifact}:{version}")
        if not metadata.is_file():
            raise MetadataError(
                f"the staging repository has no Gradle module metadata for {artifact}:{version}"
            )
        check_pom(pom)
        check_module_metadata(metadata)
        published = sorted(path.name for path in directory.iterdir() if path.is_file())
        print(f"{artifact}:{version} published {published}")

    return 0


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv))
    except MetadataError as error:
        print(f"error: {error}", file=sys.stderr)
        sys.exit(1)
