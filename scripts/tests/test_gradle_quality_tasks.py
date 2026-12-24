"""Checks of the Gradle quality task wiring.

These tests let Gradle answer what is actually registered instead of repeating
a task list in Python:

- the root Kover report graph contains only the production modules;
- `detektAll` covers every registered Detekt source-set task of the production
  modules and nothing else;
- newly registered Detekt source-set tasks are picked up automatically.
"""

from __future__ import annotations

import pathlib
import re
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
GRADLEW = ROOT / "gradlew"
PRODUCTION_MODULES = (":sync-contract", ":sync-engine")
TASK_PATH = re.compile(r"^(:[A-Za-z0-9_:.-]+)\s+SKIPPED$", re.MULTILINE)
TASK_NAME = re.compile(r"^(detekt\w+SourceSet)\b")


def is_detekt_source_set_task(name: str) -> bool:
    return name.startswith("detekt") and name.endswith("SourceSet") and not name.startswith("detektBaseline")


def run_gradle(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [str(GRADLEW), "--no-configuration-cache", "--console=plain", *args],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
        timeout=300,
    )


def skipped_tasks(result: subprocess.CompletedProcess[str]) -> list[str]:
    return TASK_PATH.findall(result.stdout)


def registered_production_detekt_source_set_tasks() -> set[str]:
    result = run_gradle(":sync-contract:tasks", "--all", ":sync-engine:tasks", "--all")
    if result.returncode != 0:
        raise AssertionError(result.stdout + result.stderr)
    tasks: set[str] = set()
    current_project: str | None = None
    for line in result.stdout.splitlines():
        header = re.match(r"Tasks runnable from project '(:[^']+)'", line)
        if header is not None:
            current_project = header.group(1)
            continue
        if current_project not in PRODUCTION_MODULES:
            continue
        task = TASK_NAME.match(line)
        if task is not None and is_detekt_source_set_task(task.group(1)):
            tasks.add(f"{current_project}:{task.group(1)}")
    return tasks


class KoverProductionCoverageTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        result = run_gradle(":koverXmlReport", ":koverHtmlReport", ":koverVerify", "--dry-run")
        if result.returncode != 0:
            raise AssertionError(result.stdout + result.stderr)
        cls.tasks = skipped_tasks(result)

    def test_root_coverage_uses_only_production_modules(self) -> None:
        self.assertIn(":sync-contract:koverGenerateArtifact", self.tasks)
        self.assertIn(":sync-engine:koverGenerateArtifact", self.tasks)
        self.assertIn(":sync-contract:jvmTest", self.tasks)
        self.assertIn(":sync-engine:jvmTest", self.tasks)
        foreign = [
            task
            for task in self.tasks
            if task.startswith(":sync-testkit:") or task.startswith(":examples:") or task.startswith(":docs:")
        ]
        self.assertEqual([], foreign)


class DetektAllCompletenessTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.expected = registered_production_detekt_source_set_tasks()
        result = run_gradle("detektAll", "--dry-run")
        if result.returncode != 0:
            raise AssertionError(result.stdout + result.stderr)
        cls.detekt_all_tasks = skipped_tasks(result)

    def test_detekt_all_matches_registered_source_set_tasks(self) -> None:
        self.assertGreater(len(self.expected), 0)
        actual = [task for task in self.detekt_all_tasks if task != ":detektAll"]
        self.assertEqual(sorted(self.expected), sorted(actual))
        self.assertEqual(len(actual), len(set(actual)))
        foreign = [
            task
            for task in self.detekt_all_tasks
            if task.startswith(":sync-testkit:") or task.startswith(":examples:")
        ]
        self.assertEqual([], foreign)

    def test_detekt_all_adopts_newly_registered_source_set_tasks(self) -> None:
        script = """
gradle.beforeProject { project ->
    if (project.path == ':sync-contract' || project.path == ':sync-engine') {
        project.afterEvaluate {
            project.tasks.register('detektAndroidUnitTestSourceSet')
            project.tasks.register('detektAndroidInstrumentedTestSourceSet')
        }
    }
}
"""
        with tempfile.TemporaryDirectory(prefix="detekt-init-") as temporary:
            init_script = pathlib.Path(temporary) / "register-source-sets.gradle"
            init_script.write_text(script, encoding="utf-8")
            result = run_gradle("--init-script", str(init_script), "detektAll", "--dry-run")
        if result.returncode != 0:
            raise AssertionError(result.stdout + result.stderr)
        tasks = set(skipped_tasks(result))
        for module in PRODUCTION_MODULES:
            for name in ("detektAndroidUnitTestSourceSet", "detektAndroidInstrumentedTestSourceSet"):
                self.assertIn(f"{module}:{name}", tasks)


if __name__ == "__main__":
    unittest.main()
