"""Prints a summary of JUnit XML results, with GitHub annotations for failures.

Usage: python3 scripts/junit_summary.py [--min-tests N] <directory> [<directory> ...]

Exits with 1 if a test failed or fewer than N tests ran (a test run that silently ran nothing, for
example because the APK did not install, must not pass).
"""

from __future__ import annotations

import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def main(directories: list[str], min_tests: int = 0) -> int:
    total = failed = skipped = 0
    for directory in directories:
        for report in sorted(Path(directory).rglob("*.xml")):
            try:
                root = ET.parse(report).getroot()
            except ET.ParseError:
                continue
            for case in root.iter("testcase"):
                total += 1
                name = f"{case.get('classname', '?')}.{case.get('name', '?')}"
                if case.find("skipped") is not None:
                    skipped += 1
                for problem in list(case.findall("failure")) + list(case.findall("error")):
                    failed += 1
                    message = (problem.get("message") or problem.text or "").strip()
                    first_lines = " | ".join(message.splitlines()[:6])[:900]
                    print(f"::error title={name}::{first_lines}")
                    print(f"--- {name}\n{(problem.text or message)[:4000]}\n")
    print(f"{total} tests, {failed} failed, {skipped} skipped")
    if total < min_tests:
        print(f"::error title=Tests did not run::Expected at least {min_tests} test(s) but found {total} in {', '.join(directories)}")
        return 1
    return 1 if failed else 0


if __name__ == "__main__":
    args = sys.argv[1:]
    minimum = 0
    if args[:1] == ["--min-tests"]:
        minimum = int(args[1])
        args = args[2:]
    sys.exit(main(args or ["."], minimum))
