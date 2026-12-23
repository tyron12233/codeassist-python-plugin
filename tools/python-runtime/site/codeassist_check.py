"""Diagnostics for the Python plugin's diagnostic provider.

One-shot (no arguments): reads a source on stdin and writes its findings to stdout.
Serve (--serve): answers framed requests on stdin until stdin closes. See serve().
Serve also answers "imports" requests, which list the import statements of a source. See import_refs().

One finding per output line: line <TAB> column <TAB> kind <TAB> message.
Line is 1-based and column is 0-based, counted in characters.

Every syntax error parso finds is reported. pyflakes then runs on the file with each line the parser
rejects blanked out, so findings in the rest of the file still show while a syntax error is open.
Problems inside this script go to stderr. In serve mode, a check that cannot run reports status 1.
"""
import ast
import re
import sys


def clean(text):
    return text.replace("\t", " ").replace("\n", " ")


def syntax_error_lines(source):
    import parso

    # ⚠️ UNVERIFIED: that parso 0.8.7 accepts version "3.13" here and that Grammar.iter_errors lists every issue.
    grammar = parso.load_grammar(version="3.13")
    lines = []
    for issue in grammar.iter_errors(grammar.parse(source)):
        line, column = issue.start_pos
        lines.append(f"{line}\t{column}\tSyntaxError\t{clean(issue.message)}")
    return lines


def parseable(lines):
    # Blank out each line the parser rejects until the rest parses. Blank lines keep the line numbers.
    for _ in range(len(lines) + 1):
        try:
            return ast.parse("\n".join(lines))
        except (SyntaxError, ValueError) as err:
            index = (getattr(err, "lineno", None) or 0) - 1
            if not 0 <= index < len(lines) or not lines[index].strip():
                return None
            lines[index] = ""
    return None


def char_column(lines, lineno, byte_column):
    # pyflakes reports col_offset, a UTF-8 byte offset. The host counts characters.
    if not 1 <= lineno <= len(lines):
        return byte_column
    encoded = lines[lineno - 1].encode("utf-8")
    return len(encoded[:byte_column].decode("utf-8", errors="ignore"))


# The last source parsed and its tree, so the check and imports requests for one text parse it once.
_last_parse = {"source": None, "tree": None}


def parsed_tree(source):
    if _last_parse["source"] != source:
        _last_parse["tree"] = parseable(source.split("\n"))
        _last_parse["source"] = source
    return _last_parse["tree"]


FROM_PREFIX = re.compile(r"from\s*\.*\s*")


def from_module_column(lines, lineno, column):
    # ast reports an import-from at its "from" keyword. The module name starts after "from" and any dots.
    if not 1 <= lineno <= len(lines):
        return column
    match = FROM_PREFIX.match(lines[lineno - 1], column)
    return match.end() if match else column


def import_refs(source):
    """The import statements of [source], as (line, column, level, top-level name), in source order.

    Found by the parser, so import-looking text in comments, docstrings and strings is not an import. Level is 0
    for an absolute import and the number of leading dots for a relative one. The name is empty for `from . import x`.
    Line is 1-based and column is 0-based, counted in characters, as in the findings. A source that cannot be
    parsed gives none.
    """
    tree = parsed_tree(source)
    if tree is None:
        return []
    lines = source.split("\n")
    refs = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                column = char_column(lines, alias.lineno, alias.col_offset)
                refs.append((alias.lineno, column, 0, alias.name.partition(".")[0]))
        elif isinstance(node, ast.ImportFrom):
            column = char_column(lines, node.lineno, node.col_offset)
            column = from_module_column(lines, node.lineno, column)
            refs.append((node.lineno, column, node.level, (node.module or "").partition(".")[0]))
    return sorted(refs)


def import_lines(source):
    """import_refs() as findings lines: line TAB column TAB level TAB top-level name."""
    return [f"{line}\t{column}\t{level}\t{top}" for line, column, level, top in import_refs(source)]


def check(source):
    """The findings for one source, as a list of lines."""
    # Split on "\n" only, the same as the host, so line numbers agree.
    lines = source.split("\n")
    findings = []
    try:
        findings.extend(syntax_error_lines(source))
    except Exception as err:
        print(f"syntax check failed: {err!r}", file=sys.stderr)

    tree = parsed_tree(source)
    if tree is None:
        return findings
    try:
        from pyflakes.checker import Checker

        messages = Checker(tree, filename="<document>").messages
    except RecursionError:
        print("pyflakes: recursion limit reached", file=sys.stderr)
        return findings
    for msg in messages:
        column = char_column(lines, msg.lineno, msg.col)
        text = clean(msg.message % msg.message_args)
        findings.append(f"{msg.lineno}\t{column}\t{type(msg).__name__}\t{text}")
    return findings


READY = "READY"


OPERATIONS = {"check": check, "imports": import_lines}


def serve():
    # Request: "<id> <byte length>\n" then the UTF-8 source. "check" is the default operation. A third field names
    # another one, e.g. "<id> <byte length> imports\n".
    # Response: "<id> <status> <byte length>\n" then the UTF-8 findings. Status 0 means the check ran.
    # First line written: READY, once the interpreter and pyflakes have loaded.
    incoming = sys.stdin.buffer
    outgoing = sys.stdout.buffer
    outgoing.write(READY.encode("ascii") + b"\n")
    outgoing.flush()
    while True:
        header = incoming.readline()
        if not header:
            return 0
        fields = header.split()
        if len(fields) not in (2, 3):
            # No id to answer with, so the host sees an answer it cannot match and restarts the worker.
            outgoing.write(b"- 1 0\n")
            outgoing.flush()
            continue
        request_id = fields[0].decode("ascii", errors="replace")
        operation = fields[2].decode("ascii", errors="replace") if len(fields) == 3 else "check"
        try:
            source = incoming.read(int(fields[1])).decode("utf-8")
            body = "".join(line + "\n" for line in OPERATIONS[operation](source)).encode("utf-8")
            status = 0
        except Exception as err:
            body = repr(err).encode("utf-8")
            status = 1
        outgoing.write(f"{request_id} {status} {len(body)}\n".encode("ascii"))
        outgoing.write(body)
        outgoing.flush()


def main():
    source = sys.stdin.read()
    sys.stdout.write("".join(line + "\n" for line in check(source)))
    return 0


if __name__ == "__main__":
    sys.exit(serve() if "--serve" in sys.argv else main())
