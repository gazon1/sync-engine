"""Tests for scripts/check-test-results.py."""

from __future__ import annotations

import pathlib
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "check-test-results.py"


def write_suite(directory: pathlib.Path, name: str, tests: int, failures: int = 0, errors: int = 0, skipped: int = 0) -> None:
    directory.mkdir(parents=True, exist_ok=True)
    (directory / f"TEST-{name}.xml").write_text(
        f'<testsuite name="{name}" tests="{tests}" skipped="{skipped}" failures="{failures}" errors="{errors}">'
        f'<testcase name="a"/><testcase name="b"/></testsuite>',
        encoding="utf-8",
    )


def run_script(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT), *args],
        capture_output=True,
        text=True,
        check=False,
    )


class CheckTestResultsTest(unittest.TestCase):
    def test_passing_suite_is_summarized(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            directory = pathlib.Path(temporary)
            write_suite(directory, "ExampleTest", tests=3)
            result = run_script("--label", "example", "--min-tests", "1", str(directory))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("| 1 | 3 | 3 | 0 | 0 | 0 | 3 |", result.stdout)

    def test_missing_report_fails(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            result = run_script(pathlib.Path(temporary) / "missing")
            self.assertNotEqual(0, result.returncode)

    def test_empty_report_directory_fails(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            directory = pathlib.Path(temporary)
            result = run_script("--min-tests", "1", str(directory))
            self.assertNotEqual(0, result.returncode)
            self.assertIn("no JUnit XML reports", result.stderr)

    def test_invalid_junit_xml_fails(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            directory = pathlib.Path(temporary)
            directory.mkdir(parents=True, exist_ok=True)
            (directory / "TEST-Broken.xml").write_text("<testsuite", encoding="utf-8")
            result = run_script("--min-tests", "1", str(directory))
            self.assertNotEqual(0, result.returncode)
            self.assertIn("not valid JUnit XML", result.stderr)

    def test_error_element_fails_and_is_counted(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            directory = pathlib.Path(temporary)
            directory.mkdir(parents=True, exist_ok=True)
            (directory / "TEST-ErroredTest.xml").write_text(
                '<testsuite name="ErroredTest" tests="2" skipped="0" failures="0" errors="1">'
                '<testcase name="a"/><testcase name="b"><error message="boom"/></testcase>'
                "</testsuite>",
                encoding="utf-8",
            )
            result = run_script("--min-tests", "1", str(directory))
            self.assertNotEqual(0, result.returncode)
            self.assertIn("| 1 | 2 | 1 | 0 | 0 | 1 | 2 |", result.stdout)
            self.assertIn("0 failure(s) and 1 error(s)", result.stderr)

    def test_empty_run_fails_when_minimum_is_required(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            directory = pathlib.Path(temporary)
            write_suite(directory, "EmptyTest", tests=0)
            result = run_script("--min-tests", "1", str(directory))
            self.assertNotEqual(0, result.returncode)

    def test_all_skipped_tests_do_not_count_as_executed(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            directory = pathlib.Path(temporary)
            write_suite(directory, "SkippedTest", tests=2, skipped=2)
            result = run_script("--min-tests", "1", str(directory))
            self.assertNotEqual(0, result.returncode)

    def test_failed_test_fails(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            directory = pathlib.Path(temporary)
            directory.mkdir(parents=True, exist_ok=True)
            (directory / "TEST-FailingTest.xml").write_text(
                '<testsuite name="FailingTest" tests="2" skipped="0" failures="1" errors="0">'
                '<testcase name="a"/><testcase name="b"><failure message="boom"/></testcase>'
                "</testsuite>",
                encoding="utf-8",
            )
            result = run_script("--min-tests", "1", str(directory))
            self.assertNotEqual(0, result.returncode)
            self.assertIn("FailingTest", result.stderr + result.stdout)
            self.assertIn("failure(s) and 0 error(s)", result.stderr)


if __name__ == "__main__":
    unittest.main()
