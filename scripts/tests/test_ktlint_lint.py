"""Tests for scripts/ktlint-lint.py."""

from __future__ import annotations

import contextlib
import importlib.util
import io
import pathlib
import subprocess
import tempfile
import unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "ktlint-lint.py"


def load_script():
    spec = importlib.util.spec_from_file_location("ktlint_lint", SCRIPT)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def run_main(module, args: list[str]) -> tuple[int, str, str]:
    stdout = io.StringIO()
    stderr = io.StringIO()
    with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
        code = module.main(args)
    return code, stdout.getvalue(), stderr.getvalue()


class KtlintLintTest(unittest.TestCase):
    def setUp(self) -> None:
        self.module = load_script()

    def test_git_discovery_failure_is_an_error(self) -> None:
        git_failure = subprocess.CompletedProcess(
            ["git"],
            128,
            stdout="",
            stderr="fatal: not a git repository",
        )
        with mock.patch.object(self.module, "find_binary", return_value="/fake/ktlint"), mock.patch.object(
            self.module.subprocess,
            "run",
            return_value=git_failure,
        ) as run:
            code, _, stderr = run_main(self.module, ["--require", "--root", str(ROOT)])
        self.assertNotEqual(0, code)
        self.assertIn("git could not list the sources", stderr)
        self.assertEqual(1, run.call_count)

    def test_empty_git_listing_is_a_successful_check(self) -> None:
        git_empty = subprocess.CompletedProcess(["git"], 0, stdout="", stderr="")
        with mock.patch.object(self.module, "find_binary", return_value="/fake/ktlint"), mock.patch.object(
            self.module.subprocess,
            "run",
            return_value=git_empty,
        ) as run:
            code, stdout, _ = run_main(self.module, ["--require", "--root", str(ROOT)])
        self.assertEqual(0, code)
        self.assertIn("no Kotlin files to check", stdout)
        self.assertEqual(1, run.call_count)

    def test_successful_discovery_lints_existing_files(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            source = root / "Example.kt"
            source.write_text("package example\n", encoding="utf-8")
            git_ok = subprocess.CompletedProcess(["git"], 0, stdout="Example.kt\0", stderr="")
            ktlint_ok = subprocess.CompletedProcess(["ktlint"], 0, stdout="", stderr="")
            calls: list[list[str]] = []

            def fake_run(command: list[str], *args, **kwargs):
                calls.append(command)
                return git_ok if command[0] == "git" else ktlint_ok

            with mock.patch.object(self.module, "find_binary", return_value="/fake/ktlint"), mock.patch.object(
                self.module.subprocess,
                "run",
                side_effect=fake_run,
            ):
                code, _, _ = run_main(self.module, ["--require", "--root", str(root)])

        self.assertEqual(0, code)
        self.assertEqual(2, len(calls))
        git_command = calls[0]
        for expected_arg in ("--cached", "--others", "--exclude-standard", "*.kt", "*.kts"):
            self.assertIn(expected_arg, git_command)
        self.assertIn(str(source), calls[1])
        self.assertNotIn("--format", calls[1])

    def test_deleted_and_missing_paths_are_filtered_out(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            present = root / "Present.kt"
            present.write_text("package example\n", encoding="utf-8")
            git_ok = subprocess.CompletedProcess(
                ["git"],
                0,
                stdout="Deleted.kt\0Present.kt\0",
                stderr="",
            )
            with mock.patch.object(self.module.subprocess, "run", return_value=git_ok):
                files = self.module.kotlin_files(root)
        self.assertEqual([present], files)

    def test_ktlint_findings_return_failure(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            (root / "Example.kt").write_text("package example\n", encoding="utf-8")
            git_ok = subprocess.CompletedProcess(["git"], 0, stdout="Example.kt\0", stderr="")
            ktlint_findings = subprocess.CompletedProcess(["ktlint"], 1, stdout="finding", stderr="")
            calls: list[list[str]] = []

            def fake_run(command: list[str], *args, **kwargs):
                calls.append(command)
                return git_ok if command[0] == "git" else ktlint_findings

            with mock.patch.object(self.module, "find_binary", return_value="/fake/ktlint"), mock.patch.object(
                self.module.subprocess,
                "run",
                side_effect=fake_run,
            ):
                code, _, stderr = run_main(self.module, ["--root", str(root)])

        self.assertEqual(1, code)
        self.assertIn("ktlint reported findings", stderr)
        self.assertEqual(2, len(calls))

    def test_format_passes_format_flag(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            (root / "Example.kt").write_text("package example\n", encoding="utf-8")
            git_ok = subprocess.CompletedProcess(["git"], 0, stdout="Example.kt\0", stderr="")
            ktlint_ok = subprocess.CompletedProcess(["ktlint"], 0, stdout="", stderr="")
            calls: list[list[str]] = []

            def fake_run(command: list[str], *args, **kwargs):
                calls.append(command)
                return git_ok if command[0] == "git" else ktlint_ok

            with mock.patch.object(self.module, "find_binary", return_value="/fake/ktlint"), mock.patch.object(
                self.module.subprocess,
                "run",
                side_effect=fake_run,
            ):
                code, _, _ = run_main(self.module, ["--format", "--root", str(root)])

        self.assertEqual(0, code)
        self.assertIn("--format", calls[1])

    def test_explicit_files_skip_git_discovery(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            source = root / "Explicit.kt"
            source.write_text("package example\n", encoding="utf-8")
            ktlint_ok = subprocess.CompletedProcess(["ktlint"], 0, stdout="", stderr="")
            calls: list[list[str]] = []

            def fake_run(command: list[str], *args, **kwargs):
                calls.append(command)
                if command[0] == "git":
                    raise AssertionError("explicit files must not trigger git discovery")
                return ktlint_ok

            with mock.patch.object(self.module, "find_binary", return_value="/fake/ktlint"), mock.patch.object(
                self.module.subprocess,
                "run",
                side_effect=fake_run,
            ):
                code, _, _ = run_main(self.module, [str(source)])

        self.assertEqual(0, code)
        self.assertEqual(1, len(calls))
        self.assertIn(str(source), calls[0])

    def test_missing_ktlint_fails_with_require_and_skips_without_it(self) -> None:
        with mock.patch.object(self.module, "find_binary", return_value=None):
            required_code, _, required_stderr = run_main(self.module, ["--require"])
            optional_code, optional_stdout, _ = run_main(self.module, [])
        self.assertEqual(1, required_code)
        self.assertIn("ktlint is not installed", required_stderr)
        self.assertEqual(0, optional_code)
        self.assertIn("ktlint is not installed", optional_stdout)


if __name__ == "__main__":
    unittest.main()
