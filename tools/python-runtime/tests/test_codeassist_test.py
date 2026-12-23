import json
import os
import subprocess
import sys
import tempfile
import textwrap
import unittest

SITE = os.path.join(os.path.dirname(__file__), "..", "site")
MARK = "\x01py-test\x02"


def run(files, runner, *targets):
    with tempfile.TemporaryDirectory() as root:
        for name, text in files.items():
            path = os.path.join(root, name)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w") as f:
                f.write(textwrap.dedent(text))
        done = subprocess.run([sys.executable, "-m", "codeassist_test", runner, *targets], cwd=root, text=True,
                              capture_output=True, env={**os.environ, "PYTHONPATH": os.path.abspath(SITE)})
    events = [json.loads(line.partition(MARK)[2]) for line in done.stdout.splitlines() if MARK in line]
    return done.returncode, events, done


def outcomes(events):
    skip = ("started", "queued", "finished")
    return [(e["event"], e["suite"], e["test"]) for e in events if e["event"] not in skip]


UNIT = """
    import unittest

    class A(unittest.TestCase):
        def test_ok(self): print("no newline", end="")
        def test_bad(self): self.assertEqual(1, 2)
        @unittest.skip("later")
        def test_skip(self): pass
        def test_sub(self):
            for i in range(2):
                with self.subTest(i=i): self.assertEqual(i, 0)

    class B(unittest.TestCase):
        @classmethod
        def setUpClass(cls): raise RuntimeError("setup")
        def test_never(self): pass
"""


class UnittestRunner(unittest.TestCase):
    def test_reports_every_outcome(self):
        code, events, _ = run({"tests/test_a.py": UNIT}, "unittest", "tests.test_a")
        self.assertEqual(code, 1)
        self.assertEqual(sorted(outcomes(events)), sorted([
            ("passed", "tests.test_a", "A.test_ok"), ("failed", "tests.test_a", "A.test_bad"),
            ("skipped", "tests.test_a", "A.test_skip"), ("failed", "tests.test_a", "A.test_sub"),
            ("suite_failed", "tests.test_a", "")]))
        bad = next(e for e in events if e["test"] == "A.test_bad" and e["event"] == "failed")
        self.assertTrue(bad["message"].startswith("AssertionError: 1 != 2\n"), bad)
        self.assertIn("i=1", next(e for e in events if e["test"] == "A.test_sub" and e["event"] == "failed")["message"])

    def test_runs_only_the_target(self):
        code, events, _ = run({"tests/test_a.py": UNIT}, "unittest", "tests.test_a#A.test_ok")
        self.assertEqual((code, outcomes(events)), (0, [("passed", "tests.test_a", "A.test_ok")]))

    def test_a_file_that_does_not_import(self):
        code, events, _ = run({"test_x.py": "import nope_nope"}, "unittest", "test_x")
        self.assertEqual((code, outcomes(events)), (1, [("suite_failed", "test_x", "")]))

    def test_no_tests(self):
        code, events, _ = run({"test_x.py": "x = 1"}, "unittest", "test_x")
        self.assertEqual((code, events[-1]["message"]), (0, "no tests"))


PYTEST = """
    import pytest

    @pytest.mark.parametrize("v", ["a.b", "c::d"])
    def test_p(v): print("captured")

    class TestC:
        def test_bad(self): assert 1 == 2
        @pytest.mark.skip(reason="later")
        def test_skip(self): pass

    @pytest.fixture
    def broken(): raise RuntimeError("fixture")
    def test_setup(broken): pass
"""

try:
    import pytest  # noqa: F401
    HAS_PYTEST = True
except ImportError:
    HAS_PYTEST = False


@unittest.skipUnless(HAS_PYTEST, "needs pytest")
class PytestRunner(unittest.TestCase):
    def test_reports_every_outcome(self):
        code, events, done = run({"tests/test_a.py": PYTEST}, "pytest", "tests.test_a")
        self.assertEqual(code, 1, done)
        self.assertEqual(outcomes(events), [
            ("passed", "tests.test_a", "test_p[a.b]"), ("passed", "tests.test_a", "test_p[c::d]"),
            ("failed", "tests.test_a", "TestC.test_bad"), ("skipped", "tests.test_a", "TestC.test_skip"),
            ("failed", "tests.test_a", "test_setup")])
        self.assertEqual([e["event"] for e in events].count("queued"), 5)
        heads = {e["test"]: e["message"].partition("\n")[0] for e in events if e["event"] == "failed"}
        self.assertEqual(heads["TestC.test_bad"], "assert 1 == 2")
        self.assertEqual(heads["test_setup"], "RuntimeError: fixture")

    def test_reruns_by_reported_name(self):
        for name in ("test_p[a.b]", "test_p[c::d]"):
            code, events, done = run({"tests/test_a.py": PYTEST}, "pytest", f"tests.test_a#{name}")
            self.assertEqual((code, outcomes(events)), (0, [("passed", "tests.test_a", name)]), done)

    def test_a_file_that_does_not_import(self):
        code, events, _ = run({"test_x.py": "import nope_nope"}, "pytest", "test_x")
        self.assertEqual((code, outcomes(events)), (1, [("suite_failed", "test_x", "")]))


if __name__ == "__main__":
    unittest.main()
