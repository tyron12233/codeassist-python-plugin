# Tests for the command-line entry point of pyproject_deps: `read` and `add`, run as the plugin runs them.
import json
import os
import subprocess
import sys
import tempfile
import tomllib
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))


def run(args, stdin=""):
    proc = subprocess.run(
        [sys.executable, "-m", "pyproject_deps", *args],
        input=stdin.encode("utf-8"),
        cwd=HERE,
        capture_output=True,
    )
    return proc.returncode, json.loads(proc.stdout.decode("utf-8"))


class CliTest(unittest.TestCase):

    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="pyproject-cli-")

    def write(self, text):
        path = os.path.join(self.dir, "pyproject.toml")
        with open(path, "wb") as f:
            f.write(text.encode("utf-8"))
        return path

    def read_back(self, path):
        with open(path, "rb") as f:
            return f.read().decode("utf-8")

    def test_read_lists_dependencies(self):
        path = self.write('[project]\nname = "app"\ndependencies = ["tabulate>=0.9", "requests"]\n')
        code, out = run(["read", path])
        self.assertEqual(0, code)
        self.assertEqual({"status": "ok", "dependencies": ["requests", "tabulate>=0.9"]}, out)

    def test_read_reports_absent_when_no_array(self):
        path = self.write('[project]\nname = "app"\n')
        code, out = run(["read", path])
        self.assertEqual(0, code)
        self.assertEqual({"status": "absent"}, out)

    def test_read_refuses_malformed_file(self):
        path = self.write('[project\ndependencies = []\n')
        code, out = run(["read", path])
        self.assertEqual(0, code)
        self.assertEqual("refused", out["status"])

    def test_read_refuses_missing_file(self):
        code, out = run(["read", os.path.join(self.dir, "nope.toml")])
        self.assertEqual(0, code)
        self.assertEqual("refused", out["status"])

    def test_add_writes_and_keeps_everything_else(self):
        original = (
            '# top comment\n'
            '[project]\n'
            'name = "app"  # keep\n'
            'dependencies = [\n'
            '    "tabulate",  # table\n'
            ']\n'
            '\n'
            '[tool.ruff]\n'
            'line-length = 100\n'
        )
        path = self.write(original)
        code, out = run(["add", path], stdin=json.dumps({"requirement": "requests>=2"}))
        self.assertEqual(0, code)
        self.assertEqual("added", out["status"])
        new = self.read_back(path)
        self.assertEqual(
            '# top comment\n[project]\nname = "app"  # keep\ndependencies = [\n    "tabulate",  # table\n    "requests>=2",\n]\n\n[tool.ruff]\nline-length = 100\n',
            new,
        )
        self.assertEqual(["tabulate", "requests>=2"], tomllib.loads(new)["project"]["dependencies"])

    def test_add_existing_requirement_is_unchanged_and_file_untouched(self):
        original = '[project]\ndependencies = ["tabulate"]\n'
        path = self.write(original)
        code, out = run(["add", path], stdin=json.dumps({"requirement": "tabulate"}))
        self.assertEqual(0, code)
        self.assertEqual({"status": "unchanged"}, out)
        self.assertEqual(original, self.read_back(path))

    def test_add_conflicting_spec_is_refused_and_file_untouched(self):
        original = '[project]\ndependencies = ["tabulate>=0.9"]\n'
        path = self.write(original)
        code, out = run(["add", path], stdin=json.dumps({"requirement": "tabulate<0.5"}))
        self.assertEqual(0, code)
        self.assertEqual("refused", out["status"])
        self.assertEqual(original, self.read_back(path))

    def test_add_to_missing_array_is_refused_and_file_untouched(self):
        original = '[project]\nname = "app"\n'
        path = self.write(original)
        code, out = run(["add", path], stdin=json.dumps({"requirement": "requests"}))
        self.assertEqual(0, code)
        self.assertEqual("refused", out["status"])
        self.assertEqual(original, self.read_back(path))

    def test_add_with_bad_stdin_is_refused(self):
        original = '[project]\ndependencies = []\n'
        path = self.write(original)
        code, out = run(["add", path], stdin="not json")
        self.assertEqual(0, code)
        self.assertEqual("refused", out["status"])
        self.assertEqual(original, self.read_back(path))

    def test_plan_returns_new_text_and_writes_nothing(self):
        original = '[project]\ndependencies = ["tabulate"]  # keep\n'
        path = self.write(original)
        code, out = run(["plan"], stdin=json.dumps({"requirement": "requests", "text": original}))
        self.assertEqual(0, code)
        self.assertEqual("planned", out["status"])
        self.assertEqual('[project]\ndependencies = ["tabulate", "requests"]  # keep\n', out["text"])
        self.assertEqual(original, self.read_back(path))

    def test_plan_uses_the_text_it_is_given_not_the_file(self):
        self.write('[project]\ndependencies = []\n')
        buffer_text = '[project]\ndependencies = ["flask"]\n'
        code, out = run(["plan"], stdin=json.dumps({"requirement": "requests", "text": buffer_text}))
        self.assertEqual("planned", out["status"])
        self.assertEqual(["flask", "requests"], sorted(tomllib.loads(out["text"])["project"]["dependencies"]))

    def test_plan_unchanged_for_an_existing_requirement(self):
        text = '[project]\ndependencies = ["tabulate"]\n'
        code, out = run(["plan"], stdin=json.dumps({"requirement": "tabulate", "text": text}))
        self.assertEqual({"status": "unchanged"}, out)

    def test_plan_refused_for_a_missing_array(self):
        code, out = run(["plan"], stdin=json.dumps({"requirement": "requests", "text": '[project]\nname = "x"\n'}))
        self.assertEqual("refused", out["status"])

    def test_plan_keeps_non_ascii_comments_and_escapes_output(self):
        text = '[project]\n# Установка: пакеты\ndependencies = ["tabulate"]\n'
        code, out = run(["plan"], stdin=json.dumps({"requirement": "requests", "text": text}))
        self.assertEqual("planned", out["status"])
        self.assertIn("# Установка: пакеты", out["text"])

    def test_bom_is_refused(self):
        code, out = run(["plan"], stdin=json.dumps({"requirement": "requests", "text": "\ufeff[project]\ndependencies = []\n"}))
        self.assertEqual("refused", out["status"])

    def test_plan_with_bad_stdin_is_refused(self):
        code, out = run(["plan"], stdin="not json")
        self.assertEqual("refused", out["status"])

    def test_bad_usage_exits_one(self):
        code, out = run(["write", "x"])
        self.assertEqual(1, code)
        self.assertEqual("usage", out["status"])


if __name__ == "__main__":
    unittest.main()
