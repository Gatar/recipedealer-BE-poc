#!/usr/bin/env python3
"""Short summary of a JUnit XML report directory (Maven surefire, Gradle): totals, failed tests with the first lines
of their message, and where the full output is. Used by scripts/test.sh; the same file lives in both repos.

Usage: test_summary.py <report dir> <full log> <exit status>
"""
import glob
import os
import sys
import xml.etree.ElementTree as ET

MAX_FAILURES = 15
MESSAGE_LINES = 6


def main():
    report_dir, log, status = sys.argv[1], sys.argv[2], int(sys.argv[3])
    files = sorted(glob.glob(os.path.join(report_dir, "TEST-*.xml")))
    tests = failures = errors = skipped = 0
    seconds = 0.0
    failed = []
    for path in files:
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError:
            continue
        suites = [root] if root.tag == "testsuite" else root.findall("testsuite")
        for suite in suites:
            tests += int(suite.get("tests", 0))
            failures += int(suite.get("failures", 0))
            errors += int(suite.get("errors", 0))
            skipped += int(suite.get("skipped", 0))
            seconds += float(suite.get("time", 0) or 0)
            for case in suite.findall("testcase"):
                problem = case.find("failure")
                if problem is None:
                    problem = case.find("error")
                if problem is not None:
                    text = (problem.get("message") or problem.text or "").strip().splitlines()
                    failed.append((f"{case.get('classname', '?')}#{case.get('name', '?')}", text[:MESSAGE_LINES]))

    if not files:
        print(f"NO TEST REPORTS (exit {status}): the build failed before the tests ran or the filter matched nothing.")
        print_log_tail(log)
    else:
        verdict = "PASSED" if status == 0 and not failed else "FAILED"
        print(f"{verdict}: {tests} tests, {failures} failures, {errors} errors, {skipped} skipped "
              f"({seconds:.0f} s in tests, {len(files)} classes, exit {status})")
        for name, lines in failed[:MAX_FAILURES]:
            print(f"\n✗ {name}")
            for line in lines:
                print(f"    {line[:300]}")
        if len(failed) > MAX_FAILURES:
            print(f"\n… and {len(failed) - MAX_FAILURES} more failed tests")
        if status != 0 and not failed:
            print("\nThe build failed although no test failed:")
            print_log_tail(log)
    print(f"\nFull output: {os.path.abspath(log)}; reports: {os.path.abspath(report_dir)}")


def print_log_tail(log):
    try:
        with open(log, encoding="utf-8", errors="replace") as f:
            lines = f.read().splitlines()
    except OSError:
        return
    important = [l for l in lines if "ERROR" in l or "FAILURE" in l or "error:" in l or l.startswith("e: ")]
    for line in (important or lines)[-30:]:
        print(f"    {line[:300]}")


if __name__ == "__main__":
    main()
