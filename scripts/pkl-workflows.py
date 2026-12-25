#!/usr/bin/env python3
"""Generate or check the GitHub Actions workflows from their Pkl sources.

The committed workflows under `.github/workflows/` are generated from
`.github/pkl/`. The Pkl CLI version is pinned in mise.toml; the Pantry
packages are pinned in `.github/PklProject` and resolved in
`.github/PklProject.deps.json`.

Modes:
    generate  evaluate into a temporary directory, validate, then replace YAML
    check     evaluate into a temporary directory and compare (writes nothing)
    test      run the Pkl tests of the shared workflow policy
"""

from __future__ import annotations

import argparse
import difflib
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
PKL_PROJECT_DIR = REPO_ROOT / ".github"
PKL_ENTRYPOINT = PKL_PROJECT_DIR / "pkl" / "index.pkl"
WORKFLOWS_DIR = REPO_ROOT / ".github" / "workflows"
MISE_TOML = REPO_ROOT / "mise.toml"
TESTS_DIR = PKL_PROJECT_DIR / "pkl" / "tests"

GENERATED_HEADER = "# Generated from Pkl. DO NOT EDIT."


class GeneratorError(RuntimeError):
    """A failure that must stop the run before anything is published."""


def pinned_pkl_version() -> str:
    text = MISE_TOML.read_text(encoding="utf-8")
    match = re.search(r'^pkl\s*=\s*"([^"]+)"', text, re.MULTILINE)
    if match is None:
        raise GeneratorError(f"{MISE_TOML} does not pin a Pkl version.")
    return match.group(1)


def pkl_binary() -> tuple[str, str]:
    binary = shutil.which("pkl")
    if binary is None:
        mise = shutil.which("mise")
        if mise is None:
            raise GeneratorError("The Pkl CLI is not on PATH. Install it with 'mise install'.")
        found = subprocess.run([mise, "which", "pkl"], capture_output=True, text=True, check=False)
        if found.returncode != 0:
            raise GeneratorError("The Pkl CLI is not installed. Run 'mise install'.")
        binary = found.stdout.strip()

    reported = subprocess.run([binary, "--version"], capture_output=True, text=True, check=False).stdout
    match = re.search(r"(\d+\.\d+\.\d+)", reported)
    if match is None:
        raise GeneratorError(f"The Pkl CLI reported an unreadable version: {reported.strip()}")
    return binary, match.group(1)


def evaluate(binary: str, output_dir: Path) -> Path:
    output_dir.mkdir(parents=True, exist_ok=True)
    result = subprocess.run(
        [
            binary,
            "eval",
            "--project-dir",
            str(PKL_PROJECT_DIR),
            "-m",
            str(output_dir),
            str(PKL_ENTRYPOINT),
        ],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        raise GeneratorError(
            "The Pkl evaluation failed. Nothing was published.\n"
            + (result.stdout or "")
            + (result.stderr or "")
        )
    generated = output_dir / "workflows"
    if not generated.is_dir() or not any(generated.glob("*.yml")):
        raise GeneratorError("The Pkl evaluation produced no workflows.")
    return generated


def validate(generated: Path) -> None:
    for path in sorted(generated.glob("*.yml")):
        text = path.read_text(encoding="utf-8")
        if not text.startswith(GENERATED_HEADER):
            raise GeneratorError(f"{path.name} is missing the generated-file header.")
        if "\njobs:" not in text:
            raise GeneratorError(f"{path.name} declares no jobs.")


def generated_files(generated: Path) -> dict[str, str]:
    return {path.name: path.read_text(encoding="utf-8") for path in sorted(generated.glob("*.yml"))}


def committed_workflows() -> dict[str, str]:
    if not WORKFLOWS_DIR.is_dir():
        return {}
    return {path.name: path.read_text(encoding="utf-8") for path in sorted(WORKFLOWS_DIR.glob("*.yml"))}


def is_generated(text: str) -> bool:
    return text.startswith(GENERATED_HEADER)


def report_difference(name: str, expected: str, actual: str) -> str:
    return "".join(
        difflib.unified_diff(
            actual.splitlines(keepends=True),
            expected.splitlines(keepends=True),
            fromfile=f"committed/{name}",
            tofile=f"generated/{name}",
        ),
    )


def publish(generated: Path) -> list[str]:
    expected = generated_files(generated)
    WORKFLOWS_DIR.mkdir(parents=True, exist_ok=True)
    declared = set(expected)
    removals = [
        path
        for path in sorted(WORKFLOWS_DIR.glob("*.yml"))
        if path.name not in declared and is_generated(path.read_text(encoding="utf-8"))
    ]

    originals: dict[Path, tuple[bytes, int]] = {}
    for path in [*(WORKFLOWS_DIR / name for name in expected), *removals]:
        if path.exists():
            originals[path] = (path.read_bytes(), path.stat().st_mode & 0o777)

    staged: list[tuple[Path, Path]] = []
    written: list[str] = []
    try:
        for name, payload in expected.items():
            destination = WORKFLOWS_DIR / name
            if destination.exists() and destination.read_text(encoding="utf-8") == payload:
                if destination.stat().st_mode & 0o044 != 0o044:
                    os.chmod(destination, 0o644)
                    written.append(name)
                continue
            handle, temporary = tempfile.mkstemp(dir=WORKFLOWS_DIR, suffix=".yml.tmp")
            with os.fdopen(handle, "w", encoding="utf-8") as stream:
                stream.write(payload)
            os.chmod(temporary, 0o644)
            staged.append((Path(temporary), destination))

        for path in removals:
            path.unlink()
            written.append(f"-{path.name}")
        for temporary, destination in staged:
            os.replace(temporary, destination)
            written.append(destination.name)
    except BaseException as error:
        for temporary, _ in staged:
            temporary.unlink(missing_ok=True)
        for path, (content, mode) in originals.items():
            handle, temporary = tempfile.mkstemp(dir=WORKFLOWS_DIR, suffix=".restore.tmp")
            with os.fdopen(handle, "wb") as stream:
                stream.write(content)
            os.chmod(temporary, mode)
            os.replace(temporary, path)
        if isinstance(error, (KeyboardInterrupt, SystemExit)):
            raise
        raise GeneratorError(f"The publication failed and was rolled back: {error}") from error
    return written


def check(generated: Path) -> int:
    expected = generated_files(generated)
    actual = committed_workflows()
    problems: list[str] = []

    for name in sorted(set(expected) - set(actual)):
        problems.append(f"{name} is declared but not committed.")
    for name in sorted(set(actual) - set(expected)):
        if is_generated(actual[name]):
            problems.append(f"{name} is committed but no longer declared.")
    for name in sorted(set(expected) & set(actual)):
        if expected[name] != actual[name]:
            problems.append(f"{name} is stale.")
            print(report_difference(name, expected[name], actual[name]))

    for name in sorted(actual):
        path = WORKFLOWS_DIR / name
        if path.stat().st_mode & 0o044 != 0o044:
            problems.append(f"{name} is not readable by everybody.")

    if problems:
        print("error: the committed workflows are not what the sources produce:", file=sys.stderr)
        for problem in problems:
            print(f"  - {problem}", file=sys.stderr)
        print("Run 'just workflows' and commit the result.", file=sys.stderr)
        return 1

    print(f"{len(expected)} workflows are up to date.")
    return 0


def run_tests(binary: str) -> int:
    tests = sorted(TESTS_DIR.glob("*.test.pkl")) if TESTS_DIR.is_dir() else []
    if not tests:
        raise GeneratorError(f"{TESTS_DIR} holds no Pkl test.")
    result = subprocess.run(
        [binary, "test", "--project-dir", str(PKL_PROJECT_DIR), *[str(path) for path in tests]],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    sys.stdout.write(result.stdout or "")
    sys.stderr.write(result.stderr or "")
    if result.returncode != 0:
        print("error: the Pkl tests of the workflow sources failed.", file=sys.stderr)
        return 1
    return 0


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("mode", choices=["generate", "check", "test"])
    args = parser.parse_args(argv)

    try:
        expected_version = pinned_pkl_version()
        binary, version = pkl_binary()
        if version != expected_version:
            raise GeneratorError(
                f"The Pkl CLI is {version}, but mise.toml pins {expected_version}. "
                "Install the pinned version with 'mise install'."
            )
        if args.mode == "test":
            return run_tests(binary)

        with tempfile.TemporaryDirectory(prefix="pkl-workflows-") as temporary:
            generated = evaluate(binary, Path(temporary))
            validate(generated)
            if args.mode == "check":
                return check(generated)
            written = publish(generated)
    except GeneratorError as error:
        print(f"error: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("error: interrupted. The committed workflows were left as they were.", file=sys.stderr)
        return 130

    if written:
        for name in written:
            print(f"{'removed' if name.startswith('-') else 'wrote'} {name}")
    else:
        print("The workflows are already up to date.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
