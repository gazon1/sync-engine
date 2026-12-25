#!/usr/bin/env python3
"""Add or update a pinned third-party action in .github/pkl/actions.lock.yml.

Usage:
    python3 scripts/update-actions-lock.py actions/checkout@v7
    python3 scripts/update-actions-lock.py --list
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
LOCK_FILE = REPO_ROOT / ".github" / "pkl" / "actions.lock.yml"

ENTRY_PATTERN = re.compile(
    r"^(?P<indent>\s*)- uses: (?P<base>\S+)@(?P<sha>[0-9a-f]{40}) # (?P<version>\S+)\s*$",
)
SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")


class LockError(RuntimeError):
    pass


def entries(text: str) -> list[tuple[str, str, str, str]]:
    found = []
    for line in text.splitlines():
        match = ENTRY_PATTERN.match(line)
        if match is not None:
            found.append(
                (
                    match.group("indent"),
                    match.group("base"),
                    match.group("sha"),
                    match.group("version"),
                ),
            )
    return found


def resolve(base: str, version: str) -> str:
    parts = base.split("/")
    if len(parts) < 2:
        raise LockError(f"'{base}' is not an owner/repository pair.")
    owner, repository = parts[0], parts[1]
    tags = [version] if len(parts) == 2 else [f"{parts[2]}@{version}", version]
    url = f"https://github.com/{owner}/{repository}.git"
    result = subprocess.run(["git", "ls-remote", "--tags", url], capture_output=True, text=True, check=False)
    if result.returncode != 0:
        raise LockError(f"Could not read the tags of {base}: {result.stderr.strip()}")

    commits: dict[str, str] = {}
    for line in result.stdout.splitlines():
        sha, _, ref = line.partition("\t")
        if ref:
            commits[ref] = sha

    for candidate in tags:
        sha = commits.get(f"refs/tags/{candidate}^{{}}") or commits.get(f"refs/tags/{candidate}")
        if sha is None:
            continue
        if not SHA_PATTERN.match(sha):
            raise LockError(f"The tag '{candidate}' of {base} does not resolve to a commit SHA.")
        return sha
    raise LockError(f"'{base}' has no tag '{' or '.join(tags)}'.")


def write_entry(text: str, base: str, sha: str, version: str) -> str:
    if not SHA_PATTERN.match(sha):
        raise LockError(f"Refusing to write '{sha}' for {base}@{version}: not a full commit SHA.")
    lines = text.splitlines()
    for index, line in enumerate(lines):
        match = ENTRY_PATTERN.match(line)
        if match is not None and match.group("base") == base:
            lines[index] = f"{match.group('indent')}- uses: {base}@{sha} # {version}"
            return "\n".join(lines) + "\n"

    indent = "      "
    if entries(text):
        indent = entries(text)[0][0]
    new_line = f"{indent}- uses: {base}@{sha} # {version}"
    insert_at = None
    for index, line in enumerate(lines):
        match = ENTRY_PATTERN.match(line)
        if match is not None and match.group("base") > base:
            insert_at = index
            break
    if insert_at is None:
        for index in range(len(lines) - 1, -1, -1):
            if ENTRY_PATTERN.match(lines[index]) is not None:
                insert_at = index + 1
                break
    if insert_at is None:
        insert_at = len(lines)
    lines.insert(insert_at, new_line)
    return "\n".join(lines) + "\n"


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("action", nargs="?", help="owner/repository[/path]@version")
    parser.add_argument("--list", action="store_true", help="list locked actions and exit")
    args = parser.parse_args(argv)

    if not LOCK_FILE.is_file():
        print(f"error: {LOCK_FILE} does not exist.", file=sys.stderr)
        return 1
    text = LOCK_FILE.read_text(encoding="utf-8")

    if args.list or not args.action:
        for _, base, sha, version in entries(text):
            print(f"{base}@{version} {sha}")
        return 0

    if "@" not in args.action:
        print("error: the action must carry a version, as owner/repository@version.", file=sys.stderr)
        return 1
    base, _, version = args.action.partition("@")

    try:
        sha = resolve(base, version)
        updated = write_entry(text, base, sha, version)
    except LockError as error:
        print(f"error: {error}", file=sys.stderr)
        return 1

    LOCK_FILE.write_text(updated, encoding="utf-8")
    print(f"{base}@{version} -> {sha}")
    print("Run 'just workflows' to regenerate the workflows that use it.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
