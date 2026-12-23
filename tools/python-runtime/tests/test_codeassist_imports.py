"""Tests for the "imports" operation of codeassist_check, and the check worker's framing. Offline: run with python3 -m unittest.

Needs only the standard library. Tests that run the check operation are skipped where pyflakes is not installed.
Run from the repository root: python3 -m unittest discover -s sdk-tests -p "test_codeassist_imports.py"
"""
import importlib.util
import io
import os
import sys
import textwrap
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "site"))

import codeassist_check as cc  # noqa: E402

HAS_PYFLAKES = importlib.util.find_spec("pyflakes") is not None


def refs(source):
    return cc.import_refs(textwrap.dedent(source))


class ImportParsingTests(unittest.TestCase):
    def test_plain_import(self):
        self.assertEqual(refs("import requests\n"), [(1, 7, 0, "requests")])

    def test_dotted_import_reports_top_level_package(self):
        self.assertEqual(refs("import os.path\n"), [(1, 7, 0, "os")])

    def test_aliased_import_points_at_the_module_name(self):
        self.assertEqual(refs("import requests as req\n"), [(1, 7, 0, "requests")])

    def test_several_names_in_one_statement_each_have_a_location(self):
        self.assertEqual(refs("import requests, tabulate\n"), [(1, 7, 0, "requests"), (1, 17, 0, "tabulate")])

    def test_from_import_points_at_the_module_name_not_the_keyword(self):
        self.assertEqual(refs("from requests import get\n"), [(1, 5, 0, "requests")])

    def test_aliased_from_import(self):
        self.assertEqual(refs("from requests import get as fetch\n"), [(1, 5, 0, "requests")])

    def test_relative_imports_at_every_depth(self):
        self.assertEqual(
            refs("from . import a\nfrom .x import b\nfrom ..y import c\nfrom ...z.w import d\n"),
            [(1, 7, 1, ""), (2, 6, 1, "x"), (3, 7, 2, "y"), (4, 8, 3, "z")],
        )

    def test_imports_inside_functions_classes_and_conditionals(self):
        source = """
            def f():
                import inside_function
            class C:
                from inside_class import thing
            if True:
                import in_condition
            else:
                import in_else
            """
        self.assertEqual(
            [top for _, _, _, top in refs(source)],
            ["inside_function", "inside_class", "in_condition", "in_else"],
        )

    def test_docstring_with_import_looking_text_is_not_an_import(self):
        source = '''
            def f():
                """
                Example:
                import requests
                from tabulate import tabulate
                """
                return 1
            '''
        self.assertEqual(refs(source), [])

    def test_ordinary_string_with_import_looking_text_is_not_an_import(self):
        self.assertEqual(refs('text = "import requests"\nother = """\nimport x\n"""\n'), [])

    def test_comment_with_import_looking_text_is_not_an_import(self):
        self.assertEqual(refs("# import requests\nx = 1  # from tabulate import t\n"), [])

    def test_syntax_error_elsewhere_keeps_the_valid_imports(self):
        self.assertEqual(refs("import ok\ndef broken(:\n    pass\n"), [(1, 7, 0, "ok")])

    def test_unparseable_source_gives_nothing(self):
        self.assertEqual(refs("import ok\n(((\n"), [(1, 7, 0, "ok")])
        self.assertEqual(refs("def broken(:\n"), [])

    def test_columns_are_characters_not_utf8_bytes(self):
        # "é" is two bytes, so the name's byte offset is 17 and its character column is 16.
        self.assertEqual(refs('x = "é"; import sys\n'), [(1, 16, 0, "sys")])

    def test_import_lines_format(self):
        self.assertEqual(cc.import_lines("import requests\nfrom .u import h\n"), ["1\t7\t0\trequests", "2\t6\t1\tu"])

    def test_results_are_in_source_order(self):
        self.assertEqual(
            [line for line, _, _, _ in refs("def f():\n    import b\nimport a\n")],
            [2, 3],
        )


class ParseCacheTests(unittest.TestCase):
    def test_same_source_is_parsed_once_for_imports_and_check(self):
        cc._last_parse.update(source=None, tree=None)
        source = "import os\n"
        with mock.patch.object(cc.codeassist_syntax, "repair", wraps=cc.codeassist_syntax.repair) as parse:
            cc.import_refs(source)
            cc.import_refs(source)
            cc.parsed_tree(source)
        self.assertEqual(parse.call_count, 1)

    def test_a_different_source_is_parsed_again(self):
        cc._last_parse.update(source=None, tree=None)
        with mock.patch.object(cc.codeassist_syntax, "repair", wraps=cc.codeassist_syntax.repair) as parse:
            cc.import_refs("import a\n")
            cc.import_refs("import b\n")
        self.assertEqual(parse.call_count, 2)


class FromModuleColumnTests(unittest.TestCase):
    def test_module_column_skips_keyword_and_dots(self):
        self.assertEqual(cc.from_module_column(["from ..pkg import x"], 1, 0), 7)

    def test_missing_line_keeps_the_column(self):
        self.assertEqual(cc.from_module_column(["x"], 9, 3), 3)


def run_serve(requests):
    """Feeds [requests] (bytes) to serve() and returns its raw output and exit code."""
    stdin = io.TextIOWrapper(io.BytesIO(b"".join(requests)))
    stdout = io.TextIOWrapper(io.BytesIO())
    with mock.patch.object(sys, "stdin", stdin), mock.patch.object(sys, "stdout", stdout):
        code = cc.serve()
    stdout.flush()
    return stdout.buffer.getvalue(), code


def request(request_id, source, operation=None):
    data = source.encode("utf-8")
    header = f"{request_id} {len(data)}" + (f" {operation}" if operation else "") + "\n"
    return header.encode("ascii") + data


class WorkerFramingTests(unittest.TestCase):
    def test_ready_line_comes_first_and_eof_ends_the_loop(self):
        output, code = run_serve([])
        self.assertEqual(output, b"READY\n")
        self.assertEqual(code, 0)

    def test_imports_request_answers_with_the_same_id(self):
        output, _ = run_serve([request(7, "import requests\n", "imports")])
        body = b"1\t7\t0\trequests\n"
        self.assertEqual(output, b"READY\n" + f"7 0 {len(body)}\n".encode("ascii") + body)

    def test_several_requests_share_one_session(self):
        output, _ = run_serve([
            request(1, "import a\n", "imports"),
            request(2, "import b\n", "imports"),
            request(3, "x = 1\n", "imports"),
        ])
        text = output.decode("utf-8")
        self.assertIn("1 0 ", text)
        self.assertIn("2 0 ", text)
        self.assertIn("3 0 0\n", text)

    def test_default_operation_is_check_without_a_third_field(self):
        if not HAS_PYFLAKES:
            self.skipTest("pyflakes is not installed here; the check operation needs it")
        output, _ = run_serve([request(4, "import os\n")])
        self.assertIn(b"4 0 ", output)
        self.assertIn(b"UnusedImport", output)

    def test_unknown_operation_is_an_error_status_and_the_loop_continues(self):
        output, code = run_serve([request(5, "x\n", "bogus"), request(6, "import a\n", "imports")])
        text = output.decode("utf-8")
        self.assertIn("5 1 ", text)
        self.assertIn("6 0 ", text)
        self.assertEqual(code, 0)

    def test_malformed_header_does_not_crash_and_later_requests_still_work(self):
        output, code = run_serve([b"not a header at all\n", request(8, "import a\n", "imports")])
        text = output.decode("utf-8")
        self.assertIn("- 1 0\n", text)
        self.assertIn("8 0 ", text)
        self.assertEqual(code, 0)

    def test_non_numeric_length_is_an_error_status_not_a_crash(self):
        output, code = run_serve([b"9 notanumber imports\n", request(10, "import a\n", "imports")])
        text = output.decode("utf-8")
        self.assertIn("9 1 ", text)
        self.assertIn("10 0 ", text)
        self.assertEqual(code, 0)


if __name__ == "__main__":
    unittest.main()
