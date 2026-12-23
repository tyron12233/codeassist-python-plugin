"""The plugin's language server: Jedi's, plus highlighting, folding and formatting.

Jedi's server has no folding or formatting, and its highlighting resolves every name across files, which takes
over a second on a long file. codeassist_syntax reads the one file instead.
"""
import difflib
import subprocess
import sys

from jedi_language_server.server import SERVER, JediLanguageServer
from lsprotocol import types as lsp

import codeassist_syntax as syntax

FORMAT_SECONDS = 15

_last = {"source": None, "tree": None}


def tree_of(source):
    # Highlighting and folding ask about the same text one after the other.
    if _last["source"] != source:
        _last["tree"] = syntax.tolerant_tree(source)
        _last["source"] = source
    return _last["tree"]


def source_of(server, params):
    return server.workspace.get_text_document(params.text_document.uri).source


@SERVER.feature(
    lsp.TEXT_DOCUMENT_SEMANTIC_TOKENS_FULL,
    lsp.SemanticTokensLegend(token_types=syntax.TOKEN_TYPES, token_modifiers=syntax.TOKEN_MODIFIERS),
)
def semantic_tokens(server: JediLanguageServer, params: lsp.SemanticTokensParams):
    source = source_of(server, params)
    tree = tree_of(source)
    if tree is None:
        return None
    return lsp.SemanticTokens(data=syntax.encode(source, syntax.highlight(source, tree)))


@SERVER.feature(lsp.TEXT_DOCUMENT_FOLDING_RANGE)
def folding_ranges(server: JediLanguageServer, params: lsp.FoldingRangeParams):
    source = source_of(server, params)
    tree = tree_of(source)
    # With no answer the editor folds by indentation.
    return [
        lsp.FoldingRange(start_line=line, start_character=char, end_line=end, end_character=end_char, kind=kind)
        for line, char, end, end_char, kind in (syntax.folds(source, tree) if tree else ())
    ]


def line_edits(before, after):
    """The edits turning [before] into [after], in whole lines, so a caret on an unchanged line stays put."""
    old, new = before.splitlines(keepends=True), after.splitlines(keepends=True)
    end = lsp.Position(line=len(old), character=0)
    if old and not old[-1].endswith(("\n", "\r")):
        end = lsp.Position(line=len(old) - 1, character=syntax.utf16(old[-1]))

    def position(index):
        return lsp.Position(line=index, character=0) if index < len(old) else end

    return [
        lsp.TextEdit(range=lsp.Range(start=position(a), end=position(b)), new_text="".join(new[c:d]))
        for tag, a, b, c, d in difflib.SequenceMatcher(None, old, new, autojunk=False).get_opcodes()
        if tag != "equal"
    ]


def black(server, params, lines=()):
    document = server.workspace.get_text_document(params.text_document.uri)
    source = document.source
    # A process of its own: Black loads slowly, takes memory only while it runs, and never holds up completion.
    command = [sys.executable, "-P", "-m", "codeassist_format", document.path, *map(str, lines)]
    try:
        result = subprocess.run(command, input=source.encode(), capture_output=True, timeout=FORMAT_SECONDS)
    except subprocess.TimeoutExpired:
        return failed(server, f"it did not finish within {FORMAT_SECONDS} seconds")
    if result.returncode != 0:
        reason = result.stderr.decode(errors="replace").strip().splitlines()
        return failed(server, reason[-1] if reason else "it stopped unexpectedly")
    return line_edits(source, result.stdout.decode())


def failed(server, reason):
    message = f"Black could not format this file: {reason}"
    server.window_show_message(lsp.ShowMessageParams(type=lsp.MessageType.Warning, message=message))
    return None


@SERVER.feature(lsp.TEXT_DOCUMENT_FORMATTING)
@SERVER.thread()
def format_document(server: JediLanguageServer, params: lsp.DocumentFormattingParams):
    return black(server, params)


@SERVER.feature(lsp.TEXT_DOCUMENT_RANGE_FORMATTING)
@SERVER.thread()
def format_range(server: JediLanguageServer, params: lsp.DocumentRangeFormattingParams):
    start, end = params.range.start, params.range.end
    # A selection ending at the start of a line does not include that line.
    last = end.line if end.character == 0 and end.line > start.line else end.line + 1
    return black(server, params, (start.line + 1, last))


if __name__ == "__main__":
    SERVER.start_io()
