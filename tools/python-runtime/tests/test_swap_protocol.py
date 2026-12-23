import os
import re
import shutil
import tempfile
import unittest

# OBSOLETE MODEL. Not verification of the Kotlin and skipped below.
#
# This simulated the v22-v24 commit protocol. It does not model v25, which changed:
#   - generation metadata is "<number> <digest>" and written only with the index present (sealed);
#   - activation and sweep choose deletions under the lock and delete after releasing it;
#   - the project-copy mirror holds a lease on the source generation and serializes on a separate projectLock;
#   - adoption requires a sealed generation, and an orphaned root with a live lease is kept.
# The reference is PythonPackages.kt, tested by kotlin-test PythonPackagesPublishTest.kt.

READY = re.compile(r"^\d+ [0-9a-f]{64}$")
DIGEST = "d" * 64


class Crash(Exception):
    pass


def generations(root):
    return sorted(int(n[4:]) for n in os.listdir(root) if n.startswith("gen-") and n[4:].isdigit())


def read_current(root):
    path = os.path.join(root, "current")
    if not os.path.exists(path):
        return None
    with open(path) as f:
        gen, prev, digest = f.read().split("\n")[:3]
    return int(gen), int(prev), digest


def cleanup(root, keep, leased=()):
    for n in generations(root):
        if n not in keep and os.path.join(root, f"gen-{n}") not in leased:
            shutil.rmtree(os.path.join(root, f"gen-{n}"))


def activate(root, built, digest, crash_at=None, leased=()):
    os.makedirs(root, exist_ok=True)
    before = read_current(root)
    numbers = generations(root) + ([before[0]] if before else [])
    number = max(numbers, default=0) + 1
    target = os.path.join(root, f"gen-{number}")
    if built is not None:
        os.rename(built, target)
    else:
        os.makedirs(target)
    if crash_at == "after_move":
        raise Crash()
    tmp = os.path.join(root, "current.tmp")
    with open(tmp, "w") as f:
        f.write(f"{number}\n{before[0] if before else 0}\n{digest}\n")
    if crash_at == "after_tmp":
        raise Crash()
    os.replace(tmp, os.path.join(root, "current"))
    if crash_at == "after_commit":
        raise Crash()
    cleanup(root, {number, before[0] if before else 0}, leased)


def recover(root):
    tmp = os.path.join(root, "current.tmp")
    if os.path.exists(tmp):
        os.remove(tmp)
    cur = read_current(root)
    cleanup(root, {cur[0], cur[1]} if cur else set())


def active_files(root):
    cur = read_current(root)
    return sorted(os.listdir(os.path.join(root, f"gen-{cur[0]}"))), cur[2]


def recover_project(project, root):
    dir_ = os.path.join(project, ".python_packages")
    old = os.path.join(project, ".python_packages.old")
    new = os.path.join(project, ".python_packages.new")
    ready = os.path.join(root, "mirror-ready")
    marker = open(ready).read().strip() if os.path.exists(ready) else None
    promotable = marker is not None and READY.match(marker) is not None and os.path.isdir(new)
    if not os.path.isdir(dir_):
        if promotable:
            os.rename(new, dir_)
        elif os.path.isdir(old):
            os.rename(old, dir_)
    if os.path.isdir(dir_) and os.path.exists(old):
        shutil.rmtree(old)
    if os.path.exists(new):
        shutil.rmtree(new)
    if os.path.exists(ready):
        os.remove(ready)


def mirror(project, root, source, gen_and_digest, crash_at=None):
    dir_ = os.path.join(project, ".python_packages")
    old = os.path.join(project, ".python_packages.old")
    new = os.path.join(project, ".python_packages.new")
    ready = os.path.join(root, "mirror-ready")
    recover_project(project, root)
    if os.path.exists(new):
        shutil.rmtree(new)
    shutil.copytree(source, new, ignore=shutil.ignore_patterns("codeassist_index.txt"))
    if crash_at == "after_copy":
        raise Crash()
    with open(ready, "w") as f:
        f.write(gen_and_digest + "\n")
    if crash_at == "after_ready":
        raise Crash()
    if os.path.isdir(dir_):
        os.rename(dir_, old)
    if crash_at == "after_move_aside":
        raise Crash()
    os.rename(new, dir_)
    if crash_at == "after_promote":
        raise Crash()
    if os.path.exists(old):
        shutil.rmtree(old)
    os.remove(ready)


def make_dir(path, files):
    os.makedirs(path, exist_ok=True)
    for name in files:
        open(os.path.join(path, name), "w").close()
    return path


@unittest.skip("obsolete model of v22-v24; superseded by PythonPackagesPublishTest.kt")
class SwapProtocolModelTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.root = os.path.join(self.tmp, "sdk", "packages", "key")
        self.project = os.path.join(self.tmp, "app")
        os.makedirs(self.project)
        make_dir(os.path.join(self.root, "gen-1"), ["old.py"])
        with open(os.path.join(self.root, "current"), "w") as f:
            f.write(f"1\n0\n{'a' * 64}\n")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def reset(self):
        for n in generations(self.root):
            if n != 1:
                shutil.rmtree(os.path.join(self.root, f"gen-{n}"))
        with open(os.path.join(self.root, "current"), "w") as f:
            f.write(f"1\n0\n{'a' * 64}\n")

    def test_crash_before_commit_keeps_old_and_after_commit_keeps_new(self):
        expected = {"after_move": (["old.py"], "a" * 64), "after_tmp": (["old.py"], "a" * 64),
                    "after_commit": (["new.py"], DIGEST)}
        for point, want in expected.items():
            with self.subTest(point=point):
                build = make_dir(os.path.join(self.tmp, f"build-{point}"), ["new.py"])
                with self.assertRaises(Crash):
                    activate(self.root, build, DIGEST, crash_at=point)
                recover(self.root)
                self.assertEqual(active_files(self.root), want)
                self.assertFalse(os.path.exists(os.path.join(self.root, "current.tmp")))
                self.reset()

    def test_leased_generation_is_kept_across_activations(self):
        leased = {os.path.join(self.root, "gen-1")}
        for i in range(4):
            activate(self.root, make_dir(os.path.join(self.tmp, f"b{i}"), [f"n{i}.py"]), DIGEST, leased=leased)
        self.assertTrue(os.path.isdir(os.path.join(self.root, "gen-1")))
        self.assertEqual(generations(self.root), [1, 4, 5])
        leased.clear()
        activate(self.root, make_dir(os.path.join(self.tmp, "b9"), ["z.py"]), DIGEST)
        self.assertEqual(generations(self.root), [5, 6])

    def test_mirror_crash_points_keep_a_complete_project_copy(self):
        source = make_dir(os.path.join(self.tmp, "gen"), ["pkga.py", "codeassist_index.txt"])
        marker = f"1 {'a' * 64}"
        for point in ("after_copy", "after_ready", "after_move_aside", "after_promote"):
            with self.subTest(point=point):
                make_dir(os.path.join(self.project, ".python_packages"), ["old.py"])
                with self.assertRaises(Crash):
                    mirror(self.project, self.root, source, marker, crash_at=point)
                recover_project(self.project, self.root)
                copy = sorted(os.listdir(os.path.join(self.project, ".python_packages")))
                self.assertIn(copy, (["old.py"], ["pkga.py"]))
                self.assertFalse(os.path.exists(os.path.join(self.project, ".python_packages.new")))
                self.assertFalse(os.path.exists(os.path.join(self.project, ".python_packages.old")))
                shutil.rmtree(os.path.join(self.project, ".python_packages"))

    def test_incomplete_marker_is_never_promoted(self):
        new = make_dir(os.path.join(self.project, ".python_packages.new"), ["pkga.py"])
        old = make_dir(os.path.join(self.project, ".python_packages.old"), ["old.py"])
        with open(os.path.join(self.root, "mirror-ready"), "w") as f:
            f.write("1 abc12")
        recover_project(self.project, self.root)
        self.assertEqual(os.listdir(os.path.join(self.project, ".python_packages")), ["old.py"])
        self.assertFalse(os.path.exists(new))

    def test_repeated_recovery_is_idempotent(self):
        make_dir(os.path.join(self.project, ".python_packages"), ["old.py"])
        with self.assertRaises(Crash):
            mirror(self.project, self.root, make_dir(os.path.join(self.tmp, "g"), ["pkga.py"]),
                   f"1 {'a' * 64}", crash_at="after_move_aside")
        for _ in range(3):
            recover_project(self.project, self.root)
            recover(self.root)
        self.assertEqual(sorted(os.listdir(os.path.join(self.project, ".python_packages"))), ["pkga.py"])
        self.assertEqual(active_files(self.root), (["old.py"], "a" * 64))


if __name__ == "__main__":
    unittest.main()
