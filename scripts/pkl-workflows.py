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
import contextlib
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
    """Publish the generated workflows into the workflows directory.

    The publication prepares the files first and replaces them afterwards. A
    failure restores the state the working directory was in before, and the
    files the publication created are removed again.

    Two limits of the mechanism belong to its contract:

    * The restoration is not a transaction. The files are restored one after
      another, and a restoration that fails leaves the working directory
      partially changed. The problems are reported instead of being hidden, but
      nothing repairs them.
    * The publication replaces the files one after another as well, so the
      working directory is briefly incomplete. The rollback removes that
      incompleteness, it does not prevent it.
    """
    expected = generated_files(generated)
    WORKFLOWS_DIR.mkdir(parents=True, exist_ok=True)
    declared = set(expected)
    removals = [
        path
        for path in sorted(WORKFLOWS_DIR.glob("*.yml"))
        if path.name not in declared and is_generated(path.read_text(encoding="utf-8"))
    ]

    destinations = [WORKFLOWS_DIR / name for name in expected]
    originals: dict[Path, tuple[bytes, int]] = {}
    for path in [*destinations, *removals]:
        if path.exists():
            originals[path] = (path.read_bytes(), path.stat().st_mode & 0o777)

    # The destinations that did not exist before the publication. Restoring the
    # originals is not enough for them: a file that was not there before cannot be
    # restored, it has to be removed again - otherwise a publication that failed
    # half way leaves a workflow behind that no source declares.
    created = [path for path in destinations if path not in originals]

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
            # The temporary file is registered for the cleanup before it is
            # written: a failure of the write or of the permissions would
            # otherwise leave a file behind that the rollback knows nothing
            # about, and that no workflow source declares.
            staged.append((Path(temporary), destination))
            try:
                stream = os.fdopen(handle, "w", encoding="utf-8")
            except BaseException:
                # The stream takes the ownership of the descriptor only when it
                # is created: a failure of the creation leaves it open.
                with contextlib.suppress(OSError):
                    os.close(handle)
                raise
            with stream:
                stream.write(payload)
            os.chmod(temporary, 0o644)

        for path in removals:
            path.unlink()
            written.append(f"-{path.name}")
        for temporary, destination in staged:
            os.replace(temporary, destination)
            written.append(destination.name)
    except BaseException as error:
        problems = _rollback(staged, originals, created)
        if isinstance(error, (KeyboardInterrupt, SystemExit)):
            # An interruption is not a failure of the publication: it is reported
            # as it is, but a rollback that did not restore the original state is
            # never left unmentioned.
            if problems:
                error.add_note(f"The rollback did not restore the original state: {'; '.join(problems)}")
            raise
        if problems:
            raise GeneratorError(
                f"The publication failed and the rollback did not restore the original state: "
                f"{error} ({'; '.join(problems)})"
            ) from error
        raise GeneratorError(f"The publication failed and was rolled back: {error}") from error
    return written


def _rollback(
    staged: list[tuple[Path, Path]],
    originals: dict[Path, tuple[bytes, int]],
    created: list[Path],
) -> list[str]:
    """Restore the working directory after a failed publication.

    The staged temporary files are removed, the files the publication created are
    removed again and the files that existed before are restored with their
    original content and their original mode.

    The helper is internal to the publication. It returns the problems of the
    restoration instead of raising them: every operation that failed is
    reported, and a caller that reports a successful rollback while the working
    directory still differs from the original state is worse than a failure.
    """
    problems: list[str] = []

    for temporary, _ in staged:
        try:
            temporary.unlink(missing_ok=True)
        except OSError as error:
            problems.append(f"{temporary.name}: {error}")

    for path in created:
        try:
            path.unlink(missing_ok=True)
        except OSError as error:
            problems.append(f"{path.name}: {error}")

    for path, (content, mode) in originals.items():
        try:
            handle, name = tempfile.mkstemp(dir=WORKFLOWS_DIR, suffix=".restore.tmp")
        except OSError as error:
            problems.append(f"{path.name}: {error}")
            continue
        temporary = Path(name)
        try:
            stream = os.fdopen(handle, "wb")
        except BaseException as error:
            # The stream takes the ownership of the descriptor only when it is
            # created: a failure of the creation leaves the descriptor open, and
            # the caller has to close it.
            problems.append(f"{path.name}: {error}")
            try:
                os.close(handle)
            except OSError as cleanup:
                problems.append(f"{temporary.name}: {cleanup}")
            try:
                os.unlink(temporary)
            except OSError as cleanup:
                problems.append(f"{temporary.name}: {cleanup}")
            if isinstance(error, (KeyboardInterrupt, SystemExit)):
                raise
            continue
        try:
            with stream:
                stream.write(content)
            os.chmod(temporary, mode)
            os.replace(temporary, path)
        except OSError as error:
            problems.append(f"{path.name}: {error}")
            try:
                os.unlink(temporary)
            except OSError as cleanup:
                problems.append(f"{temporary.name}: {cleanup}")

    return problems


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
