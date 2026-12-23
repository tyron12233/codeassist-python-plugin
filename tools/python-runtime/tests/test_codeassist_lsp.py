"""Tests for the language server's own answers, against a running server."""
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


class Client:
    def __init__(self, root):
        self.root = Path(root)
        path = os.pathsep.join(os.path.abspath(p) for p in os.environ.get("PYTHONPATH", "").split(os.pathsep))
        self.process = subprocess.Popen(
            [sys.executable, "-P", "-m", "codeassist_lsp"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, cwd=root,
            env=os.environ | {"PYTHONPATH": path})
        self.next_id = 0
        self.notifications = []
        self.capabilities = self.request("initialize", {
            "processId": None, "rootUri": self.root.as_uri(), "capabilities": {},
            "initializationOptions": {"diagnostics": {"enable": False}},
        })["capabilities"]
        self.notify("initialized", {})

    def send(self, message):
        body = json.dumps({"jsonrpc": "2.0", **message}).encode()
        self.process.stdin.write(b"Content-Length: %d\r\n\r\n" % len(body) + body)
        self.process.stdin.flush()

    def notify(self, method, params):
        self.send({"method": method, "params": params})

    def request(self, method, params):
        self.next_id += 1
        self.send({"id": self.next_id, "method": method, "params": params})
        while True:
            length = 0
            while (line := self.process.stdout.readline().strip()):
                if line.lower().startswith(b"content-length"):
                    length = int(line.split(b":")[1])
            message = json.loads(self.process.stdout.read(length))
            if message.get("id") == self.next_id and "method" not in message:
                if "error" in message:
                    raise AssertionError(message["error"])
                return message["result"]
            self.notifications.append(message)

    def open(self, name, text):
        uri = (self.root / name).as_uri()
        self.notify("textDocument/didOpen", {
            "textDocument": {"uri": uri, "languageId": "python", "version": 1, "text": text}})
        return {"textDocument": {"uri": uri}}

    def close(self):
        self.process.kill()
        self.process.communicate()


def applied(text, edits):
    lines = text.splitlines(keepends=True)

    def offset(position):
        return sum(map(len, lines[: position["line"]])) + position["character"]

    for edit in sorted(edits, key=lambda e: offset(e["range"]["start"]), reverse=True):
        text = text[: offset(edit["range"]["start"])] + edit["newText"] + text[offset(edit["range"]["end"]):]
    return text


class ServerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.folder = tempfile.TemporaryDirectory()
        root = os.path.realpath(cls.folder.name)
        Path(root, "pyproject.toml").write_text("[tool.black]\nline-length = 30\nskip-string-normalization = true\n")
        cls.client = Client(root)

    @classmethod
    def tearDownClass(cls):
        cls.client.close()
        cls.folder.cleanup()

    options = {"options": {"tabSize": 4, "insertSpaces": True}}

    def test_capabilities(self):
        offered = self.client.capabilities
        self.assertTrue(offered["semanticTokensProvider"]["full"])
        for name in ("foldingRangeProvider", "documentFormattingProvider", "documentRangeFormattingProvider",
                     "completionProvider"):
            self.assertTrue(offered[name], name)

    def test_tokens_and_folds(self):
        document = self.client.open("a.py", "def f(x):\n    return x\n")
        legend = self.client.capabilities["semanticTokensProvider"]["legend"]["tokenTypes"]
        data = self.client.request("textDocument/semanticTokens/full", document)["data"]
        self.assertEqual([legend[t] for t in data[3::5]], ["function", "parameter", "parameter"])
        folds = self.client.request("textDocument/foldingRange", document)
        self.assertEqual([(f["startLine"], f["endLine"]) for f in folds], [(0, 1)])

    def test_format_uses_the_project_settings(self):
        text = "x = 1\nprint( 'aaaaaaaaaaaa', 'bbbbbbbbbbbb' )\ny = 2"
        edits = self.client.request("textDocument/formatting", self.client.open("b.py", text) | self.options)
        self.assertEqual(applied(text, edits), "x = 1\nprint(\n    'aaaaaaaaaaaa',\n    'bbbbbbbbbbbb',\n)\ny = 2\n")
        self.assertTrue(all(e["range"]["start"]["line"] >= 1 for e in edits))

    def test_format_a_range(self):
        text = "x=1\ny=2\nz=3\n"
        selection = {"range": {"start": {"line": 1, "character": 0}, "end": {"line": 2, "character": 0}}}
        document = self.client.open("c.py", text)
        edits = self.client.request("textDocument/rangeFormatting", document | self.options | selection)
        self.assertEqual(applied(text, edits), "x=1\ny = 2\nz=3\n")

    def test_format_failure_is_shown(self):
        document = self.client.open("d.py", "def f(:\n")
        self.client.notifications.clear()
        self.assertFalse(self.client.request("textDocument/formatting", document | self.options))
        shown = [m["params"]["message"] for m in self.client.notifications if m["method"] == "window/showMessage"]
        self.assertEqual(len(shown), 1)
        self.assertIn("could not format", shown[0])


if __name__ == "__main__":
    unittest.main()
