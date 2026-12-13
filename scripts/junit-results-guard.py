#!/usr/bin/env python3
"""Reads a green build's JUnit XML and refuses one that is green for the wrong reason (AG-N-75).

A Gradle test task that runs no test, or a suite whose gate stayed shut (a tenancy test @EnabledIf a seam the render
lost), still builds green. scripts/build-sample.sh runs this after its ./gradlew build.

Usage: python3 scripts/junit-results-guard.py --tags <t,t,...> --rules <text> <project dir>
  <project dir>  the rendered project; reads services/*/build/test-results/<suite>/TEST-*.xml
  --tags         what the render is: its tenancy (none, schema or rls) and the layers it carries (messaging, audit,
                 analytics), and the mode when it matters (analytics-service)
  --rules        the expected skips, one row per line: <when>|<kind>|<test class>|<why>
      when        tags joined by '+' (all of them) and ',' (any of the groups): schema+analytics,rls
      kind        all   the class may be skipped whole, its nested classes too (a class-level gate)
                  some  some of its tests may be skipped, never all (a method-level gate)
                  run   the class must report, and skip nothing (the gate must open in this render)
      test class  a regex for the class name after the root package, a nested class after '$':
                  integration\\.tenancy\\.TenantPoolsIntegrationTest
      The row splits at its first two '|' and its last, so the regex may hold '|'; the why may not.
      Blank lines and lines starting with '#' are ignored.

Fails when a suite (test, integrationTest) ran no test, when a class skipped a test that no row of the render allows
(or skipped all of them under 'some'), or when a 'run' class did not report or skipped one. Prints
"tests=<n> skipped=<m>" on success (n counts the skipped ones too, as JUnit does); otherwise one line per failure and
exit 1. Exit 2 on a usage error.
"""
import argparse
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

SUITES = ("test", "integrationTest")


def parse_rules(text, tags):
    rules = []
    for n, raw in enumerate(text.splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        # The class regex may hold '|' itself: the row splits at its first two '|' and its last one.
        parts = line.split("|", 2)
        rest = parts[2].rsplit("|", 1) if len(parts) == 3 else []
        if len(rest) != 2 or parts[1] not in ("all", "some", "run") or not rest[0].strip():
            print(f"rules line {n}: want <when>|all|some|run|<class>|<why>: {line}")
            sys.exit(2)
        when, kind, cls = parts[0].strip(), parts[1], rest[0].strip()
        # a class skipped whole takes its nested classes with it
        nested = r"(\$.*)?" if kind == "all" else ""
        try:
            rx = re.compile(r"(^|\.)(?:" + cls + ")" + nested + "$")
        except re.error as e:
            print(f"rules line {n}: bad class regex ({e}): {line}")
            sys.exit(2)
        if any(all(t in tags for t in group.split("+")) for group in when.split(",")):
            rules.append((kind, rx, cls))
    return rules


def read_results(project):
    """{suite: {classname: [tests, skipped]}} over every service."""
    out = {}
    for f in sorted(glob.glob(os.path.join(project, "services", "*", "build", "test-results", "*", "TEST-*.xml"))):
        suite = os.path.basename(os.path.dirname(f))
        try:
            root = ET.parse(f).getroot()
        except ET.ParseError as e:
            print(f"{f}: not readable JUnit XML ({e})")
            sys.exit(1)
        classes = out.setdefault(suite, {})
        for case in root.iter("testcase"):
            c = classes.setdefault(case.get("classname", root.get("name", "?")), [0, 0])
            c[0] += 1
            if case.find("skipped") is not None:
                c[1] += 1
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--tags", required=True)
    ap.add_argument("--rules", required=True)
    ap.add_argument("project")
    args = ap.parse_args()
    tags = {t for t in args.tags.split(",") if t}
    rules = parse_rules(args.rules, tags)
    results = read_results(args.project)

    failures = []
    for suite in SUITES:
        ran = sum(t - s for t, s in results.get(suite, {}).values())
        if ran == 0:
            failures.append(f"the {suite} suite ran no test")

    every = {}
    for classes in results.values():
        for name, (t, s) in classes.items():
            c = every.setdefault(name, [0, 0])
            c[0] += t
            c[1] += s

    for name, (t, s) in sorted(every.items()):
        rule = next((r for r in rules if r[1].search(name)), None)
        if s == 0:
            continue
        if rule is None:
            failures.append(f"{name} skipped {s} of {t} test(s), and no expectation of this render allows it")
        elif rule[0] == "run":
            failures.append(f"{name} skipped {s} of {t} test(s); it must run here")
        elif rule[0] == "some" and s == t:
            failures.append(f"{name} skipped all {t} test(s); only some may be skipped here")

    for kind, rx, cls in rules:
        if kind == "run" and not any(rx.search(name) for name in every):
            failures.append(f"no test class matching {cls} reported; it must run here")

    if failures:
        for f in failures:
            print(f)
        return 1
    total = sum(t for t, _ in every.values())
    skipped = sum(s for _, s in every.values())
    print(f"tests={total} skipped={skipped}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
