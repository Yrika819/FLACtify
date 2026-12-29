#!/usr/bin/env python3
"""Print every connected androidTest result and annotate the failures in GitHub Actions.

Exits non-zero when no result was recorded, so that an empty run cannot look like a pass.
Test failures themselves are reported by the Gradle step.
"""
import os
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def escape(text: str) -> str:
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def main() -> int:
    rows = []
    for report in sorted(Path(sys.argv[1]).rglob("TEST-*.xml")):
        for case in ET.parse(report).getroot().iter("testcase"):
            problem = case.find("failure")
            if problem is None:
                problem = case.find("error")
            status = "FAIL" if problem is not None else "SKIP" if case.find("skipped") is not None else "PASS"
            name = f"{case.get('classname', '').rsplit('.', 1)[-1]}.{case.get('name')}"
            detail = "" if problem is None else (problem.text or problem.get("message") or "").strip()
            rows.append((status, name, float(case.get("time") or 0), detail))

    counts = {status: sum(row[0] == status for row in rows) for status in ("PASS", "FAIL", "SKIP")}
    headline = ", ".join(f"{status} {count}" for status, count in counts.items())
    print(headline)
    for status, name, seconds, detail in rows:
        print(f"{status} {seconds:8.1f}s {name}")
        if detail:
            print(detail[:4000])
            print(f"::error title={escape(name)}::{escape(detail[:1500])}")

    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as out:
            out.write(f"### {headline}\n\n| Result | Test | Seconds |\n| --- | --- | ---: |\n")
            out.writelines(f"| {status} | `{name}` | {seconds:.1f} |\n" for status, name, seconds, _ in rows)

    if not rows:
        print("::error::No instrumentation test results were found.")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
