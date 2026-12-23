import tomllib
import unittest

from pyproject_deps import Refused, remove_dependency, replace_dependency


def project(array):
    return f'[project]\nname = "x"\ndependencies = {array}\n\n[tool.x]\ny = 1\n'


class RemoveDependency(unittest.TestCase):
    def check(self, before, name, after):
        self.assertEqual(remove_dependency(project(before), name), project(after))

    def test_single_line(self):
        self.check('["a", "b==1", "c"]', "b", '["a", "c"]')
        self.check('["a", "b"]', "a", '["b"]')
        self.check('["a", "b"]', "b", '["a"]')
        self.check('["a"]', "a", "[]")

    def test_multi_line_keeps_the_other_lines(self):
        self.check('[\n    "a",  # why\n    "b",\n    "c",\n]', "b", '[\n    "a",  # why\n    "c",\n]')

    def test_last_line_without_a_trailing_comma(self):
        out = remove_dependency(project('[\n    "a",\n    "b"\n]'), "b")
        self.assertEqual(tomllib.loads(out)["project"]["dependencies"], ["a"])

    def test_name_is_normalized(self):
        self.check('["Foo_Bar[x]>=1", "a"]', "foo-bar", '["a"]')

    def test_absent_is_unchanged(self):
        self.check('["a"]', "z", '["a"]')

    def test_replace(self):
        out = replace_dependency(project('["A_b==1", "c"]'), "a-b==2")
        self.assertEqual(sorted(tomllib.loads(out)["project"]["dependencies"]), ["a-b==2", "c"])
        self.assertEqual(replace_dependency(project("[]"), "a"), project('["a"]'))

    def test_malformed_is_refused(self):
        with self.assertRaises(Refused):
            remove_dependency(project("[1]"), "a")


if __name__ == "__main__":
    unittest.main()
