import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile

# The pip behaviour that PythonPackageInstaller's rebuild-and-swap install relies on. Local wheels only, so the
# tests run without network access. Each case builds a module's complete package set into a fresh --target folder.

PIP = [sys.executable, "-m", "pip", "install", "--disable-pip-version-check", "--no-input", "--no-index"]


def make_wheel(folder, name, version, requires=()):
    dist = f"{name}-{version}"
    path = os.path.join(folder, f"{dist}-py3-none-any.whl")
    metadata = f"Metadata-Version: 2.1\nName: {name}\nVersion: {version}\n"
    metadata += "".join(f"Requires-Dist: {r}\n" for r in requires)
    with zipfile.ZipFile(path, "w") as z:
        z.writestr(f"{name}/__init__.py", f"NAME = {name!r}\n")
        z.writestr(f"{dist}.dist-info/METADATA", metadata)
        z.writestr(f"{dist}.dist-info/WHEEL", "Wheel-Version: 1.0\nGenerator: test\nRoot-Is-Purelib: true\nTag: py3-none-any\n")
        z.writestr(f"{dist}.dist-info/RECORD", "")


def packages(target):
    """Top-level package folders in a --target directory."""
    if not os.path.isdir(target):
        return set()
    return {
        name for name in os.listdir(target)
        if os.path.isdir(os.path.join(target, name)) and not name.endswith(".dist-info")
    }


class PipRebuildTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.wheels = os.path.join(self.tmp, "wheels")
        os.makedirs(self.wheels)
        make_wheel(self.wheels, "pkga", "1.0", ["shared"])
        make_wheel(self.wheels, "pkga", "2.0", ["shared"])
        make_wheel(self.wheels, "pkgb", "1.0", ["shared"])
        make_wheel(self.wheels, "pkgc", "1.0")
        make_wheel(self.wheels, "shared", "1.0")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def build(self, requirements, name):
        """Runs pip the way installOnIo does: -r manifest, into a fresh --target folder."""
        manifest = os.path.join(self.tmp, f"{name}.txt")
        with open(manifest, "w", encoding="utf-8") as f:
            f.write(requirements)
        target = os.path.join(self.tmp, name)
        result = subprocess.run(
            PIP + ["--find-links", self.wheels, "-r", manifest, "--target", target],
            capture_output=True, text=True,
        )
        return result, target

    def test_removed_package_with_no_shared_dependency_is_dropped(self):
        _, before = self.build("pkga\npkgc\n", "before")
        result, after = self.build("pkga\n", "after")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("pkgc", packages(before))
        self.assertEqual(packages(after), {"pkga", "shared"})

    def test_removing_a_package_keeps_a_dependency_another_package_still_needs(self):
        _, after = self.build("pkga\n", "after")
        self.assertIn("shared", packages(after))

    def test_removing_one_of_two_packages_sharing_a_dependency_keeps_it(self):
        result, after = self.build("pkga\n", "after")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(packages(after), {"pkga", "shared"})

    def test_removing_all_requirements_empties_the_build(self):
        result, after = self.build("", "empty")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(packages(after), set())

    def test_comment_only_manifest_is_not_a_failure(self):
        result, after = self.build("# nothing yet\n\n", "comments")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(packages(after), set())

    def test_updating_a_requirement_builds_only_the_new_version(self):
        result, after = self.build("pkga==2.0\n", "updated")
        self.assertEqual(result.returncode, 0, result.stderr)
        dists = set(os.listdir(after))
        self.assertIn("pkga-2.0.dist-info", dists)
        self.assertNotIn("pkga-1.0.dist-info", dists)

    def test_invalid_requirement_fails(self):
        result, _ = self.build("pkga==\n", "invalid")
        self.assertNotEqual(result.returncode, 0)

    def test_missing_package_fails(self):
        result, _ = self.build("nosuchpkg\n", "missing")
        self.assertNotEqual(result.returncode, 0)

    def test_repeated_build_of_the_same_manifest_is_stable(self):
        _, first = self.build("pkga\npkgb\n", "first")
        _, second = self.build("pkga\npkgb\n", "second")
        self.assertEqual(packages(first), packages(second))

    def test_installing_over_an_existing_target_keeps_removed_packages(self):
        # Why the plugin rebuilds into a fresh folder instead of installing over the old one.
        _, target = self.build("pkga\npkgb\n", "shared-target")
        manifest = os.path.join(self.tmp, "only-a.txt")
        with open(manifest, "w", encoding="utf-8") as f:
            f.write("pkga\n")
        subprocess.run(PIP + ["--find-links", self.wheels, "-r", manifest, "--target", target],
                       capture_output=True, text=True)
        self.assertIn("pkgb", packages(target))


if __name__ == "__main__":
    unittest.main()
