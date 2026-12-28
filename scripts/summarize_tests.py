#!/usr/bin/env python3
"""Prints how the last test run went: summarize_tests.py TITLE SUITE...   (suites: build/test-results/SUITE)

Fails if a suite left no results or has failing tests. Also writes to the job summary on GitHub."""
import os
import pathlib
import sys
import xml.etree.ElementTree as ElementTree

title, suites = sys.argv[1], sys.argv[2:]
root = pathlib.Path(__file__).resolve().parent.parent / "build" / "test-results"
lines, red = [f"## {title}", ""], False
for suite in suites:
    total = skipped = 0
    failing = []
    for file in sorted((root / suite).glob("*.xml")):
        for case in ElementTree.parse(file).getroot().iter("testcase"):
            total += 1
            skipped += case.find("skipped") is not None
            fault = next((f for f in (case.find("failure"), case.find("error")) if f is not None), None)
            if fault is not None:
                reason = " ".join((fault.get("message") or fault.text or "").split())[:200]
                failing.append(f"- {case.get('classname')} > {case.get('name')}: {reason}")
    lines.append(f"**{suite}: {total} tests, {len(failing)} failed, {skipped} skipped**")
    if not total:
        lines.append("No tests ran. Look for a compile error above.")
    lines += failing + [""]
    red = red or not total or bool(failing)
text = "\n".join(lines)
print(text)
if os.environ.get("GITHUB_STEP_SUMMARY"):
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        summary.write(text + "\n")
sys.exit(red)
