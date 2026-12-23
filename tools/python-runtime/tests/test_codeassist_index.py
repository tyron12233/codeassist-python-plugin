import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "sdk-site"))

import codeassist_index as index  # noqa: E402


def write(root, relative, text=""):
    path = os.path.join(root, *relative.split("/"))
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def lines_of(root):
    out = tempfile.NamedTemporaryFile(delete=False, suffix=".txt")
    out.close()
    subprocess.run([sys.executable, "-m", "codeassist_index", root, out.name], check=True,
                   cwd=os.path.join(HERE, "..", "sdk-site"), capture_output=True)
    with open(out.name, encoding="utf-8") as f:
        result = f.read().splitlines()
    os.unlink(out.name)
    return result


class PackagesIndexTest(unittest.TestCase):
    def test_package_names_offered_from_init_and_star_reexports(self):
        with tempfile.TemporaryDirectory() as root:
            write(root, "requests/__init__.py", "from .api import get\nfrom .models import *\n")
            write(root, "requests/api.py", "def get(url):\n    pass\n")
            write(root, "requests/models.py", "class Response:\n    pass\n__all__ = ['Response']\n")
            lines = lines_of(root)
            self.assertIn("get\tfrom:requests", lines)
            self.assertIn("Response\tfrom:requests", lines)

    def test_single_file_module_offered_as_import(self):
        with tempfile.TemporaryDirectory() as root:
            write(root, "six.py", "def u(s):\n    return s\n")
            lines = lines_of(root)
            self.assertIn("six\timport:six", lines)
            self.assertIn("u\tfrom:six", lines)

    def test_private_and_non_identifier_folders_are_skipped(self):
        with tempfile.TemporaryDirectory() as root:
            write(root, "_private/mod.py", "def hidden():\n    pass\n")
            write(root, "foo-1.0/mod.py", "def hyphenated():\n    pass\n")
            write(root, "requests-2.32.3.dist-info/METADATA", "x")
            lines = lines_of(root)
            self.assertFalse(any("hidden" in l or "hyphenated" in l for l in lines))
            self.assertFalse(any("-" in l.split("\t")[1] for l in lines))

    def test_nothing_is_imported(self):
        with tempfile.TemporaryDirectory() as root:
            write(root, "boom/__init__.py", "raise SystemExit('imported')\nVALUE = 1\n")
            lines = lines_of(root)
            self.assertIn("VALUE\tfrom:boom", lines)


if __name__ == "__main__":
    unittest.main()
