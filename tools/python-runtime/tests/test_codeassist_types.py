"""Tests for codeassist_types, each run the way the plugin runs it."""
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


def check(files):
    path = os.pathsep.join(os.path.abspath(p) for p in os.environ.get("PYTHONPATH", "").split(os.pathsep))
    with tempfile.TemporaryDirectory() as folder, tempfile.TemporaryDirectory() as cache:
        folder = os.path.realpath(folder)
        for name, text in files.items():
            target = Path(folder, name)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text)
        result = subprocess.run([sys.executable, "-P", "-m", "codeassist_types", cache], cwd=folder, text=True,
                                capture_output=True, env=os.environ | {"PYTHONPATH": path})
        lines = [line.replace(folder + os.sep, "").split("\t") for line in result.stdout.splitlines()]
        return result.returncode, lines, result.stderr


class TypesTests(unittest.TestCase):
    def test_a_wrong_argument(self):
        status, lines, _ = check({"a.py": "def f(x: int) -> str:\n    return str(x)\n\nf('a')\n"})
        self.assertEqual(status, 1)
        self.assertEqual(lines[0][:5], ["error", "a.py", "4", "3", "arg-type"])

    def test_unannotated_code_is_checked(self):
        self.assertEqual(check({"a.py": "def f():\n    return 1 + 'a'\n"})[1][0][4], "operator")

    def test_agreeing_types_and_an_unknown_package(self):
        self.assertEqual(check({"a.py": "import nowhere\nx: int = 1\nnowhere.go(x)\n"}), (0, [], ""))

    def test_two_files_of_one_name(self):
        files = {"one/main.py": "x: int = 'a'\n", "two/main.py": "y: int = 'b'\n"}
        self.assertEqual(sorted(line[1] for line in check(files)[1]), ["one/main.py", "two/main.py"])

    def test_the_reason_mypy_cannot_run(self):
        status, _, reason = check({"types.py": "", "a.py": "x = 1\n"})
        self.assertEqual(status, 2)
        self.assertIn("shadows library module", reason)

    def test_the_project_settings_are_kept(self):
        files = {"pyproject.toml": "[tool.mypy]\nfiles = ['a.py']\n", "a.py": "x: int = 1\n", "b.py": "x: int = 'a'\n"}
        self.assertEqual(check(files)[:2], (0, []))

    def test_a_syntax_error_is_a_problem(self):
        status, lines, _ = check({"a.py": "def f(:\n"})
        self.assertEqual((status, lines[0][:3]), (1, ["error", "a.py", "1"]))


if __name__ == "__main__":
    unittest.main()
