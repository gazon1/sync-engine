#!/usr/bin/env python3
"""Verify every third-party action in the generated workflows is a locked commit.

Each `uses:` reference must name a full 40-character commit SHA that matches
the entry for the same action base in `.github/pkl/actions.lock.yml`. Local
actions (`./...`) and container images (`docker://...`) are exempt.
"""

from __future__ import annotations

import importlib.util
import json
import re
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
WORKFLOWS_DIR = REPO_ROOT / ".github" / "workflows"
ACTIONS_DIR = REPO_ROOT / ".github" / "actions"
LOCK_FILE = REPO_ROOT / ".github" / "pkl" / "actions.lock.yml"
PKL_PROJECT_DIR = REPO_ROOT / ".github"
DOCUMENTS_MODULE = PKL_PROJECT_DIR / "pkl" / "lib" / "WorkflowDocuments.pkl"
GENERATOR = REPO_ROOT / "scripts" / "pkl-workflows.py"

SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")
LOCK_ENTRY_PATTERN = re.compile(
    r"^\s*- uses: (?P<base>\S+)@(?P<sha>[0-9a-f]{40}) # (?P<version>\S+)\s*$",
)
MARKER = "__action_reference_file__"


class PinError(RuntimeError):
    pass


def load_generator():
    spec = importlib.util.spec_from_file_location("pkl_workflows", GENERATOR)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def yaml_files() -> list[Path]:
    files = sorted(WORKFLOWS_DIR.glob("*.yml"))
    if ACTIONS_DIR.is_dir():
        files.extend(sorted(ACTIONS_DIR.glob("*/action.yml")))
    return files


def stream(files: list[Path]) -> str:
    parts: list[str] = []
    for path in files:
        relative = path.relative_to(REPO_ROOT)
        parts.append(f"---\n{MARKER}: {relative}\n---\n")
        parts.append(path.read_text(encoding="utf-8"))
        parts.append("\n")
    return "".join(parts)


def documents(binary: str, files: list[Path]) -> list[tuple[str, dict]]:
    result = subprocess.run(
        [binary, "eval", "--project-dir", str(PKL_PROJECT_DIR), "-f", "json", str(DOCUMENTS_MODULE)],
        cwd=REPO_ROOT,
        input=stream(files),
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        raise PinError(
            "the Pkl evaluation of the workflows failed.\n" + (result.stdout or "") + (result.stderr or ""),
        )
    try:
        parsed = json.loads(result.stdout or "[]")
    except json.JSONDecodeError as error:
        raise PinError(f"the Pkl evaluation did not render JSON: {error}") from error

    loaded: list[tuple[str, dict]] = []
    current = "<unknown>"
    for document in parsed:
        if not isinstance(document, dict):
            continue
        if MARKER in document:
            current = str(document[MARKER])
            continue
        loaded.append((current, document))
    return loaded


def references(document: dict) -> list[str]:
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


def locked_bases() -> dict[str, str]:
    if not LOCK_FILE.is_file():
        raise PinError(f"{LOCK_FILE} does not exist.")
    locked: dict[str, str] = {}
    for line in LOCK_FILE.read_text(encoding="utf-8").splitlines():
        match = LOCK_ENTRY_PATTERN.match(line)
        if match is not None:
            locked[match.group("base")] = match.group("sha")
    return locked


def main() -> int:
    files = yaml_files()
    if not files:
        print("error: there are no workflow files to check.", file=sys.stderr)
        return 1

    try:
        generator = load_generator()
        binary, version = generator.pkl_binary()
        expected = generator.pinned_pkl_version()
        if version != expected:
            raise PinError(
                f"The Pkl CLI is {version}, but mise.toml pins {expected}. "
                "Install the pinned version with 'mise install'.",
            )
        locked = locked_bases()
        loaded = documents(binary, files)
    except PinError as error:
        print(f"error: {error}", file=sys.stderr)
        return 1

    failures: list[str] = []
    checked = 0
    for name, document in loaded:
        for value in references(document):
            if value.startswith("./") or value.startswith("docker://"):
                continue
            checked += 1
            base, _, reference = value.partition("@")
            if not reference or not SHA_PATTERN.match(reference):
                failures.append(f"{name}: '{value}' is not pinned to a commit")
                continue
            if base not in locked:
                failures.append(f"{name}: '{base}' is not in the lock file (.github/pkl/actions.lock.yml)")
                continue
            if locked[base] != reference:
                failures.append(
                    f"{name}: '{base}' is pinned to {reference}, but the lock file says {locked[base]}",
                )

    if failures:
        print("Unpinned third-party actions:", file=sys.stderr)
        for failure in failures:
            print(f"  - {failure}", file=sys.stderr)
        print(
            "Pin the action with 'python3 scripts/update-actions-lock.py <owner>/<repository>@<version>' "
            "and regenerate with 'make workflows'.",
            file=sys.stderr,
        )
        return 1

    print(f"OK - {checked} third-party action reference(s), all pinned to a locked commit")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
