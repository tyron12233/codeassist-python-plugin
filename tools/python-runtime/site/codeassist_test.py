"""Runs a project's tests and reports each one as it happens.

    python -m codeassist_test unittest|pytest <suite>[#<test>]...

Run from the module folder. A suite is a test file's dotted path (tests.test_api); a test is a function, a
Class, or Class.method inside it, the form the events use too. Events go to standard output between the run's own
output, one per line: MARK followed by a JSON object with "event" and, per event, "suite", "test", "millis" and
"message". The exit status is 0 when nothing failed.
"""
import importlib
import json
import os
import sys
import time
import traceback
import unittest

MARK = "\x01py-test\x02"


class Reporter:
    def __init__(self):
        # A copy of the real standard output: pytest replaces descriptor 1 while it captures.
        self._out = os.fdopen(os.dup(1), "w", encoding="utf-8", errors="backslashreplace")
        self.ran = 0
        self.failed = 0

    def emit(self, event, suite="", test="", millis=0, message=""):
        if event in ("passed", "failed"):
            self.ran += 1
        if event in ("failed", "suite_failed"):
            self.failed += 1
        sys.stdout.flush()
        data = {"event": event, "suite": suite, "test": test, "millis": millis, "message": message}
        self._out.write(MARK + json.dumps(data) + "\n")
        self._out.flush()


def _headline(summary, details):
    """[details] under the line that says what went wrong, which is all a collapsed test shows."""
    return f"{summary.strip()}\n\n{details}" if summary.strip() else details


class _Result(unittest.TestResult):
    def __init__(self, reporter, suite):
        super().__init__()
        self.reporter = reporter
        self.suite = suite
        self._reset()

    def _reset(self):
        self.outcome = "passed"
        self.messages = []
        self.started = time.monotonic()

    def _name(self, test):
        return test.id().removeprefix(type(test).__module__ + ".")

    def startTest(self, test):
        super().startTest(test)
        self._reset()
        self.reporter.emit("started", self.suite, self._name(test))

    def stopTest(self, test):
        super().stopTest(test)
        millis = int((time.monotonic() - self.started) * 1000)
        self.reporter.emit(self.outcome, self.suite, self._name(test), millis, "\n".join(self.messages))

    def _describe(self, err, test):
        return _headline(traceback.format_exception_only(err[0], err[1])[-1], self._exc_info_to_string(err, test))

    def _fail(self, test, err):
        text = self._describe(err, test)
        if not isinstance(test, unittest.TestCase):
            # setUpClass or setUpModule: no test of its own to attach the failure to.
            self.reporter.emit("suite_failed", self.suite, message=text)
            return
        self.outcome = "failed"
        self.messages.append(text)

    def addError(self, test, err):
        super().addError(test, err)
        self._fail(test, err)

    def addFailure(self, test, err):
        super().addFailure(test, err)
        self._fail(test, err)

    def addSubTest(self, test, subtest, err):
        super().addSubTest(test, subtest, err)
        if err is not None:
            self.outcome = "failed"
            self.messages.append(f"{subtest._subDescription()}\n{self._describe(err, test)}")

    def addSkip(self, test, reason):
        super().addSkip(test, reason)
        if isinstance(test, unittest.TestCase):
            if self.outcome == "passed":
                self.outcome = "skipped"
                self.messages = [reason]

    def addUnexpectedSuccess(self, test):
        super().addUnexpectedSuccess(test)
        self.outcome = "failed"
        self.messages.append("The test passed but is marked expectedFailure")


def run_unittest(targets, reporter):
    loader = unittest.defaultTestLoader
    for suite, names in targets.items():
        try:
            module = importlib.import_module(suite)
            tests = loader.loadTestsFromNames(names, module) if names else loader.loadTestsFromModule(module)
        except unittest.SkipTest as skip:
            print(f"{suite} skipped: {skip}")
            continue
        except Exception:
            reporter.emit("suite_failed", suite, message=traceback.format_exc())
            continue
        tests.run(_Result(reporter, suite))


class _PytestPlugin:
    def __init__(self, reporter):
        self.reporter = reporter
        self.outcomes = {}

    @staticmethod
    def split(nodeid):
        path, _, test = nodeid.partition("::")
        # The brackets of a parametrized test may hold "::" of their own.
        name, bracket, params = test.partition("[")
        return path.removesuffix(".py").replace("/", "."), name.replace("::", ".") + bracket + params

    def pytest_collection_finish(self, session):
        for item in session.items:
            self.reporter.emit("queued", *self.split(item.nodeid))

    def pytest_collectreport(self, report):
        if report.failed:
            self.reporter.emit("suite_failed", self.split(report.nodeid)[0], message=report.longreprtext)

    def pytest_runtest_logstart(self, nodeid, location):
        self.outcomes[nodeid] = ["passed", 0.0, []]
        self.reporter.emit("started", *self.split(nodeid))

    def pytest_runtest_logreport(self, report):
        outcome = self.outcomes[report.nodeid]
        outcome[1] += report.duration
        if report.failed:
            outcome[0] = "failed"
            crash = getattr(report.longrepr, "reprcrash", None)
            outcome[2].append(_headline(crash.message.partition("\n")[0] if crash else "", report.longreprtext))
        elif report.skipped and outcome[0] == "passed":
            outcome[0] = "skipped"
            reason = report.longrepr[2] if isinstance(report.longrepr, tuple) else getattr(report, "wasxfail", "")
            outcome[2].append(reason)

    def pytest_runtest_logfinish(self, nodeid, location):
        result, seconds, messages = self.outcomes.pop(nodeid)
        self.reporter.emit(result, *self.split(nodeid), int(seconds * 1000), "\n".join(messages))


def run_pytest(targets, reporter):
    import pytest

    ids = []
    for suite, names in targets.items():
        path = suite.replace(".", "/") + ".py"
        for name in names:
            head, bracket, params = name.partition("[")
            ids.append(path + "::" + head.replace(".", "::") + bracket + params)
        if not names:
            ids.append(path)
    status = pytest.main(["--rootdir", os.getcwd(), "-p", "no:cacheprovider", *ids], plugins=[_PytestPlugin(reporter)])
    # Bad configuration or an unknown test id: nothing above reported it. 5 is "no tests collected".
    if status not in (0, 1, 5) and not reporter.failed:
        reporter.emit("suite_failed", next(iter(targets), ""), message=f"pytest stopped with status {int(status)}")


def main(argv):
    runner, *args = argv
    targets = {}
    for arg in args:
        suite, _, test = arg.partition("#")
        names = targets.setdefault(suite, [])
        if test and names is not None:
            names.append(test)
        elif not test:
            targets[suite] = None
    targets = {suite: names or [] for suite, names in targets.items()}

    reporter = Reporter()
    (run_pytest if runner == "pytest" else run_unittest)(targets, reporter)
    reporter.emit("finished", message="" if reporter.ran or reporter.failed else "no tests")
    return 1 if reporter.failed else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
