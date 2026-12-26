"""Tests of the dependency boundary of the published artifacts.

The check of the published metadata has to reject a forbidden dependency wherever it hides:
in the POM, in the Gradle module metadata of any published variant, in a compile-time graph or
in a transitive dependency. The tests use artificial metadata fixtures in a temporary
directory; they never touch the network and never publish anything.
"""

from __future__ import annotations

import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
CHECK_SCRIPT = REPOSITORY_ROOT / "scripts" / "check-local-consumer-metadata.py"
POLICY_FILE = REPOSITORY_ROOT / "scripts" / "consumer-dependency-policy.json"
CONSUMER_ROOT = REPOSITORY_ROOT / "samples" / "local-consumer"
GROUP = "io.github.gazon1.syncengine"
VERSION = "1.2.3"
FORBIDDEN_GROUP = "androidx.room"
FORBIDDEN_ARTIFACT = "sync-testkit"
ALLOWED_GROUP = "org.jetbrains.kotlinx"
ALLOWED_ARTIFACT = "kotlinx-coroutines-core-jvm"


def load_check_module():
    """Loads the check script; its file name contains a dash and is not importable."""

    specification = importlib.util.spec_from_file_location(
        "check_local_consumer_metadata",
        CHECK_SCRIPT,
    )
    assert specification is not None and specification.loader is not None
    module = importlib.util.module_from_spec(specification)
    sys.modules[specification.name] = module
    specification.loader.exec_module(module)
    return module


CHECK = load_check_module()


def pom(dependencies: list[tuple[str, str]]) -> str:
    entries = "".join(
        "<dependency><groupId>{}</groupId><artifactId>{}</artifactId>"
        "<version>1.0</version></dependency>".format(group, artifact)
        for group, artifact in dependencies
    )
    return (
        '<?xml version="1.0" encoding="UTF-8"?>'
        '<project xmlns="http://maven.apache.org/POM/4.0.0">'
        "<modelVersion>4.0.0</modelVersion>"
        "<groupId>{}</groupId><artifactId>artifact</artifactId><version>{}</version>"
        "<dependencies>{}</dependencies>"
        "</project>".format(GROUP, VERSION, entries)
    )


def module_metadata(variants: list[dict]) -> dict:
    return {
        "formatVersion": "1.1",
        "component": {"group": GROUP, "module": "m", "version": VERSION},
        "variants": variants,
    }


def variant(
    name: str,
    dependencies: list[tuple[str, str]] | None = None,
    available_at: tuple[str, str] | None = None,
) -> dict:
    result: dict = {"name": name, "attributes": {"org.gradle.usage": "java-api"}}
    if dependencies is not None:
        result["dependencies"] = [
            {"group": group, "module": artifact, "version": {"requires": "1.0"}}
            for group, artifact in dependencies
        ]
    if available_at is not None:
        result["available-at"] = {
            "url": "../../x/1.0/x-1.0.module",
            "group": available_at[0],
            "module": available_at[1],
            "version": "1.0",
        }
    return result


def write(path: Path, content: str) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")
    return path


def publish(
    repository: Path,
    module: str,
    pom_content: str,
    metadata: dict,
    extension: str = "jar",
) -> Path:
    directory = repository / GROUP.replace(".", "/") / module / VERSION
    directory.mkdir(parents=True, exist_ok=True)
    write(directory / f"{module}-{VERSION}.pom", pom_content)
    write(directory / f"{module}-{VERSION}.module", json.dumps(metadata))
    write(directory / f"{module}-{VERSION}.{extension}", "binary")
    write(
        directory / f"{module}-{VERSION}.{extension}.sha1",
        "0123456789abcdef0123456789abcdef01234567",
    )
    return directory


class PolicyTest(unittest.TestCase):
    def test_policy_file_is_the_source_of_truth(self) -> None:
        document = json.loads(POLICY_FILE.read_text(encoding="utf-8"))
        policy = CHECK.load_policy(POLICY_FILE)
        self.assertEqual(set(document["forbiddenGroups"]), set(policy.forbidden_groups))
        self.assertEqual(
            set(document["forbiddenArtifactNames"]),
            set(policy.forbidden_artifact_names),
        )
        self.assertTrue(policy.rejects(FORBIDDEN_GROUP, "anything"))
        self.assertTrue(policy.rejects("any.group", FORBIDDEN_ARTIFACT))
        self.assertFalse(policy.rejects(ALLOWED_GROUP, ALLOWED_ARTIFACT))

    def test_missing_policy_is_a_failure(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            missing = Path(directory) / "missing.json"
            with self.assertRaises(CHECK.MetadataError):
                CHECK.load_policy(missing)

    def test_empty_policy_is_a_failure(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            empty = write(
                Path(directory) / "policy.json",
                json.dumps({"forbiddenGroups": [], "forbiddenArtifactNames": []}),
            )
            with self.assertRaises(CHECK.MetadataError):
                CHECK.load_policy(empty)

    def test_malformed_policy_is_a_failure(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            broken = write(Path(directory) / "policy.json", "{not json")
            with self.assertRaises(CHECK.MetadataError):
                CHECK.load_policy(broken)


class PomTest(unittest.TestCase):
    def test_forbidden_group_in_pom_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(Path(directory) / "artifact.pom", pom([(FORBIDDEN_GROUP, "room-runtime")]))
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_pom(path)

    def test_forbidden_artifact_in_pom_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(Path(directory) / "artifact.pom", pom([("io.github.gazon1", FORBIDDEN_ARTIFACT)]))
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_pom(path)

    def test_allowed_dependencies_in_pom_are_accepted(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(Path(directory) / "artifact.pom", pom([(ALLOWED_GROUP, ALLOWED_ARTIFACT)]))
            CHECK.check_pom(path)

    def test_malformed_pom_is_a_failure(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(Path(directory) / "artifact.pom", "<project>")
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_pom(path)


class ModuleMetadataTest(unittest.TestCase):
    def test_forbidden_dependency_in_module_metadata_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(
                Path(directory) / "artifact.module",
                json.dumps(
                    module_metadata(
                        [
                            variant(
                                "jvmApiElements-published",
                                [(FORBIDDEN_GROUP, "room-runtime")],
                            ),
                        ],
                    ),
                ),
            )
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_module_metadata(path, ("jvmApiElements",))

    def test_forbidden_dependency_in_a_compile_variant_only_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(
                Path(directory) / "artifact.module",
                json.dumps(
                    module_metadata(
                        [
                            variant(
                                "jvmApiElements-published",
                                [(FORBIDDEN_GROUP, "room-runtime")],
                            ),
                            variant("jvmRuntimeElements-published", []),
                        ],
                    ),
                ),
            )
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_module_metadata(
                    path,
                    ("jvmApiElements", "jvmRuntimeElements"),
                )

    def test_forbidden_module_in_available_at_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(
                Path(directory) / "artifact.module",
                json.dumps(
                    module_metadata(
                        [
                            variant(
                                "androidApiElements-published",
                                available_at=(FORBIDDEN_GROUP, "room-runtime"),
                            ),
                        ],
                    ),
                ),
            )
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_module_metadata(path, ("androidApiElements",))

    def test_allowed_dependencies_in_module_metadata_are_accepted(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(
                Path(directory) / "artifact.module",
                json.dumps(
                    module_metadata(
                        [
                            variant(
                                "jvmApiElements-published",
                                [(ALLOWED_GROUP, ALLOWED_ARTIFACT)],
                            ),
                            variant(
                                "jvmRuntimeElements-published",
                                [(GROUP, "sync-contract")],
                            ),
                            variant(
                                "androidApiElements-published",
                                available_at=(GROUP, "sync-contract-android"),
                            ),
                        ],
                    ),
                ),
            )
            CHECK.check_module_metadata(
                path,
                ("jvmApiElements", "jvmRuntimeElements", "androidApiElements"),
            )

    def test_missing_variant_is_a_failure(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(
                Path(directory) / "artifact.module",
                json.dumps(module_metadata([variant("jvmApiElements-published")])),
            )
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_module_metadata(
                    path,
                    ("jvmApiElements", "jvmRuntimeElements"),
                )

    def test_malformed_module_metadata_is_a_failure(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(Path(directory) / "artifact.module", "{not json")
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_module_metadata(path, ("jvmApiElements",))

    def test_module_metadata_without_variants_is_a_failure(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = write(
                Path(directory) / "artifact.module",
                json.dumps({"formatVersion": "1.1"}),
            )
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_module_metadata(path, ("jvmApiElements",))


class PublishedModuleTest(unittest.TestCase):
    def test_complete_module_is_accepted(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repository = Path(directory)
            publish(
                repository,
                "sync-contract-jvm",
                pom([(ALLOWED_GROUP, ALLOWED_ARTIFACT)]),
                module_metadata(
                    [
                        variant(
                            "jvmApiElements-published",
                            [(ALLOWED_GROUP, ALLOWED_ARTIFACT)],
                        ),
                        variant("jvmRuntimeElements-published"),
                    ],
                ),
            )
            CHECK.check_published_module(
                repository,
                "sync-contract-jvm",
                VERSION,
                ("jvmApiElements", "jvmRuntimeElements"),
                "jar",
            )

    def test_missing_module_metadata_is_a_failure(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repository = Path(directory)
            published = publish(
                repository,
                "sync-contract-jvm",
                pom([]),
                module_metadata([variant("jvmApiElements-published")]),
            )
            (published / f"sync-contract-jvm-{VERSION}.module").unlink()
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_published_module(
                    repository,
                    "sync-contract-jvm",
                    VERSION,
                    ("jvmApiElements",),
                    "jar",
                )

    def test_missing_binary_is_a_failure(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repository = Path(directory)
            published = publish(
                repository,
                "sync-contract-android",
                pom([]),
                module_metadata([variant("androidApiElements-published")]),
                extension="aar",
            )
            (published / f"sync-contract-android-{VERSION}.aar").unlink()
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_published_module(
                    repository,
                    "sync-contract-android",
                    VERSION,
                    ("androidApiElements",),
                    "aar",
                )

    def test_missing_checksum_is_a_failure(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repository = Path(directory)
            published = publish(
                repository,
                "sync-contract-jvm",
                pom([]),
                module_metadata([variant("jvmApiElements-published")]),
            )
            (published / f"sync-contract-jvm-{VERSION}.jar.sha1").unlink()
            with self.assertRaises(CHECK.MetadataError):
                CHECK.check_published_module(
                    repository,
                    "sync-contract-jvm",
                    VERSION,
                    ("jvmApiElements",),
                    "jar",
                )


class TransitiveDependencyTest(unittest.TestCase):
    def test_transitive_forbidden_dependency_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repository = Path(directory)
            publish(
                repository,
                "sync-contract-jvm",
                pom([]),
                module_metadata(
                    [
                        variant(
                            "jvmApiElements-published",
                            [(FORBIDDEN_GROUP, "room-runtime")],
                        ),
                        variant("jvmRuntimeElements-published"),
                    ],
                ),
            )
            # The engine depends on the contract; the contract carries the forbidden dependency,
            # so a consumer of the engine sees it transitively.
            publish(
                repository,
                "sync-engine-jvm",
                pom([(GROUP, "sync-contract")]),
                module_metadata(
                    [
                        variant("jvmApiElements-published", [(GROUP, "sync-contract")]),
                        variant("jvmRuntimeElements-published", [(GROUP, "sync-contract")]),
                    ],
                ),
            )
            with self.assertRaises(CHECK.MetadataError):
                for module, expected, extension in CHECK.PUBLISHED_MODULES:
                    if module not in ("sync-contract-jvm", "sync-engine-jvm"):
                        continue
                    CHECK.check_published_module(
                        repository,
                        module,
                        VERSION,
                        expected,
                        extension,
                    )


class ConsumerBuildConsistencyTest(unittest.TestCase):
    """The consumer build and the metadata check share one list of forbidden dependencies."""

    def setUp(self) -> None:
        self.policy = json.loads(POLICY_FILE.read_text(encoding="utf-8"))
        self.settings = (CONSUMER_ROOT / "settings.gradle.kts").read_text(encoding="utf-8")
        self.jvm = (CONSUMER_ROOT / "consumer-jvm" / "build.gradle.kts").read_text(encoding="utf-8")
        self.android = (CONSUMER_ROOT / "consumer-android" / "build.gradle.kts").read_text(encoding="utf-8")

    def test_settings_reads_the_shared_policy_file(self) -> None:
        self.assertIn("consumer-dependency-policy.json", self.settings)

    def test_consumer_builds_hold_no_hardcoded_forbidden_dependency(self) -> None:
        forbidden = list(self.policy["forbiddenGroups"]) + list(self.policy["forbiddenArtifactNames"])
        for name, source in (("consumer-jvm", self.jvm), ("consumer-android", self.android)):
            for dependency in forbidden:
                self.assertNotIn(dependency, source, f"{name} hardcodes the forbidden {dependency}")
            self.assertIn("forbiddenPolicyPath", source)

    def test_consumer_builds_check_the_compile_and_the_runtime_graph(self) -> None:
        self.assertIn('"compileClasspath"', self.jvm)
        self.assertIn('"runtimeClasspath"', self.jvm)
        self.assertIn('"debugCompileClasspath"', self.android)
        self.assertIn('"debugRuntimeClasspath"', self.android)

    def test_consumer_builds_keep_the_provenance_check(self) -> None:
        for source in (self.jvm, self.android):
            self.assertIn("publishedSha1", source)
            self.assertIn("sha1Of", source)


if __name__ == "__main__":
    unittest.main()

