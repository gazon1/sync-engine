#!/usr/bin/env python3
"""Verify JUnit XML test reports and print a concise summary.

Fails when no report exists, when any test failed or errored, or when fewer
than the required number of tests actually executed. A missing or empty test
run can therefore never count as a successful lane.
"""

from __future__ import annotations

import argparse
import os
import pathlib
import sys
import xml.etree.ElementTree as ET

GENERATED_HEADER = "### Test results"


def report_files(paths: list[str]) -> list[pathlib.Path]:
    files: list[pathlib.Path] = []
    for raw in paths:
        path = pathlib.Path(raw)
        if path.is_file():
            files.append(path)
        elif path.is_dir():
            files.extend(sorted(path.glob("TEST-*.xml")))
        else:
            print(f"error: test report path does not exist: {path}", file=sys.stderr)
    return files


def parse_suites(files: list[pathlib.Path]) -> tuple[list[dict], list[str]]:
    suites: list[dict] = []
    failures: list[str] = []
    for path in files:
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError as error:
            raise SystemExit(f"error: {path} is not valid JUnit XML: {error}") from error
        elements = root.findall("testsuite") if root.tag == "testsuites" else [root]
        for suite in elements:
            tests = int(suite.attrib.get("tests", "0"))
            failures_count = int(suite.attrib.get("failures", "0"))
            errors = int(suite.attrib.get("errors", "0"))
            skipped = int(suite.attrib.get("skipped", "0"))
            passed = max(tests - failures_count - errors - skipped, 0)
            suites.append(
                {
                    "name": suite.attrib.get("name", path.stem),
                    "tests": tests,
                    "passed": passed,
                    "skipped": skipped,
                    "failures": failures_count,
                    "errors": errors,
                },
            )
            for case in suite.findall("testcase"):
                if case.find("failure") is not None or case.find("error") is not None:
                    failures.append(f"{suite.attrib.get('name', path.stem)} :: {case.attrib.get('name', '<unknown>')}")
    return suites, failures


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("paths", nargs="+", help="JUnit XML files or directories containing TEST-*.xml files.")
    parser.add_argument("--label", default="tests", help="Human-readable label for the summary.")
    parser.add_argument("--min-tests", type=int, default=1, help="Minimum number of executed tests required.")
    parser.add_argument("--summary", action="store_true", help="Write markdown to GITHUB_STEP_SUMMARY when available.")
    args = parser.parse_args(argv)

    files = report_files(args.paths)
    if not files:
        print(f"error: no JUnit XML reports found for {args.label}", file=sys.stderr)
        return 1

    suites, failures = parse_suites(files)
    total_tests = sum(suite["tests"] for suite in suites)
    total_passed = sum(suite["passed"] for suite in suites)
    total_skipped = sum(suite["skipped"] for suite in suites)
    total_failures = sum(suite["failures"] for suite in suites)
    total_errors = sum(suite["errors"] for suite in suites)
    executed = total_tests - total_skipped

    lines = [
        f"{GENERATED_HEADER}: {args.label}",
        "",
        "| Suites | Tests | Passed | Skipped | Failures | Errors | Executed |",
        "| ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
        f"| {len(suites)} | {total_tests} | {total_passed} | {total_skipped} | {total_failures} | {total_errors} | {executed} |",
    ]
    if failures:
        lines.extend(["", "Failed tests:"])
        lines.extend(f"- `{failure}`" for failure in failures[:50])
        if len(failures) > 50:
            lines.append(f"- ... and {len(failures) - 50} more")
    markdown = "\n".join(lines) + "\n"
    print(markdown, end="")

    if args.summary:
        summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
        if summary_path:
            with open(summary_path, "a", encoding="utf-8") as summary:
                summary.write(markdown)

    if total_failures or total_errors:
        print(
            f"error: {total_failures} failure(s) and {total_errors} error(s) in {args.label}",
            file=sys.stderr,
        )
        return 1
    if executed < args.min_tests:
        print(
            f"error: {args.label} executed {executed} test(s), expected at least {args.min_tests}",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
