#!/usr/bin/env python3
"""KARGA-CI: name the Android unit tests that failed, from Gradle's XML reports.

`gradle -q test` prints only the count ("1804 tests completed, 1 failed, 1 skipped"); the name and the
message of each failure are in the reports under
karga-client-android/app/build/test-results/<task>/TEST-*.xml. This prints them, with the time each one
took (a failure that took a whole timeout is a test waiting for something that never came), and once
more as `::error` annotations, so the run's summary on GitHub lists them under the job.

  python3 scripts/android-test-failures.py [RESULTS_DIR]
Default: every task's reports under karga-client-android/app/build/test-results/. An explicit path is
one task's folder or their parent. Exit status 1 when a test failed, else 0. Read-only.

A report is read as tags with the standard library's HTML tokenizer, not as XML: there is no DTD and no
entity to expand. What it finds is checked against the suite header's own `failures` and `errors`
counts, so a report that cannot be read is said so, never taken for clean.
"""

import os
import pathlib
import sys
from html.parser import HTMLParser

DEFAULT_RESULTS = os.path.join(
    os.path.dirname(os.path.abspath(__file__)),
    "..",
    "karga-client-android",
    "app",
    "build",
    "test-results",
)
# The most of one message that is shown: the first line of a stack trace is enough to know the test.
LINE = 300


def number(text):
    """A count or a duration from an attribute; 0 when it is not a number."""
    try:
        return float(text or 0)
    except ValueError:
        return 0.0


class Report(HTMLParser):
    """One TEST-*.xml: the failed test cases, and what the header says the total should be."""

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.expected = 0
        self.failed = []
        self.case = None
        self.problem = None
        self.text = []

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if tag == "testsuite":
            self.expected = int(number(a.get("failures")) + number(a.get("errors")))
        elif tag == "testcase":
            self.case = a
            self.problem = None
            self.text = []
        elif tag in ("failure", "error") and self.case is not None and self.problem is None:
            self.problem = a

    def handle_startendtag(self, tag, attrs):
        # `<testcase … />`: a test that passed.
        if tag == "testcase":
            self.case = None

    def handle_data(self, data):
        if self.problem is not None:
            self.text.append(data)

    def handle_endtag(self, tag):
        case, problem = self.case, self.problem
        if tag == "testcase" and case is not None:
            if problem is not None:
                self.failed.append(self._failure(case, problem, "".join(self.text)))
            self.case = None
            self.problem = None

    @staticmethod
    def _failure(case, problem, text):
        kind = problem.get("type") or ""
        message = (problem.get("message") or "").strip()
        if not message:
            lines = [line for line in text.splitlines() if line.strip()]
            message = lines[0].strip() if lines else ""
        if not kind or message.startswith(kind):
            line = message or kind
        else:
            line = f"{kind}: {message}"
        return (
            f"{case.get('classname')}.{case.get('name')}",
            line[:LINE],
            number(case.get("time")),
        )


def reports(where):
    """TEST-*.xml under `where`: the folder itself, or each task's folder below it."""
    where = pathlib.Path(where)
    own = sorted(where.glob("TEST-*.xml"))
    return own or sorted(where.glob("*/TEST-*.xml"))


def read(path):
    """(failed cases, unreadable reason): what one report says."""
    try:
        report = Report()
        with open(path, encoding="utf-8", errors="replace") as source:
            report.feed(source.read())
        return report, None
    except OSError as error:
        return None, str(error)


def annotation(text):
    """A workflow command's message: `%`, CR and LF are encoded, so it stays one annotation."""
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def main(argv):
    where = argv[1] if len(argv) > 1 else DEFAULT_RESULTS
    files = reports(where)
    if not files:
        print(f"No test reports under {os.path.normpath(where)}.")
        return 0
    failed = []
    unreadable = 0
    for path in files:
        report, reason = read(path)
        if report is None:
            print(f"{path}: unreadable ({reason})", file=sys.stderr)
            unreadable += 1
            continue
        if len(report.failed) != report.expected:
            print(
                f"{path}: the header counts {report.expected} failed test(s), {len(report.failed)} could be "
                "read; open the report itself.",
                file=sys.stderr,
            )
            unreadable += 1
        failed.extend((name, line, seconds, path.parent.name) for name, line, seconds in report.failed)
    if not failed and not unreadable:
        print(f"No failed test in {len(files)} report(s) under {os.path.normpath(where)}.")
        return 0
    print(f"{len(failed)} test(s) failed:")
    for name, line, seconds, task in failed:
        print(f"  {name} ({seconds:g} s, {task})")
        print(f"      {line}")
        print(f"::error title=Android unit test failed::{annotation(name)}: {annotation(line)}")
    return 1 if failed or unreadable else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
