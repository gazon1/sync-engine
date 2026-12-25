#!/usr/bin/env python3
"""ktlint-lint.py - the Kotlin formatting gate, run by the standalone ktlint CLI.

Formatting is owned by ktlint; Detekt owns semantic analysis. This script runs
the pinned ktlint CLI over tracked and untracked Kotlin sources (`*.kt` and
`*.kts`), excluding ignored build output and deleted files.

Usage:
    python3 scripts/ktlint-lint.py             # check the tree
    python3 scripts/ktlint-lint.py --format    # format the tree
    python3 scripts/ktlint-lint.py --require   # fail when ktlint is missing
    python3 scripts/ktlint-lint.py path/to/File.kt
"""

from __future__ import annotations

import argparse
import os
import pathlib
import shutil
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
BINARY_ENV = "KTLINT_BIN"


class SourceDiscoveryError(RuntimeError):
    """The Kotlin source list could not be discovered."""


def find_binary() -> str | None:
    explicit = os.environ.get(BINARY_ENV)
    if explicit:
        return explicit if os.access(explicit, os.X_OK) else None
    return shutil.which("ktlint")


def kotlin_files(root: pathlib.Path) -> list[pathlib.Path]:
    process = subprocess.run(
        [
            "git",
            "ls-files",
            "-z",
            "--cached",
            "--others",
            "--exclude-standard",
            "--",
            "*.kt",
            "*.kts",
        ],
        cwd=root,
        capture_output=True,
        text=True,
        check=False,
    )
    if process.returncode != 0:
        detail = (process.stderr or process.stdout or "").strip()
        message = "git could not list the sources - is this a git checkout?"
        if detail:
            message += f"\n{detail}"
        raise SourceDiscoveryError(message)

    files: list[pathlib.Path] = []
    for part in process.stdout.split("\0"):
        if not part:
            continue
        path = root / part
        if path.is_file():
            files.append(path)
    return files


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", default=str(ROOT), help="The tree to lint (default: this checkout).")
    parser.add_argument("--format", action="store_true", help="Rewrite the files instead of reporting.")
    parser.add_argument(
        "--require",
        action="store_true",
        help="Fail when ktlint is not installed, instead of skipping.",
    )
    parser.add_argument("files", nargs="*", help="The files to lint (default: every Kotlin source).")
    args = parser.parse_args(argv)

    root = pathlib.Path(args.root).resolve()

    binary = find_binary()
    if binary is None:
        message = (
            "ktlint is not installed - the formatting check did not run.\n"
            "Install the pinned external tools with: mise install"
        )
        if args.require:
            print(message, file=sys.stderr)
            return 1
        print(message)
        return 0

    if args.files:
        files = [pathlib.Path(path).resolve() for path in args.files]
        files = [path for path in files if path.is_file()]
    else:
        try:
            files = kotlin_files(root)
        except SourceDiscoveryError as error:
            print(f"ktlint-lint: {error}", file=sys.stderr)
            return 1

    if not files:
        print("ktlint-lint: no Kotlin files to check.")
        return 0

    command = [binary, "--reporter", "plain"]
    if args.format:
        command.append("--format")
    command += [str(path) for path in files]

    verb = "formatting" if args.format else "checking"
    print(f"ktlint-lint: {verb} {len(files)} file(s) with {binary}...")
    process = subprocess.run(command, cwd=root, check=False)

    if process.returncode == 0:
        print("ktlint-lint: nothing to report.")
        return 0
    print(
        "ktlint-lint: ktlint reported findings.\n"
        "Fix them with: python3 scripts/ktlint-lint.py --format",
        file=sys.stderr,
    )
    return 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
