#!/usr/bin/env python3
"""Verify the published metadata of the two production artifacts.

The independent consumer of issue #9 resolves the artifacts of a local staging repository.
This check reads the published metadata itself - the POM, the Gradle module metadata and the
published binaries - and asserts that:

* every published module published a POM, a Gradle module metadata file and its binary;
* the POM of every published module declares no dependency of a forbidden group (test support,
  Room, Compose, a DI container, Supabase or an application module);
* the Gradle module metadata declares no forbidden dependency in any of its variants - the api
  and the runtime variant of the JVM and of the Android target, the metadata variant and the
  sources variant - and offers the variants the consumer resolves.

The forbidden groups and artifact names are not written here: they live in
`scripts/consumer-dependency-policy.json`, which the isolated consumer build reads as well, so
the check of the published metadata and the check of the resolved classpath cannot drift apart.

Usage:
    check-local-consumer-metadata.py <staging-repository> <version>
"""

from __future__ import annotations

import json
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path

GROUP = "io.github.gazon1.syncengine"

POLICY_FILE = Path(__file__).resolve().parent / "consumer-dependency-policy.json"

POM_NAMESPACE = "{http://maven.apache.org/POM/4.0.0}"

# The variants every published module has to offer. The root modules of the Kotlin
# Multiplatform publications carry the variants of both targets and the metadata variant; the
# platform modules carry the variants of their own target.
ROOT_VARIANTS = (
    "jvmApiElements",
    "jvmRuntimeElements",
    "androidApiElements",
    "androidRuntimeElements",
    "metadataApiElements",
)
JVM_VARIANTS = ("jvmApiElements", "jvmRuntimeElements")
ANDROID_VARIANTS = ("androidApiElements", "androidRuntimeElements")

# Every module the two production artifacts publish, the variants it has to offer and the
# binary it has to publish.
PUBLISHED_MODULES = (
    ("sync-contract", ROOT_VARIANTS, "jar"),
    ("sync-contract-jvm", JVM_VARIANTS, "jar"),
    ("sync-contract-android", ANDROID_VARIANTS, "aar"),
    ("sync-engine", ROOT_VARIANTS, "jar"),
    ("sync-engine-jvm", JVM_VARIANTS, "jar"),
    ("sync-engine-android", ANDROID_VARIANTS, "aar"),
)


class MetadataError(RuntimeError):
    """A failure that must stop the proof."""


@dataclass(frozen=True)
class DependencyPolicy:
    """The dependencies a consumer of the library must not see in a published artifact."""

    forbidden_groups: frozenset[str]
    forbidden_artifact_names: frozenset[str]

    def rejects(self, group: str, artifact: str) -> bool:
        return group in self.forbidden_groups or artifact in self.forbidden_artifact_names


def load_policy(path: Path = POLICY_FILE) -> DependencyPolicy:
    """Reads the shared dependency policy.

    A missing or incomplete policy is a failure: the proof must not continue with an empty
    list of forbidden dependencies.
    """

    try:
        document = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        raise MetadataError(f"the dependency policy {path} cannot be read: {error}") from error
    if not isinstance(document, dict):
        raise MetadataError(f"the dependency policy {path} is not a JSON object")
    groups = document.get("forbiddenGroups")
    names = document.get("forbiddenArtifactNames")
    if not isinstance(groups, list) or not all(isinstance(group, str) for group in groups):
        raise MetadataError(f"the dependency policy {path} has no forbiddenGroups list")
    if not isinstance(names, list) or not all(isinstance(name, str) for name in names):
        raise MetadataError(f"the dependency policy {path} has no forbiddenArtifactNames list")
    if not groups or not names:
        raise MetadataError(f"the dependency policy {path} is empty")
    return DependencyPolicy(frozenset(groups), frozenset(names))


POLICY = load_policy()


def check_pom(pom: Path, policy: DependencyPolicy = POLICY) -> None:
    """Rejects a forbidden dependency of the POM of a published module."""

    try:
        root = ET.parse(pom).getroot()
    except ET.ParseError as error:
        raise MetadataError(f"the POM {pom} is not valid XML: {error}") from error
    dependencies = root.find(f"{POM_NAMESPACE}dependencies")
    if dependencies is None:
        return
    for dependency in dependencies.findall(f"{POM_NAMESPACE}dependency"):
        group = dependency.findtext(f"{POM_NAMESPACE}groupId", default="")
        name = dependency.findtext(f"{POM_NAMESPACE}artifactId", default="")
        if policy.rejects(group, name):
            raise MetadataError(f"{pom.name} declares the forbidden dependency {group}:{name}")


def read_module_metadata(metadata: Path) -> dict:
    """Reads the Gradle module metadata.

    A missing or malformed metadata file is a failure and never a skipped check.
    """

    try:
        document = json.loads(metadata.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        raise MetadataError(
            f"the Gradle module metadata {metadata} cannot be read: {error}",
        ) from error
    if not isinstance(document, dict):
        raise MetadataError(f"the Gradle module metadata {metadata} is not a JSON object")
    return document


def check_variant_dependencies(
    metadata: Path,
    variant: dict,
    policy: DependencyPolicy = POLICY,
) -> None:
    """Rejects a forbidden dependency of one variant of a published module."""

    name = variant.get("name", "")
    for dependency in variant.get("dependencies") or []:
        if not isinstance(dependency, dict):
            raise MetadataError(f"{metadata.name} has a malformed dependency in the variant {name}")
        group = dependency.get("group", "")
        module = dependency.get("module", "")
        if policy.rejects(group, module):
            raise MetadataError(
                f"{metadata.name} declares the forbidden dependency {group}:{module} "
                f"in the variant {name}",
            )
    available_at = variant.get("available-at")
    if isinstance(available_at, dict):
        group = available_at.get("group", "")
        module = available_at.get("module", "")
        if policy.rejects(group, module):
            raise MetadataError(
                f"{metadata.name} points the variant {name} at the forbidden module "
                f"{group}:{module}",
            )


def check_module_metadata(
    metadata: Path,
    expected_variants: tuple[str, ...] = (),
    policy: DependencyPolicy = POLICY,
) -> None:
    """Checks the variants and the dependencies of the Gradle module metadata.

    Every variant of the module is checked, not only the variants the consumer happens to
    resolve: a forbidden dependency of an api variant that never reaches the runtime classpath
    is a violation of the boundary too.
    """

    document = read_module_metadata(metadata)
    variants = document.get("variants")
    if not isinstance(variants, list):
        raise MetadataError(f"{metadata.name} has no variants list")
    names = set()
    for variant in variants:
        if not isinstance(variant, dict):
            raise MetadataError(f"{metadata.name} has a malformed variant")
        names.add(variant.get("name", ""))
        check_variant_dependencies(metadata, variant, policy)
    for expected in expected_variants:
        if not any(name.startswith(expected) for name in names):
            raise MetadataError(
                f"{metadata.name} does not offer the {expected} variant; "
                f"variants={sorted(names)}",
            )


def check_published_module(
    repository: Path,
    module: str,
    version: str,
    expected_variants: tuple[str, ...],
    binary_extension: str,
    policy: DependencyPolicy = POLICY,
) -> None:
    """Checks the metadata and the binary of one published module."""

    directory = repository / GROUP.replace(".", "/") / module / version
    if not directory.is_dir():
        raise MetadataError(f"the staging repository has no directory for {module}:{version}")
    pom = directory / f"{module}-{version}.pom"
    metadata = directory / f"{module}-{version}.module"
    binary = directory / f"{module}-{version}.{binary_extension}"
    checksum = directory / f"{module}-{version}.{binary_extension}.sha1"
    for required in (pom, metadata, binary, checksum):
        if not required.is_file():
            raise MetadataError(
                f"the staging repository has no {required.name} for {module}:{version}",
            )
    check_pom(pom, policy)
    check_module_metadata(metadata, expected_variants, policy)


def main(argv: list[str]) -> int:
    if len(argv) != 3:
        print(__doc__, file=sys.stderr)
        return 2
    repository = Path(argv[1]).resolve()
    version = argv[2]
    if not repository.is_dir():
        raise MetadataError(f"the staging repository {repository} does not exist")

    for module, expected_variants, binary_extension in PUBLISHED_MODULES:
        check_published_module(
            repository,
            module,
            version,
            expected_variants,
            binary_extension,
        )
        directory = repository / GROUP.replace(".", "/") / module / version
        published = sorted(path.name for path in directory.iterdir() if path.is_file())
        print(f"{module}:{version} published {published}")

    return 0


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv))
    except MetadataError as error:
        print(f"error: {error}", file=sys.stderr)
        sys.exit(1)
