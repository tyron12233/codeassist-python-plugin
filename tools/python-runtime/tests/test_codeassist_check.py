"""Tests for codeassist_check, run inside the packaged SDK on the device.

Run from the build folder with the packaged interpreter (see the Termux steps).
"""
import io
import unittest
from unittest import mock

import codeassist_check as cc


class CharColumnTests(unittest.TestCase):
    def test_multibyte_before_import_gives_character_column(self):
        # "é" is two bytes, so pyflakes reports byte 10 for the import. The character index is 9.
        self.assertEqual(cc.char_column(['x = "é"; import sys'], 1, 10), 9)

    def test_ascii_column_unchanged(self):
        self.assertEqual(cc.char_column(["import os"], 1, 0), 0)

    def test_line_out_of_range_returns_input_column(self):
        self.assertEqual(cc.char_column(["a"], 5, 3), 3)


class CheckTests(unittest.TestCase):
    def test_unused_import(self):
        self.assertEqual(
            cc.check("import os\n"),
            ["1\t0\tUnusedImport\t'os' imported but unused"],
        )

    def test_syntax_error_and_warnings_come_together(self):
        source = "import os\nprint(undefined_variable)\n\ndef broken(:\n    return 1\n"
        kinds = {line.split("\t")[2] for line in cc.check(source)}
        self.assertIn("SyntaxError", kinds)
        self.assertIn("UndefinedName", kinds)
        self.assertIn("UnusedImport", kinds)


class NewSyntaxTests(unittest.TestCase):
    def test_syntax_of_this_python_is_accepted(self):
        self.assertEqual(cc.check("type X = int\ntry:\n    pass\nexcept OSError, ValueError:\n    pass\n"), [])


class ServeTests(unittest.TestCase):
    def run_serve(self, data):
        stdin = io.TextIOWrapper(io.BytesIO(data), encoding="utf-8")
        raw = io.BytesIO()
        stdout = io.TextIOWrapper(raw, encoding="utf-8")
        with mock.patch.object(cc.sys, "stdin", stdin), mock.patch.object(cc.sys, "stdout", stdout):
            cc.serve()
        stdout.flush()
        return raw.getvalue()

    def parse_responses(self, out):
        view = io.BytesIO(out)
        self.assertEqual(view.readline(), b"READY\n")
        responses = []
        while True:
            header = view.readline()
            if not header:
                break
            request_id, status, length = header.split()
            body = view.read(int(length)).decode("utf-8")
            responses.append((request_id.decode(), int(status), body))
        return responses

    def test_two_requests_on_one_process(self):
        first = b"import os\n"
        second = 'x = "é"; import sys\n'.encode("utf-8")
        data = f"1 {len(first)}\n".encode() + first + f"2 {len(second)}\n".encode() + second
        responses = self.parse_responses(self.run_serve(data))
        self.assertEqual(
            responses,
            [
                ("1", 0, "1\t0\tUnusedImport\t'os' imported but unused\n"),
                ("2", 0, "1\t9\tUnusedImport\t'sys' imported but unused\n"),
            ],
        )

    def test_empty_source_gives_empty_body(self):
        responses = self.parse_responses(self.run_serve(b"7 0\n"))
        self.assertEqual(responses, [("7", 0, "")])

    def test_check_failure_reports_status_1(self):
        data = b"3 6\nimport"
        with mock.patch.dict(cc.OPERATIONS, check=mock.Mock(side_effect=RuntimeError("boom"))):
            responses = self.parse_responses(self.run_serve(data))
        self.assertEqual(responses, [("3", 1, "RuntimeError('boom')")])

    def test_ready_line_is_the_only_output_when_no_requests(self):
        self.assertEqual(self.run_serve(b""), b"READY\n")


if __name__ == "__main__":
    unittest.main()
