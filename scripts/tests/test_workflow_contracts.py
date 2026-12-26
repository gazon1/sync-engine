"""Contracts of the generated GitHub Actions workflows.

The workflows under `.github/workflows/` are generated from the Pkl sources
under `.github/pkl/`. These tests read the generated YAML (through the same
Pkl YAML reader the generator uses) and assert the observable contracts:
triggers, permissions, concurrency, timeouts, required lane names, action pin
coverage, and generated-file parity.
"""

from __future__ import annotations

import contextlib
import importlib.util
import io
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOWS_DIR = ROOT / ".github" / "workflows"
PKL_DIR = ROOT / ".github" / "pkl"
INDEX = PKL_DIR / "index.pkl"
GENERATOR = ROOT / "scripts" / "pkl-workflows.py"
LOCK_FILE = PKL_DIR / "actions.lock.yml"
DOCUMENTS_MODULE = PKL_DIR / "lib" / "WorkflowDocuments.pkl"

SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")
LOCK_ENTRY_PATTERN = re.compile(
    r"^\s*- uses: (?P<base>\S+)@(?P<sha>[0-9a-f]{40}) # (?P<version>\S+)\s*$",
)
MARKER = "__workflow_file__"

# The job of the CI workflow that calls the reusable release workflow. GitHub accepts
# neither `runs-on`, nor `steps`, nor `timeout-minutes` for such a job.
REUSABLE_CALL_JOBS = {("build.yml", "release")}

# The jobs that need the write permission of `contents`: the publication creates the
# GitHub Release, and the caller forwards that permission into the called workflow.
WRITE_PERMISSION_JOBS = {("build.yml", "release"), ("semantic-release.yml", "release")}

# The runners the workflows are allowed to use. The build lanes run on the current
# Ubuntu image, the release workflows on the pinned Ubuntu release.
SUPPORTED_RUNNERS = {"ubuntu-latest", "ubuntu-24.04"}

_DOCUMENTS: dict[str, dict] | None = None


def load_generator():
    spec = importlib.util.spec_from_file_location("pkl_workflows", GENERATOR)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def declared_sources() -> set[str]:
    text = INDEX.read_text(encoding="utf-8")
    return set(re.findall(r'\["(workflows/[^"]+\.yml)"\]', text))


def pkl_documents(files: list[pathlib.Path]) -> dict[str, dict]:
    generator = load_generator()
    binary, version = generator.pkl_binary()
    expected = generator.pinned_pkl_version()
    if version != expected:
        raise RuntimeError(f"Pkl CLI is {version}, expected {expected} from mise.toml")

    parts: list[str] = []
    for path in files:
        relative = path.relative_to(ROOT)
        parts.append(f"---\n{MARKER}: {relative}\n---\n")
        parts.append(path.read_text(encoding="utf-8"))
        parts.append("\n")
    result = subprocess.run(
        [binary, "eval", "--project-dir", str(ROOT / ".github"), "-f", "json", str(DOCUMENTS_MODULE)],
        cwd=ROOT,
        input="".join(parts),
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        raise RuntimeError(f"Pkl YAML decode failed:\n{result.stdout}\n{result.stderr}")
    parsed = json.loads(result.stdout or "[]")
    documents: dict[str, dict] = {}
    current: str | None = None
    for document in parsed:
        if isinstance(document, dict) and MARKER in document:
            current = str(document[MARKER])
        elif isinstance(document, dict) and current is not None:
            documents[current] = document
    return documents


def all_documents() -> dict[str, dict]:
    global _DOCUMENTS
    if _DOCUMENTS is None:
        _DOCUMENTS = pkl_documents(sorted(WORKFLOWS_DIR.glob("*.yml")))
    return _DOCUMENTS


def workflow(name: str) -> dict:
    return all_documents()[f".github/workflows/{name}"]


def triggers(document: dict) -> dict:
    return document[True] if True in document else document["on"]


def steps_of(document: dict, job: str) -> list[dict]:
    return document["jobs"][job].get("steps") or []


def commands(document: dict, job: str) -> list[str]:
    return [step.get("run", "") for step in steps_of(document, job) if step.get("run")]


def uses_of(document: dict) -> list[str]:
    found: list[str] = []

    def walk(node: object) -> None:
        if isinstance(node, dict):
            for key, value in node.items():
                if key == "uses" and isinstance(value, str):
                    found.append(value)
                else:
                    walk(value)
        elif isinstance(node, list):
            for item in node:
                walk(item)

    walk(document)
    return found


def action_base(value: str) -> str:
    return value.partition("@")[0]


def ci_recipes() -> dict[str, list[str]]:
    """The recipes of the CI module: the name and the recipes it depends on."""
    recipes: dict[str, list[str]] = {}
    for line in (ROOT / ".just" / "ci" / "mod.just").read_text().splitlines():
        match = re.match(r"^([a-z][a-z0-9-]*):(?:\s+(.*))?$", line)
        if match:
            recipes[match.group(1)] = match.group(2).split() if match.group(2) else []
    return recipes


class GeneratedFileSetTest(unittest.TestCase):
    def test_every_committed_workflow_has_a_source(self) -> None:
        committed = {f"workflows/{path.name}" for path in WORKFLOWS_DIR.glob("*.yml")}
        self.assertEqual([], sorted(committed - declared_sources()))

    def test_every_source_produces_a_committed_workflow(self) -> None:
        committed = {f"workflows/{path.name}" for path in WORKFLOWS_DIR.glob("*.yml")}
        self.assertEqual([], sorted(declared_sources() - committed))

    def test_every_committed_workflow_is_generated(self) -> None:
        for path in sorted(WORKFLOWS_DIR.glob("*.yml")):
            self.assertTrue(
                path.read_text(encoding="utf-8").startswith("# Generated from Pkl. DO NOT EDIT."),
                f"{path.name} is not marked as generated",
            )


class GenerationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.generator = load_generator()

    def test_committed_workflows_match_sources(self) -> None:
        result = subprocess.run(
            [sys.executable, str(GENERATOR), "check"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_policy_tests_pass(self) -> None:
        result = subprocess.run(
            [sys.executable, str(GENERATOR), "test"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_two_generations_are_byte_identical(self) -> None:
        binary, _ = self.generator.pkl_binary()
        with tempfile.TemporaryDirectory(prefix="workflow-contract-") as temporary:
            root = pathlib.Path(temporary)
            first = self.generator.evaluate(binary, root / "first")
            second = self.generator.evaluate(binary, root / "second")
            first_files = {path.name: path.read_bytes() for path in sorted(first.glob("*.yml"))}
            second_files = {path.name: path.read_bytes() for path in sorted(second.glob("*.yml"))}
        self.assertTrue(first_files)
        self.assertEqual(first_files, second_files)

    def test_stale_workflow_is_detected_without_touching_the_tree(self) -> None:
        binary, _ = self.generator.pkl_binary()
        with tempfile.TemporaryDirectory(prefix="workflow-stale-") as temporary:
            root = pathlib.Path(temporary)
            generated = self.generator.evaluate(binary, root / "generated")
            workflows = root / "workflows"
            workflows.mkdir()
            for path in generated.glob("*.yml"):
                (workflows / path.name).write_text(path.read_text(encoding="utf-8"), encoding="utf-8")
            stale = workflows / "build.yml"
            stale.write_text(stale.read_text(encoding="utf-8") + "\n# stale\n", encoding="utf-8")
            before = stale.read_text(encoding="utf-8")
            original_dir = self.generator.WORKFLOWS_DIR
            try:
                self.generator.WORKFLOWS_DIR = workflows
                with contextlib.redirect_stderr(io.StringIO()), contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(1, self.generator.check(generated))
            finally:
                self.generator.WORKFLOWS_DIR = original_dir
            self.assertEqual(before, stale.read_text(encoding="utf-8"))


class PublishRollbackTest(unittest.TestCase):
    """The publication of the generated workflows is atomic.

    A publication that fails half way has to leave the working directory in the
    state it was in before: the files that existed have to keep their content and
    their mode, the files that did not exist have to be gone again, and the
    temporary files of the generator have to be cleaned up.

    The failures are injected by patching os.replace: the publication replaces
    the staged files one after another, so a replacement that raises reproduces a
    failing write without a flaky disk, a flaky permission or a timer.
    """

    HEADER = "# Generated from Pkl. DO NOT EDIT.\n\njobs:\n  build:\n    runs-on: ubuntu-latest\n"

    @classmethod
    def setUpClass(cls) -> None:
        cls.generator = load_generator()

    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory(prefix="workflow-publish-")
        self.addCleanup(temporary.cleanup)
        self.root = pathlib.Path(temporary.name)
        self.generated = self.root / "generated"
        self.generated.mkdir()
        self.workflows = self.root / "workflows"
        self.workflows.mkdir()
        original = self.generator.WORKFLOWS_DIR

        def restore() -> None:
            self.generator.WORKFLOWS_DIR = original

        self.addCleanup(restore)
        self.generator.WORKFLOWS_DIR = self.workflows

    def source(self, name: str, body: str = "build:\n") -> None:
        (self.generated / name).write_text(f"{self.HEADER}{body}", encoding="utf-8")

    def committed(self, name: str, body: str = "build:\n", mode: int = 0o644) -> pathlib.Path:
        path = self.workflows / name
        path.write_text(f"{self.HEADER}{body}", encoding="utf-8")
        path.chmod(mode)
        return path

    def failing_replace(self, number: int):
        """A replacement that raises on the n-th call and works otherwise."""
        real = os.replace
        calls = []

        def replace(source, destination) -> None:
            calls.append((str(source), str(destination)))
            if len(calls) == number:
                raise OSError(f"the injected failure of the replacement #{number}")
            real(source, destination)

        replace.calls = calls
        return replace

    def publish(self, replace=None) -> list[str]:
        if replace is None:
            return self.generator.publish(self.generated)
        with mock.patch.object(os, "replace", replace):
            return self.generator.publish(self.generated)

    def tree(self) -> dict:
        return {
            path.name: (path.read_bytes(), path.stat().st_mode & 0o777)
            for path in sorted(self.workflows.iterdir())
        }

    def test_a_failed_publication_leaves_no_new_workflow_behind(self) -> None:
        self.source("a.yml")
        self.source("b.yml")

        with self.assertRaises(self.generator.GeneratorError):
            self.publish(self.failing_replace(2))

        self.assertEqual({}, self.tree(), "the failed publication left a workflow behind")

    def test_a_failed_publication_restores_the_content_and_the_mode(self) -> None:
        existing = self.committed("a.yml", body="old:\n", mode=0o640)
        self.source("a.yml", body="new:\n")
        self.source("b.yml")

        with self.assertRaises(self.generator.GeneratorError):
            self.publish(self.failing_replace(2))

        self.assertIn("old:", existing.read_text(encoding="utf-8"))
        self.assertNotIn("new:", existing.read_text(encoding="utf-8"))
        self.assertEqual(0o640, existing.stat().st_mode & 0o777)
        self.assertFalse((self.workflows / "b.yml").exists())

    def test_a_failed_publication_restores_a_removed_stale_workflow(self) -> None:
        stale = self.committed("stale.yml", body="stale:\n")
        before = stale.read_bytes()
        self.source("a.yml")
        self.source("b.yml")

        with self.assertRaises(self.generator.GeneratorError):
            self.publish(self.failing_replace(2))

        self.assertTrue(stale.is_file(), "the removed stale workflow was not restored")
        self.assertEqual(before, stale.read_bytes())

    def test_a_failed_publication_leaves_no_temporary_file_behind(self) -> None:
        self.source("a.yml")
        self.source("b.yml")
        self.source("c.yml")

        with self.assertRaises(self.generator.GeneratorError):
            self.publish(self.failing_replace(3))

        leftovers = [path.name for path in self.workflows.iterdir() if ".tmp" in path.name]
        self.assertEqual([], leftovers, "the failed publication left a temporary file behind")

    def test_a_failed_rollback_is_reported(self) -> None:
        existing = self.committed("a.yml", body="old:\n")
        self.source("a.yml", body="new:\n")
        real = os.replace

        def replace(source, destination) -> None:
            if str(destination).endswith("a.yml"):
                raise OSError("the injected failure of the replacement")
            real(source, destination)

        with mock.patch.object(os, "replace", side_effect=replace):
            with self.assertRaises(self.generator.GeneratorError) as failure:
                self.generator.publish(self.generated)

        self.assertIn("did not restore the original state", str(failure.exception))
        self.assertIn("old:", existing.read_text(encoding="utf-8"))

    def test_an_interrupted_publication_is_reported_as_an_interruption(self) -> None:
        self.source("a.yml")
        self.source("b.yml")
        real = os.replace

        def replace(source, destination) -> None:
            if str(destination).endswith("b.yml"):
                raise KeyboardInterrupt("the injected interruption")
            real(source, destination)

        with mock.patch.object(os, "replace", side_effect=replace):
            with self.assertRaises(KeyboardInterrupt):
                self.generator.publish(self.generated)

        self.assertEqual({}, self.tree(), "the interrupted publication left a workflow behind")

    def test_a_failed_chmod_leaves_no_temporary_file_behind(self) -> None:
        existing = self.committed("a.yml", body="old:\n", mode=0o640)
        self.source("a.yml", body="new:\n")
        self.source("b.yml")
        real = os.chmod

        def chmod(path, mode, **options):
            if str(path).endswith(".yml.tmp"):
                raise OSError("the injected failure of the chmod")
            real(path, mode, **options)

        with mock.patch.object(os, "chmod", side_effect=chmod):
            with self.assertRaises(self.generator.GeneratorError):
                self.generator.publish(self.generated)

        self.assertEqual(
            {"a.yml"},
            {path.name for path in self.workflows.iterdir()},
            "the failed preparation left a file behind",
        )
        self.assertIn("old:", existing.read_text(encoding="utf-8"))
        self.assertEqual(0o640, existing.stat().st_mode & 0o777)

    def test_a_failed_write_leaves_no_temporary_file_behind(self) -> None:
        self.source("a.yml")
        self.source("b.yml")
        real = os.fdopen
        streams = []

        class FailingStream:
            """A stream that fails on the write and counts its own closes."""

            def __init__(self, stream):
                self.stream = stream
                self.closes = 0

            def write(self, payload):
                raise OSError("the injected failure of the write")

            def __enter__(self):
                return self

            def __exit__(self, *exception):
                self.close()
                return False

            def close(self):
                self.closes += 1
                self.stream.close()

        def fdopen(handle, *arguments, **options):
            stream = FailingStream(real(handle, *arguments, **options))
            streams.append(stream)
            return stream

        with mock.patch.object(os, "fdopen", side_effect=fdopen):
            with self.assertRaises(self.generator.GeneratorError):
                self.generator.publish(self.generated)

        self.assertEqual({}, self.tree(), "the failed write left a file behind")
        self.assertEqual(1, len(streams))
        self.assertEqual(1, streams[0].closes, "the stream was not closed exactly once")

    def test_a_failed_stream_creation_closes_the_descriptor(self) -> None:
        self.source("a.yml")
        handles = []

        def fdopen(handle, *arguments, **options):
            handles.append(handle)
            raise OSError("the injected failure of the stream creation")

        with mock.patch.object(os, "fdopen", side_effect=fdopen):
            with self.assertRaises(self.generator.GeneratorError):
                self.generator.publish(self.generated)

        self.assertEqual(1, len(handles))
        with self.assertRaises(OSError):
            os.fstat(handles[0])
        self.assertEqual({}, self.tree(), "the failed preparation left a file behind")

    def test_the_failed_rollback_reports_every_failed_restoration(self) -> None:
        self.committed("a.yml", body="old:\n")
        self.committed("b.yml", body="old:\n")
        self.source("a.yml", body="new:\n")
        self.source("b.yml", body="new:\n")
        real = os.replace
        publication = OSError("the injected failure of the publication")

        def replace(source, destination) -> None:
            if str(destination).endswith(("a.yml", "b.yml")):
                raise publication
            real(source, destination)

        with mock.patch.object(os, "replace", side_effect=replace):
            with self.assertRaises(self.generator.GeneratorError) as failure:
                self.generator.publish(self.generated)

        message = str(failure.exception)
        self.assertIn("did not restore the original state", message)
        self.assertIn("a.yml", message)
        self.assertIn("b.yml", message)
        self.assertIs(publication, failure.exception.__cause__)
        self.assertEqual({"a.yml", "b.yml"}, {path.name for path in self.workflows.iterdir()})

    def restoration_failure(self, close_fails: bool = False):
        """Fail the publication and the stream creation of the restoration.

        The descriptor of the temporary file of the restoration is recorded, so
        the state of the descriptor can be checked after the publication.
        """
        self.committed("a.yml", body="old:\n")
        self.source("a.yml", body="new:\n")
        real_mkstemp = tempfile.mkstemp
        real_fdopen = os.fdopen
        real_close = os.close
        handles = []
        publication = OSError("the injected failure of the publication")

        def mkstemp(*arguments, **options):
            handle, path = real_mkstemp(*arguments, **options)
            handles.append((handle, path))
            return handle, path

        def is_restoration(handle: int) -> bool:
            return any(
                recorded == handle and path.endswith(".restore.tmp")
                for recorded, path in handles
            )

        def fdopen(handle, *arguments, **options):
            if is_restoration(handle):
                raise OSError("the injected failure of the stream creation")
            return real_fdopen(handle, *arguments, **options)

        def close(handle):
            if close_fails and is_restoration(handle):
                raise OSError("the injected failure of the closure")
            real_close(handle)

        def replace(source, destination) -> None:
            raise publication

        with mock.patch.object(tempfile, "mkstemp", side_effect=mkstemp):
            with mock.patch.object(os, "fdopen", side_effect=fdopen):
                with mock.patch.object(os, "close", side_effect=close):
                    with mock.patch.object(os, "replace", side_effect=replace):
                        with self.assertRaises(self.generator.GeneratorError) as failure:
                            self.generator.publish(self.generated)

        restorations = [
            (handle, pathlib.Path(path))
            for handle, path in handles
            if path.endswith(".restore.tmp")
        ]
        self.assertEqual(1, len(restorations))
        return failure.exception, restorations[0], publication

    def test_a_failed_restoration_closes_the_descriptor(self) -> None:
        error, (descriptor, temporary), publication = self.restoration_failure()

        with self.assertRaises(OSError):
            os.fstat(descriptor)
        self.assertFalse(temporary.exists(), "the temporary file of the restoration is left behind")
        message = str(error)
        self.assertIn("did not restore the original state", message)
        self.assertIn("a.yml", message)
        self.assertIn("the injected failure of the stream creation", message)
        self.assertIs(publication, error.__cause__)
        self.assertEqual({"a.yml"}, {path.name for path in self.workflows.iterdir()})

    def test_a_failed_closure_does_not_hide_the_restoration_error(self) -> None:
        error, (descriptor, temporary), publication = self.restoration_failure(close_fails=True)

        message = str(error)
        self.assertIn("the injected failure of the stream creation", message)
        self.assertIn("the injected failure of the closure", message)
        self.assertIs(publication, error.__cause__)
        self.assertFalse(temporary.exists(), "the temporary file of the restoration is left behind")
        # The closure failed, so the descriptor is still open: the test closes it
        # itself instead of leaving it to the process.
        os.close(descriptor)

    def test_a_successful_publication_creates_the_expected_workflows(self) -> None:
        stale = self.committed("stale.yml", body="stale:\n")
        self.committed("a.yml", body="old:\n")
        unchanged = self.committed("c.yml", body="same:\n")
        self.source("a.yml", body="new:\n")
        self.source("b.yml")
        self.source("c.yml", body="same:\n")

        written = self.publish()

        self.assertFalse(stale.exists(), "the stale workflow was not removed")
        self.assertEqual(
            {"a.yml", "b.yml", "c.yml"},
            {path.name for path in self.workflows.iterdir()},
        )
        self.assertIn("new:", (self.workflows / "a.yml").read_text(encoding="utf-8"))
        self.assertIn("same:", unchanged.read_text(encoding="utf-8"))
        self.assertIn("b.yml", written)
        self.assertIn("-stale.yml", written)


class BuildWorkflowContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.ci = workflow("build.yml")

    def test_required_triggers(self) -> None:
        events = triggers(self.ci)
        self.assertEqual(["pull_request", "push", "workflow_dispatch"], sorted(events))
        self.assertEqual(["main"], events["push"]["branches"])
        self.assertIsInstance(events["pull_request"], dict)
        self.assertIsNone(events["pull_request"].get("paths"))
        self.assertIsNone(events["pull_request"].get("paths-ignore"))

    def test_job_names_and_timeouts(self) -> None:
        expected = {
            "contract-tests": "Contract common tests",
            "engine-tests": "Engine common tests",
            "jvm-build": "JVM build",
            "android-compile": "Android compilation",
            "static-checks": "Static checks",
            "consumer": "Independent consumer",
            "api-and-docs": "Public API and documentation",
            "release-policy": "Release automation policy",
            "ci-gate": "CI gate",
            "release": "Semantic release",
        }
        self.assertEqual(list(expected), list(self.ci["jobs"]))
        for job, body in self.ci["jobs"].items():
            self.assertEqual(expected[job], body["name"])
            if ("build.yml", job) in REUSABLE_CALL_JOBS:
                # A job that calls a reusable workflow has no steps and therefore no
                # timeout: GitHub does not accept `timeout-minutes` for such a job.
                self.assertNotIn("timeout-minutes", body)
                continue
            self.assertIsInstance(body["timeout-minutes"], int)
            self.assertGreaterEqual(body["timeout-minutes"], 1)

    def test_required_gate_waits_for_all_lanes(self) -> None:
        gate = self.ci["jobs"]["ci-gate"]
        self.assertEqual("CI gate", gate["name"])
        self.assertIn("always()", gate["if"])
        self.assertEqual(
            {
                "contract-tests",
                "engine-tests",
                "jvm-build",
                "android-compile",
                "static-checks",
                "consumer",
                "api-and-docs",
                "release-policy",
            },
            set(gate["needs"]),
        )
        for lane in gate["needs"]:
            value = gate["env"][f"{lane.upper().replace('-', '_')}"]
            self.assertIn(f"needs.{lane}.result", value)

    def test_test_lanes_execute_common_tests_and_verify_report(self) -> None:
        for job, module in (("contract-tests", "sync-contract"), ("engine-tests", "sync-engine")):
            runs = commands(self.ci, job)
            gradle = [run for run in runs if run.startswith("./gradlew")]
            self.assertEqual(1, len(gradle))
            self.assertIn(f":{module}:jvmTest", gradle[0])
            verify = [run for run in runs if "scripts/check-test-results.py" in run]
            self.assertEqual(1, len(verify))
            self.assertIn(f"--label {module}", verify[0])
            self.assertIn(f"{module}/build/test-results/jvmTest", verify[0])
            uploads = [
                step
                for step in steps_of(self.ci, job)
                if action_base(step.get("uses", "")) == "actions/upload-artifact"
            ]
            self.assertEqual(1, len(uploads))
            with_values = uploads[0]["with"]
            self.assertIn(f"{module}/build/test-results/jvmTest/", with_values["path"])
            self.assertIn(f"{module}/build/reports/tests/jvmTest/", with_values["path"])
            self.assertGreaterEqual(with_values["retention-days"], 1)
            self.assertIn("always()", uploads[0]["if"])

    def test_jvm_build_lane_builds_targets_without_rerunning_tests(self) -> None:
        runs = commands(self.ci, "jvm-build")
        gradle = [run for run in runs if "./gradlew" in run]
        self.assertEqual(1, len(gradle))
        for task in (":sync-contract:jvmJar", ":sync-engine:jvmJar", ":examples:assemble"):
            self.assertIn(task, gradle[0])
        self.assertNotIn("sync-testkit", gradle[0])
        self.assertNotIn("jvmTest", gradle[0])

    def test_android_lane_compiles_supported_targets_only(self) -> None:
        runs = commands(self.ci, "android-compile")
        gradle = [run for run in runs if "./gradlew" in run]
        self.assertEqual(1, len(gradle))
        for module in ("sync-contract", "sync-engine"):
            self.assertIn(f":{module}:compileAndroidMain", gradle[0])
        self.assertNotIn("sync-testkit", gradle[0])
        self.assertNotIn("connectedAndroidTest", gradle[0])
        self.assertNotIn("ios", gradle[0].lower())

    def test_static_lane_runs_quality_workflow_and_yaml_gates(self) -> None:
        runs = "\n".join(commands(self.ci, "static-checks"))
        for expected in (
            "scripts/ktlint-lint.py --require",
            "detektAll",
            "scripts/pkl-workflows.py check",
            "scripts/pkl-workflows.py test",
            "scripts/check-action-pins.py",
            "actionlint",
            "yamllint",
            "unittest discover -s scripts/tests",
        ):
            self.assertIn(expected, runs)

    def test_consumer_lane_resolves_the_published_artifacts_outside_the_root_project(self) -> None:
        runs = commands(self.ci, "consumer")
        self.assertIn("scripts/test-local-consumer.sh", runs)

    def test_api_and_docs_lane_checks_the_baseline_and_builds_the_documentation(self) -> None:
        runs = "\n".join(commands(self.ci, "api-and-docs"))
        self.assertIn("checkKotlinAbi", runs)
        self.assertIn(":docs:dokkaGeneratePublicationHtml", runs)

    def test_every_job_uses_jdk_21_and_gradle(self) -> None:
        for job_id, job in self.ci["jobs"].items():
            steps = job.get("steps") or []
            if ("build.yml", job_id) in REUSABLE_CALL_JOBS:
                # The release job calls the reusable workflow; the workflow itself owns
                # its toolchain.
                continue
            if job_id == "release-policy":
                # The release policy lane lints the commits and the release notes with
                # the Node toolchain, not with Gradle.
                self.assertEqual(
                    [],
                    [step for step in steps if action_base(step.get("uses", "")) == "actions/setup-java"],
                )
                self.assertEqual(
                    1,
                    len([step for step in steps if action_base(step.get("uses", "")) == "jdx/mise-action"]),
                )
                continue
            if job_id == "ci-gate":
                continue
            java_steps = [step for step in steps if action_base(step.get("uses", "")) == "actions/setup-java"]
            self.assertEqual(1, len(java_steps), job_id)
            self.assertEqual("temurin", java_steps[0]["with"]["distribution"])
            self.assertEqual("21", str(java_steps[0]["with"]["java-version"]))
            gradle_steps = [
                step for step in steps if action_base(step.get("uses", "")) == "gradle/actions/setup-gradle"
            ]
            self.assertEqual(1, len(gradle_steps), job_id)

    def test_permissions_and_concurrency(self) -> None:
        self.assertEqual({"contents": "read"}, self.ci["permissions"])
        self.assertIn("${{ github.ref }}", self.ci["concurrency"]["group"])
        self.assertTrue(self.ci["concurrency"]["cancel-in-progress"])
        for job_id, job in self.ci["jobs"].items():
            if ("build.yml", job_id) in WRITE_PERMISSION_JOBS:
                # The publication creates the GitHub Release and therefore needs the
                # write permission of the release job.
                self.assertEqual({"contents": "write"}, job.get("permissions"))
                continue
            self.assertIsNone(job.get("permissions"))

    def test_only_supported_targets_are_configured(self) -> None:
        for path in sorted(WORKFLOWS_DIR.glob("*.yml")):
            document = workflow(path.name)
            for job_id, job in document["jobs"].items():
                if (path.name, job_id) in REUSABLE_CALL_JOBS:
                    self.assertNotIn("runs-on", job)
                else:
                    self.assertIn(job["runs-on"], SUPPORTED_RUNNERS)
                self.assertNotIn("strategy", job)


class SecurityContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.documents = all_documents()
        cls.lock_entries = cls.lock_file_entries()

    @classmethod
    def lock_file_entries(cls) -> dict[str, tuple[str, str]]:
        entries: dict[str, tuple[str, str]] = {}
        for line in LOCK_FILE.read_text(encoding="utf-8").splitlines():
            match = LOCK_ENTRY_PATTERN.match(line)
            if match is not None:
                base = match.group("base")
                assert base not in entries, f"duplicate lock entry for {base}"
                entries[base] = (match.group("sha"), match.group("version"))
        return entries

    def test_every_third_party_action_is_pinned_to_a_locked_commit(self) -> None:
        referenced: set[str] = set()
        checked = 0
        for name, document in self.documents.items():
            for value in uses_of(document):
                if value.startswith("./") or value.startswith("docker://"):
                    continue
                checked += 1
                base, _, reference = value.partition("@")
                referenced.add(base)
                self.assertRegex(reference, SHA_PATTERN, f"{name}: {value} is not a commit SHA")
                self.assertIn(base, self.lock_entries, f"{name}: {base} is missing from the lock file")
                self.assertEqual(self.lock_entries[base][0], reference, f"{name}: {base} lock mismatch")
        self.assertGreater(checked, 0)
        self.assertEqual(set(self.lock_entries), referenced)

    def test_lock_entries_carry_human_readable_versions(self) -> None:
        self.assertGreater(len(self.lock_entries), 0)
        for base, (sha, version) in self.lock_entries.items():
            self.assertRegex(sha, SHA_PATTERN, base)
            self.assertTrue(version.startswith("v"), f"{base} has no release tag")

    def test_every_checkout_leaves_no_credential(self) -> None:
        for name, document in self.documents.items():
            for job_id, job in document["jobs"].items():
                for step in job.get("steps") or []:
                    if action_base(step.get("uses", "")) != "actions/checkout":
                        continue
                    with_values = step.get("with") or {}
                    self.assertIs(False, with_values.get("persist-credentials"), f"{name}:{job_id}")

    def test_write_permissions_are_explicit_and_minimal(self) -> None:
        for name, document in self.documents.items():
            basename = pathlib.Path(name).name
            permissions = document.get("permissions") or {}
            writes = {key: value for key, value in permissions.items() if value == "write"}
            if basename == "dependency-submission.yml":
                self.assertEqual({"contents": "write"}, permissions)
            else:
                self.assertEqual({}, writes, f"{basename} grants write access at workflow level")
            for job_id, job in document["jobs"].items():
                job_permissions = job.get("permissions") or {}
                job_writes = {key: value for key, value in job_permissions.items() if value == "write"}
                if basename == "codeql.yml" and job_id == "analyze":
                    self.assertEqual({"security-events": "write"}, job_writes)
                elif (basename, job_id) in WRITE_PERMISSION_JOBS:
                    # The publication creates the GitHub Release; the release commit and
                    # the release tag are pushed with the repository-scoped deploy key,
                    # not with the workflow token.
                    self.assertEqual({"contents": "write"}, job_writes)
                else:
                    self.assertEqual({}, job_writes, f"{basename}:{job_id} grants write access")

    def test_every_workflow_has_per_ref_cancelling_concurrency(self) -> None:
        for name, document in self.documents.items():
            concurrency = document.get("concurrency") or {}
            self.assertIn("${{ github.ref }}", concurrency.get("group", ""), name)
            if pathlib.Path(name).name == "semantic-release.yml":
                # A running release is never cancelled: it publishes the release commit
                # and the tag, and cancelling it halfway would leave the repository in a
                # state the recovery path has to repair.
                self.assertFalse(concurrency.get("cancel-in-progress"), name)
            else:
                self.assertTrue(concurrency.get("cancel-in-progress"), name)

    def test_every_job_has_an_explicit_timeout(self) -> None:
        for name, document in self.documents.items():
            for job_id, job in document["jobs"].items():
                if (pathlib.Path(name).name, job_id) in REUSABLE_CALL_JOBS:
                    # GitHub does not accept `timeout-minutes` for a job that calls a
                    # reusable workflow; the called workflow owns its own timeouts.
                    self.assertNotIn("timeout-minutes", job, f"{name}:{job_id}")
                    continue
                self.assertIsInstance(job.get("timeout-minutes"), int, f"{name}:{job_id}")
                self.assertGreaterEqual(job["timeout-minutes"], 1, f"{name}:{job_id}")


class CoverageWorkflowContractTest(unittest.TestCase):
    def test_coverage_runs_on_main_and_dispatch_only(self) -> None:
        document = workflow("coverage.yml")
        events = triggers(document)
        self.assertEqual(["push", "workflow_dispatch"], sorted(events))
        self.assertEqual(["main"], events["push"]["branches"])
        self.assertEqual({"contents": "read"}, document["permissions"])

    def test_coverage_runs_tests_and_produces_xml_and_html(self) -> None:
        document = workflow("coverage.yml")
        run = "\n".join(commands(document, "coverage"))
        for expected in (
            ":sync-contract:jvmTest",
            ":sync-engine:jvmTest",
            ":koverXmlReport",
            ":koverHtmlReport",
            ":koverVerify",
        ):
            self.assertIn(expected, run)
        self.assertNotIn("sync-testkit", run)
        self.assertNotIn("examples", run)
        uploads = [
            step
            for step in steps_of(document, "coverage")
            if action_base(step.get("uses", "")) == "actions/upload-artifact"
        ]
        self.assertEqual(1, len(uploads))
        with_values = uploads[0]["with"]
        self.assertEqual("coverage-report", with_values["name"])
        self.assertIn("build/reports/kover/", with_values["path"])
        self.assertNotIn("sync-testkit", with_values["path"])
        self.assertNotIn("examples", with_values["path"])
        self.assertGreaterEqual(with_values["retention-days"], 1)
        self.assertLessEqual(with_values["retention-days"], 30)
        self.assertIn("always()", uploads[0]["if"])


class CodeQLWorkflowContractTest(unittest.TestCase):
    def test_codeql_triggers(self) -> None:
        events = triggers(workflow("codeql.yml"))
        self.assertEqual(["push", "schedule", "workflow_dispatch"], sorted(events))
        self.assertEqual(["main"], events["push"]["branches"])
        self.assertEqual(1, len(events["schedule"]))
        cron = events["schedule"][0]["cron"].split()
        self.assertEqual(5, len(cron))
        self.assertIn(cron[4], {"0", "1", "7"})
        document = workflow("codeql.yml")
        self.assertEqual({"contents": "read"}, document["permissions"])

    def test_codeql_builds_kmp_modules_before_analysis(self) -> None:
        document = workflow("codeql.yml")
        analyze = document["jobs"]["analyze"]
        self.assertEqual("ubuntu-latest", analyze["runs-on"])
        self.assertGreaterEqual(analyze["timeout-minutes"], 1)
        self.assertEqual("write", analyze["permissions"]["security-events"])
        self.assertEqual("read", analyze["permissions"]["contents"])
        self.assertEqual("read", analyze["permissions"]["actions"])
        steps = steps_of(document, "analyze")
        init = [step for step in steps if action_base(step.get("uses", "")) == "github/codeql-action/init"]
        self.assertEqual(1, len(init))
        self.assertEqual("java-kotlin", init[0]["with"]["languages"])
        self.assertEqual("manual", init[0]["with"]["build-mode"])
        run = "\n".join(commands(document, "analyze"))
        for task in (
            ":sync-contract:compileKotlinJvm",
            ":sync-engine:compileKotlinJvm",
            ":sync-contract:compileAndroidMain",
            ":sync-engine:compileAndroidMain",
        ):
            self.assertIn(task, run)
        analyze_steps = [
            step for step in steps if action_base(step.get("uses", "")) == "github/codeql-action/analyze"
        ]
        self.assertEqual(1, len(analyze_steps))


class DependencySubmissionContractTest(unittest.TestCase):
    def test_dependency_submission_uses_minimal_write_permission(self) -> None:
        document = workflow("dependency-submission.yml")
        events = triggers(document)
        self.assertIn("push", events)
        self.assertEqual(["main"], events["push"]["branches"])
        self.assertEqual({"contents": "write"}, document["permissions"])

    def test_dependency_submission_skips_tests_and_device_tasks(self) -> None:
        document = workflow("dependency-submission.yml")
        job = document["jobs"]["submit-dependencies"]
        self.assertGreaterEqual(job["timeout-minutes"], 1)
        steps = steps_of(document, "submit-dependencies")
        submission = [
            step
            for step in steps
            if action_base(step.get("uses", "")) == "gradle/actions/dependency-submission"
        ]
        self.assertEqual(1, len(submission))
        self.assertIn("-x test", submission[0]["with"]["additional-arguments"])
        run = "\n".join(commands(document, "submit-dependencies"))
        self.assertNotIn("jvmTest", run)
        self.assertNotIn("connectedAndroidTest", run)


class LocalRecipeContractTest(unittest.TestCase):
    """The local recipes mirror the lanes of the CI.

    The `justfile` and the modules under `.just/` are the entry point of every
    local verification. A recipe that drifts from the lane it mirrors answers a
    question the pull request does not ask, so the mirror is asserted here: a
    lane of the workflow without a recipe is a lane nobody can run locally, and
    a recipe without a lane is a command that answers a question nobody asked.
    """

    @classmethod
    def setUpClass(cls) -> None:
        cls.ci = workflow("build.yml")
        # The gate aggregates the lanes and the release job publishes; neither of
        # them is a lane of its own.
        cls.lanes = set(cls.ci["jobs"]) - {"ci-gate", "release"}

    def test_every_lane_of_the_workflow_has_a_recipe(self) -> None:
        recipes = ci_recipes()
        for lane in self.lanes:
            self.assertIn(lane, recipes, f"the lane '{lane}' has no local recipe")
        self.assertEqual(
            self.lanes,
            set(recipes) - {"gate"},
            "a recipe exists that mirrors no lane of the workflow",
        )

    def test_the_gate_runs_every_lane(self) -> None:
        recipes = ci_recipes()
        self.assertIn("gate", recipes)
        self.assertEqual(self.lanes, set(recipes["gate"]))

    def test_the_repository_has_a_justfile_and_no_makefile(self) -> None:
        self.assertTrue((ROOT / "justfile").is_file())
        self.assertFalse((ROOT / "Makefile").exists())

    def test_every_declared_module_exists(self) -> None:
        justfile = (ROOT / "justfile").read_text()
        modules = re.findall(r"^mod (\S+) '([^']+)'$", justfile, re.MULTILINE)
        self.assertTrue(modules)
        for _, path in modules:
            self.assertTrue(
                (ROOT / path / "mod.just").is_file(),
                f"the module '{path}' has no mod.just",
            )

    @unittest.skipUnless(shutil.which("just"), "just is not installed")
    def test_the_justfile_parses_and_lists_the_recipes(self) -> None:
        result = subprocess.run(
            ["just", "--list", "ci"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        for lane in self.lanes:
            self.assertIn(lane, result.stdout)


if __name__ == "__main__":
    unittest.main()
