"""Prints a summary of JUnit XML results, with GitHub annotations for failures.

Usage: python3 scripts/junit_summary.py <directory> [<directory> ...]
"""

from __future__ import annotations

import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def main(directories: list[str]) -> int:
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
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:] or ["."]))
