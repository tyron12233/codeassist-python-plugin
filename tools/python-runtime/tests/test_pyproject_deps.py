import os
import tempfile
import unittest

import pyproject_deps as pd
from pyproject_deps import Refused, add_dependency, read_dependencies


class AddDependencyFormatting(unittest.TestCase):
    def assertAdds(self, source, requirement, expected):
        self.assertEqual(expected, add_dependency(source, requirement))

    def test_single_line_array_keeps_everything_else(self):
        src = '[project]\nname = "x"\ndependencies = ["a>=1", "b"]\n\n[tool.ruff]\nline-length = 100\n'
        self.assertAdds(src, "c", '[project]\nname = "x"\ndependencies = ["a>=1", "b", "c"]\n\n[tool.ruff]\nline-length = 100\n')

    def test_multiline_trailing_comma_keeps_element_comments(self):
        src = '[project]\ndependencies = [\n    "a>=1",  # core\n    "b",\n]\n'
        self.assertAdds(src, "c", '[project]\ndependencies = [\n    "a>=1",  # core\n    "b",\n    "c",\n]\n')

    def test_multiline_without_trailing_comma_adds_comma_only_to_last_element(self):
        src = '[project]\ndependencies = [\n    "a",\n    "b"\n]\n'
        self.assertAdds(src, "c", '[project]\ndependencies = [\n    "a",\n    "b",\n    "c"\n]\n')

    def test_closing_bracket_on_last_element_line(self):
        src = '[project]\ndependencies = [\n    "a",\n    "b"]\n'
        self.assertAdds(src, "c", '[project]\ndependencies = [\n    "a",\n    "b",\n    "c"]\n')

    def test_comment_after_last_element_stays_on_its_line(self):
        src = '[project]\ndependencies = [\n    "a",\n    "b",  # last\n]\n'
        self.assertAdds(src, "c", '[project]\ndependencies = [\n    "a",\n    "b",  # last\n    "c",\n]\n')

    def test_empty_single_line_array(self):
        self.assertAdds('[project]\ndependencies = []\n', "c", '[project]\ndependencies = ["c"]\n')

    def test_empty_array_with_spaces(self):
        self.assertAdds('[project]\ndependencies = [ ]\n', "c", '[project]\ndependencies = ["c" ]\n')

    def test_empty_multiline_array(self):
        self.assertAdds('[project]\ndependencies = [\n]\n', "c", '[project]\ndependencies = [\n    "c",\n]\n')

    def test_single_line_trailing_comma(self):
        self.assertAdds('[project]\ndependencies = ["a",]\n', "c", '[project]\ndependencies = ["a", "c",]\n')

    def test_escaped_and_literal_existing_strings_are_kept_byte_for_byte(self):
        src = '[project]\ndependencies = ["pkg; sys_platform == \\"win32\\"", \'lit>=2\']\n'
        self.assertAdds(src, "c", '[project]\ndependencies = ["pkg; sys_platform == \\"win32\\"", \'lit>=2\', "c"]\n')

    def test_requirement_with_quote_and_backslash_is_escaped(self):
        requirement = 'x @ file:///C:\\dir/"q"'
        result = add_dependency('[project]\ndependencies = []\n', requirement)
        self.assertEqual([requirement], read_dependencies(result))

    def test_unusual_spacing_quoted_key_and_tabs(self):
        src = '[ project ]  # the project\nname="x"\n"dependencies"=[ "a" ,\t"b" ]   \n'
        self.assertAdds(src, "c", '[ project ]  # the project\nname="x"\n"dependencies"=[ "a" ,\t"b", "c" ]   \n')

    def test_crlf_line_endings_are_kept_and_used(self):
        src = '[project]\r\ndependencies = [\r\n    "a",\r\n]\r\n'
        self.assertAdds(src, "c", '[project]\r\ndependencies = [\r\n    "a",\r\n    "c",\r\n]\r\n')

    def test_multiline_array_inside_another_table_is_not_mistaken_for_a_header(self):
        src = '[tool.x]\nvals = [\n[1],\n]\n[project]\ndependencies = ["a"]\n'
        self.assertAdds(src, "c", '[tool.x]\nvals = [\n[1],\n]\n[project]\ndependencies = ["a", "c"]\n')

    def test_non_ascii_existing_requirement_is_kept(self):
        self.assertAdds('[project]\ndependencies = ["пакет>=1"]\n', "c", '[project]\ndependencies = ["пакет>=1", "c"]\n')


class AddDependencySemantics(unittest.TestCase):
    def test_exact_duplicate_returns_text_unchanged(self):
        src = '[project]\ndependencies = ["a>=1"]\n'
        self.assertEqual(src, add_dependency(src, "a>=1"))

    def test_same_name_with_different_specifier_is_refused(self):
        with self.assertRaises(Refused):
            add_dependency('[project]\ndependencies = ["a>=1"]\n', "A_b>=2".replace("A_b", "a"))

    def test_name_normalization_matches_pep_503(self):
        with self.assertRaises(Refused):
            add_dependency('[project]\ndependencies = ["Foo_Bar>=1"]\n', "foo-bar>=2")

    def test_bracketed_and_marker_requirements_are_accepted(self):
        result = add_dependency('[project]\ndependencies = []\n', 'pkg[extra]>=1; python_version >= "3.11"')
        self.assertEqual(['pkg[extra]>=1; python_version >= "3.11"'], read_dependencies(result))

    def test_other_tables_are_preserved_byte_for_byte(self):
        src = (
            "[build-system]\nrequires = [\n  \"setuptools\", # build\n]\n\n"
            "[project]\nname = \"x\"\ndependencies = [\"a\"]\n\n"
            "[tool.ruff]\n# keep this comment\nselect = [\n  \"E\",\n]\n"
        )
        result = add_dependency(src, "b")
        self.assertTrue(result.startswith(src[: src.index('["a"]')]))
        self.assertTrue(result.endswith(src[src.index('["a"]') + len('["a"]'):]))
        self.assertEqual(["a", "b"], read_dependencies(result))


class RefusedStructures(unittest.TestCase):
    def assertRefused(self, source, requirement="c"):
        with self.assertRaises(Refused):
            add_dependency(source, requirement)

    def test_no_project_table(self):
        self.assertRefused('[tool.x]\na = 1\n')

    def test_project_without_dependencies(self):
        self.assertRefused('[project]\nname = "x"\n')

    def test_dependencies_is_a_string(self):
        self.assertRefused('[project]\ndependencies = "a"\n')

    def test_inline_project_table(self):
        self.assertRefused('project = {dependencies = ["a"]}\n')

    def test_dotted_root_key(self):
        self.assertRefused('project.dependencies = ["a"]\n')

    def test_array_of_tables_project(self):
        self.assertRefused('[[project]]\ndependencies = ["a"]\n')

    def test_non_string_element(self):
        self.assertRefused('[project]\ndependencies = [1]\n')

    def test_multiline_string_element(self):
        self.assertRefused('[project]\ndependencies = [\n"""a""",\n]\n')

    def test_nested_array_element(self):
        self.assertRefused('[project]\ndependencies = [["a"]]\n')

    def test_duplicate_dependencies_key(self):
        self.assertRefused('[project]\ndependencies = ["a"]\ndependencies = ["b"]\n')

    def test_duplicate_project_table(self):
        self.assertRefused('[project]\nname = "x"\n[project]\n')

    def test_invalid_toml(self):
        self.assertRefused('[project\ndependencies = ["a"]\n')

    def test_missing_comma_between_elements(self):
        self.assertRefused('[project]\ndependencies = ["a" "b"]\n')

    def test_text_after_the_array_on_its_line(self):
        self.assertRefused('[project]\ndependencies = ["a"] x\n')

    def test_byte_order_mark(self):
        self.assertRefused('\ufeff[project]\ndependencies = ["a"]\n')

    def test_requirement_with_newline(self):
        self.assertRefused('[project]\ndependencies = []\n', "a\nb")

    def test_empty_requirement(self):
        self.assertRefused('[project]\ndependencies = []\n', "  ")

    def test_bare_value_in_array(self):
        self.assertRefused('[project]\ndependencies = [true]\n')


class ReadDependencies(unittest.TestCase):
    def test_returns_list(self):
        self.assertEqual(["a", "b"], read_dependencies('[project]\ndependencies = ["a", "b"]\n'))

    def test_none_when_absent(self):
        self.assertIsNone(read_dependencies('[tool.x]\na = 1\n'))
        self.assertIsNone(read_dependencies('[project]\nname = "x"\n'))

    def test_wrong_type_is_refused(self):
        with self.assertRaises(Refused):
            read_dependencies('[project]\ndependencies = [1]\n')


class VerifyGuards(unittest.TestCase):
    def test_comment_change_outside_the_array_is_refused(self):
        old = '[project]\ndependencies = ["a"]\n# note\n'
        new = '[project]\ndependencies = ["a"]\n# NOTE\n'
        start = old.index('["a"]')
        with self.assertRaises(Refused):
            pd._verify(old, new, ["a"], start, start + len('["a"]'))

    def test_unexpected_other_change_is_refused(self):
        old = '[project]\ndependencies = ["a"]\n[tool]\nx = 1\n'
        new = '[project]\ndependencies = ["a", "b"]\n[tool]\nx = 2\n'
        start = old.index('["a"]')
        with self.assertRaises(Refused):
            pd._verify(old, new, ["a", "b"], start, start + len('["a"]'))


class EditFile(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.mkdtemp()
        self.path = os.path.join(self.folder, "pyproject.toml")

    def write(self, text):
        with open(self.path, "wb") as f:
            f.write(text.encode("utf-8"))

    def read(self):
        with open(self.path, "rb") as f:
            return f.read().decode("utf-8")

    def test_successful_edit_writes_the_file(self):
        self.write('[project]\ndependencies = ["a"]\n')
        self.assertTrue(pd.edit_file(self.path, "b"))
        self.assertEqual('[project]\ndependencies = ["a", "b"]\n', self.read())

    def test_refused_edit_leaves_the_file_byte_for_byte(self):
        original = '[project]\ndependencies = [1]\n# keep\n'
        self.write(original)
        with self.assertRaises(Refused):
            pd.edit_file(self.path, "b")
        self.assertEqual(original, self.read())

    def test_unchanged_edit_does_not_rewrite(self):
        original = '[project]\ndependencies = ["a"]\n'
        self.write(original)
        self.assertFalse(pd.edit_file(self.path, "a"))
        self.assertEqual(original, self.read())

    def test_no_temporary_files_are_left_behind(self):
        self.write('[project]\ndependencies = ["a"]\n')
        pd.edit_file(self.path, "b")
        self.assertEqual(["pyproject.toml"], os.listdir(self.folder))

    def test_non_utf8_file_is_refused(self):
        with open(self.path, "wb") as f:
            f.write(b'[project]\ndependencies = ["\xff"]\n')
        with self.assertRaises(Refused):
            pd.edit_file(self.path, "b")


if __name__ == "__main__":
    unittest.main()
