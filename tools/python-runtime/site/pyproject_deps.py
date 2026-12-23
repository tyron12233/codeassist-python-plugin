"""Read and targeted edit of [project].dependencies in pyproject.toml.

Everything outside the dependencies array is kept byte-for-byte. An edit is refused, and nothing is written, unless the
array is a plain array of single-line strings under the one [project] table that defines it. The edited text must parse
with tomllib, and its parsed document must equal the original with only the dependency list changed.
"""

import copy
import os
import re
import stat
import tempfile
import tomllib


class Refused(Exception):
    """The edit cannot be made safely. Nothing is written."""


class _Tok:
    __slots__ = ("kind", "text", "start", "end")

    def __init__(self, kind, text, start, end):
        self.kind, self.text, self.start, self.end = kind, text, start, end

    def __repr__(self):
        return f"{self.kind}:{self.text!r}"


_PUNCT = set("[]{}=,.")
_BARE = re.compile(r"[A-Za-z0-9_\-+:]+")
_NAME = re.compile(r"\s*([A-Za-z0-9][A-Za-z0-9._-]*)")


def _parse(text):
    if text.startswith("﻿"):
        raise Refused("the file starts with a byte order mark")
    try:
        return tomllib.loads(text)
    except tomllib.TOMLDecodeError as e:
        raise Refused(f"the file is not valid TOML: {e}") from e


def _end_string(s, i):
    quote = s[i]
    j = i + 1
    while True:
        if j >= len(s) or s[j] in "\r\n":
            raise Refused("unterminated string")
        if quote == '"' and s[j] == "\\":
            j += 2
            continue
        if s[j] == quote:
            return j + 1
        j += 1


def _end_multiline(s, i):
    quote = s[i:i + 3]
    j = i + 3
    while True:
        if j >= len(s):
            raise Refused("unterminated multi-line string")
        if quote == '"""' and s[j] == "\\":
            j += 2
            continue
        if s.startswith(quote, j):
            end = j + 3
            while end < len(s) and s[end] == quote[0] and end - (j + 3) < 2:
                end += 1
            return end
        j += 1


def _tokenize(s):
    toks = []
    i, n = 0, len(s)
    while i < n:
        c = s[i]
        if c in " \t":
            j = i
            while j < n and s[j] in " \t":
                j += 1
            toks.append(_Tok("ws", s[i:j], i, j))
        elif c == "\n" or (c == "\r" and s.startswith("\r\n", i)):
            j = i + (2 if c == "\r" else 1)
            toks.append(_Tok("nl", s[i:j], i, j))
        elif c == "\r":
            raise Refused("a bare carriage return is not a line ending")
        elif c == "#":
            j = i
            while j < n and s[j] not in "\r\n":
                j += 1
            toks.append(_Tok("comment", s[i:j], i, j))
        elif s.startswith('"""', i) or s.startswith("'''", i):
            j = _end_multiline(s, i)
            toks.append(_Tok("mlstr", s[i:j], i, j))
        elif c in "\"'":
            j = _end_string(s, i)
            toks.append(_Tok("str", s[i:j], i, j))
        elif c in _PUNCT:
            j = i + 1
            toks.append(_Tok("punct", c, i, j))
        else:
            m = _BARE.match(s, i)
            if not m:
                raise Refused(f"unsupported character {c!r} at offset {i}")
            j = m.end()
            toks.append(_Tok("bare", m.group(), i, j))
        i = j
    return toks


def _key_text(t):
    if t.kind == "bare":
        return t.text
    if t.text[0] == '"' and "\\" in t.text:
        raise Refused("escaped quoted keys are not supported")
    return t.text[1:-1]


def _key_parts(toks, j, stop):
    """Key parts from toks[j] up to the punctuation token `stop`, which is returned unconsumed."""
    parts = []
    expect_part = True
    while True:
        if j >= len(toks):
            raise Refused("unexpected end of file in a key")
        t = toks[j]
        if t.kind == "ws":
            j += 1
        elif t.kind == "punct" and t.text == stop:
            if expect_part:
                raise Refused("empty or dangling key")
            return parts, j
        elif t.kind == "punct" and t.text == "." and not expect_part:
            expect_part = True
            j += 1
        elif expect_part and t.kind in ("bare", "str"):
            parts.append(_key_text(t))
            expect_part = False
            j += 1
        else:
            raise Refused(f"unsupported token in a key: {t.text!r}")


def _expect(toks, j, text):
    if j >= len(toks) or toks[j].kind != "punct" or toks[j].text != text:
        raise Refused(f"expected {text!r}")
    return j + 1


def _skip_ws(toks, j):
    while j < len(toks) and toks[j].kind == "ws":
        j += 1
    return j


def _value_end(toks, j):
    """Index of the line break that ends the value starting at toks[j], or the end of the file."""
    depth = 0
    while j < len(toks):
        t = toks[j]
        if t.kind == "punct" and t.text in "[{":
            depth += 1
        elif t.kind == "punct" and t.text in "]}":
            depth -= 1
            if depth < 0:
                raise Refused("unbalanced bracket")
        elif t.kind == "nl" and depth == 0:
            return j
        j += 1
    if depth:
        raise Refused("unterminated value")
    return j


def _layout(toks):
    """Table headers and key/value entries at the top level.

    headers: (kind, path) for each header. entries: (table, key, value_start, value_end), token indices.
    Brackets inside values are tracked, so a line that starts with '[' inside an array is not a header.
    """
    headers, entries = [], []
    table = ()
    line_start = True
    i, n = 0, len(toks)
    while i < n:
        t = toks[i]
        if t.kind in ("ws", "comment"):
            i += 1
            continue
        if t.kind == "nl":
            line_start = True
            i += 1
            continue
        if t.kind == "punct" and t.text == "[" and line_start:
            kind = "table"
            j = i + 1
            if j < n and toks[j].kind == "punct" and toks[j].text == "[":
                kind = "array"
                j += 1
            parts, j = _key_parts(toks, j, "]")
            j = _expect(toks, j, "]")
            if kind == "array":
                j = _expect(toks, j, "]")
            headers.append((kind, tuple(parts)))
            table = tuple(parts)
            line_start = False
            i = j
            continue
        line_start = False
        key, j = _key_parts(toks, i, "=")
        j = _expect(toks, j, "=")
        vstart = _skip_ws(toks, j)
        if vstart >= n:
            raise Refused("a key has no value")
        vend = _value_end(toks, vstart)
        entries.append((table, tuple(key), vstart, vend))
        i = vend
    return headers, entries


def _locate(text):
    """The tokens and the one entry that is [project].dependencies. Refuses any other shape."""
    toks = _tokenize(text)
    headers, entries = _layout(toks)
    for kind, path in headers:
        if kind == "array" and path[:1] == ("project",):
            raise Refused("[[project]] is not supported")
    for table, key, _, _ in entries:
        if table == () and key[:1] == ("project",):
            raise Refused("project is defined with a dotted or inline key, not a [project] table")
    hits = [e for e in entries if e[0] == ("project",) and e[1] == ("dependencies",)]
    if not hits:
        raise Refused("there is no [project].dependencies array")
    if len(hits) > 1:
        raise Refused("[project].dependencies is defined more than once")
    return toks, hits[0]


def _array(toks, vstart, vend):
    """Open index, close index, element token indices and comma token indices of a plain string array."""
    if toks[vstart].kind != "punct" or toks[vstart].text != "[":
        raise Refused("[project].dependencies is not an array")
    depth, close = 0, None
    for j in range(vstart, vend):
        t = toks[j]
        if t.kind == "punct" and t.text in "[{":
            depth += 1
        elif t.kind == "punct" and t.text in "]}":
            depth -= 1
            if depth == 0:
                close = j
                break
    if close is None:
        raise Refused("the dependencies array is not closed")
    for j in range(close + 1, vend):
        if toks[j].kind not in ("ws", "comment"):
            raise Refused("unexpected text after the dependencies array")

    elements, commas = [], []
    expect_value = True
    for j in range(vstart + 1, close):
        t = toks[j]
        if t.kind in ("ws", "nl", "comment"):
            continue
        if t.kind == "str":
            if not expect_value:
                raise Refused("missing comma between array elements")
            try:
                value = tomllib.loads("v = " + t.text)["v"]
            except tomllib.TOMLDecodeError as e:
                raise Refused(f"array element is not a valid string: {e}") from e
            if not isinstance(value, str):
                raise Refused("array element is not a string")
            elements.append(j)
            expect_value = False
        elif t.kind == "punct" and t.text == ",":
            if expect_value:
                raise Refused("array has a leading or doubled comma")
            commas.append(j)
            expect_value = True
        else:
            raise Refused(f"array element is not a single-line string: {t.text!r}")
    return vstart, close, elements, commas


def _line_break_before(toks, j):
    """Index of the line break that ends the line before toks[j], or None when toks[j] is on the first line."""
    k = j - 1
    while k >= 0 and toks[k].kind != "nl":
        k -= 1
    return k if k >= 0 else None


def _indent_of(toks, j):
    nl = _line_break_before(toks, j)
    if nl is not None and nl + 1 < len(toks) and toks[nl + 1].kind == "ws":
        return toks[nl + 1].text
    return ""


def _quote(value):
    out = ['"']
    for ch in value:
        if ch == "\\":
            out.append("\\\\")
        elif ch == '"':
            out.append('\\"')
        elif ord(ch) < 0x20 or ch == "\x7f":
            out.append("\\u%04x" % ord(ch))
        else:
            out.append(ch)
    out.append('"')
    return "".join(out)


def _name(requirement):
    m = _NAME.match(requirement)
    return re.sub(r"[-_.]+", "-", m.group(1)).lower() if m else requirement


def _check_requirement(requirement):
    if not isinstance(requirement, str) or not requirement.strip():
        raise Refused("the requirement is empty")
    if requirement != requirement.strip():
        raise Refused("the requirement has leading or trailing spaces")
    if any(ord(ch) < 0x20 or ch == "\x7f" for ch in requirement):
        raise Refused("the requirement contains a control character")


def _edits(text, toks, arr, quoted):
    """(position, inserted text) pairs that add one element to the end of the array."""
    open_i, close_i, elements, commas = arr
    newline = "\r\n" if "\r\n" in text else "\n"
    multiline = any(toks[j].kind == "nl" for j in range(open_i, close_i))

    if not elements:
        if multiline:
            return [(toks[open_i].end, newline + "    " + quoted + ",")]
        return [(toks[open_i].end, quoted)]

    last = elements[-1]
    trailing = bool(commas) and commas[-1] > last
    if not multiline:
        if trailing:
            return [(toks[commas[-1]].end, " " + quoted + ",")]
        return [(toks[last].end, ", " + quoted)]

    indent = _indent_of(toks, last)
    nl = _line_break_before(toks, close_i)
    closing_on_own_line = nl is not None and all(toks[k].kind == "ws" for k in range(nl + 1, close_i))
    if closing_on_own_line:
        edits = []
        if not trailing:
            edits.append((toks[last].end, ","))
        edits.append((toks[nl].end, indent + quoted + ("," if trailing else "") + newline))
        return edits
    if trailing:
        return [(toks[commas[-1]].end, newline + indent + quoted + ",")]
    return [(toks[last].end, "," + newline + indent + quoted)]


def _apply(text, edits):
    out, pos = [], 0
    for at, inserted in sorted(edits, key=lambda e: e[0]):
        out.append(text[pos:at])
        out.append(inserted)
        pos = at
    out.append(text[pos:])
    return "".join(out)


def _verify(old, new, expected_deps, open_pos, close_end):
    """Refuses unless new parses, differs from old only in the dependency list, and keeps the text around the array."""
    new_doc = _parse_or_refuse(new)
    expected = copy.deepcopy(_parse(old))
    expected["project"]["dependencies"] = expected_deps
    if new_doc != expected:
        raise Refused("the edit changed something other than the dependency list")
    if not new.startswith(old[:open_pos]) or not new.endswith(old[close_end:]):
        raise Refused("text outside the dependencies array would change")


def _parse_or_refuse(text):
    try:
        return tomllib.loads(text)
    except tomllib.TOMLDecodeError as e:
        raise Refused(f"the edited file does not parse: {e}") from e


def read_dependencies(text):
    """The dependency strings of [project], or None when there is no [project].dependencies. Refuses malformed values."""
    doc = _parse(text)
    if "project" not in doc:
        return None
    project = doc["project"]
    if not isinstance(project, dict):
        raise Refused("[project] is not a table")
    if "dependencies" not in project:
        return None
    deps = project["dependencies"]
    if not isinstance(deps, list) or not all(isinstance(d, str) for d in deps):
        raise Refused("[project].dependencies must be an array of strings")
    return list(deps)


def read_project(text):
    """The declared `name`, `version` and `requires-python` of [project], as (name, version, requires_python);
    each is None when [project] is absent or does not declare it. Refuses a non-table [project] or a
    non-string name/version/requires-python, the same way read_dependencies refuses a malformed dependencies
    array."""
    doc = _parse(text)
    project = doc.get("project")
    if project is None:
        return None, None, None
    if not isinstance(project, dict):
        raise Refused("[project] is not a table")
    name = project.get("name")
    if name is not None and not isinstance(name, str):
        raise Refused("project.name is not a string")
    version = project.get("version")
    if version is not None and not isinstance(version, str):
        raise Refused("project.version is not a string")
    requires_python = project.get("requires-python")
    if requires_python is not None and not isinstance(requires_python, str):
        raise Refused("project.requires-python is not a string")
    return name, version, requires_python


def add_dependency(text, requirement):
    """The edited text with `requirement` appended to [project].dependencies.

    Returns the text unchanged when the requirement is already declared exactly. Raises Refused when the requirement
    names a package that is declared with another specifier, or when the edit cannot be made safely.
    """
    if text.startswith("﻿"):
        raise Refused("the file starts with a byte-order mark, which is not supported")
    _check_requirement(requirement)
    current = read_dependencies(text)
    if current is None:
        raise Refused("there is no [project].dependencies array to add to")
    if requirement in current:
        return text
    clash = [c for c in current if _name(c) == _name(requirement)]
    if clash:
        raise Refused(f"{clash[0]!r} is already declared; edit that entry instead")

    toks, entry = _locate(text)
    arr = _array(toks, entry[2], entry[3])
    edits = _edits(text, toks, arr, _quote(requirement))
    new_text = _apply(text, edits)
    open_pos = toks[arr[0]].start
    close_end = toks[arr[1]].end
    _verify(text, new_text, current + [requirement], open_pos, close_end)
    return new_text


def remove_dependency(text, name):
    """[text] without the [project].dependencies entries for the distribution [name]. Unchanged when there is none."""
    deps = read_dependencies(text)
    wanted = _name(name)
    if deps is None or all(_name(d) != wanted for d in deps):
        return text
    toks, entry = _locate(text)
    open_i, close_i, elements, commas = _array(toks, entry[2], entry[3])
    kept = [d for d in deps if _name(d) != wanted]
    out = text
    # From the end, so earlier positions stay valid.
    for n in range(len(elements) - 1, -1, -1):
        if _name(deps[n]) != wanted:
            continue
        j = elements[n]
        comma = next((c for c in commas if c > j and (n + 1 == len(elements) or c < elements[n + 1])), None)
        start, end = toks[j].start, toks[j].end
        if comma is not None:
            if any(toks[k].kind == "comment" for k in range(j + 1, comma)):
                raise Refused("a comment follows the requirement; edit pyproject.toml by hand")
            end = toks[comma].end
        elif n > 0 and commas:
            # The last element without a trailing comma takes the comma before it along.
            before = commas[-1]
            if any(toks[k].kind == "comment" for k in range(before + 1, j)):
                raise Refused("a comment precedes the requirement; edit pyproject.toml by hand")
            start = toks[before].start
        line_start = out.rfind("\n", 0, start) + 1
        line_end = out.find("\n", end)
        if not out[line_start:start].strip() and line_end >= 0 and not out[end:line_end].strip():
            start, end = line_start, line_end + 1
        elif comma is not None:
            while out[end:end + 1] in (" ", "\t"):
                end += 1
        out = out[:start] + out[end:]
    _verify(text, out, kept, toks[open_i].start, toks[close_i].end)
    return out


def replace_dependency(text, requirement):
    """[text] with the entries for the distribution [requirement] names replaced by it."""
    _check_requirement(requirement)
    return add_dependency(remove_dependency(text, _name(requirement)), requirement)


def _write_atomic(path, data):
    folder = os.path.dirname(os.path.abspath(path))
    mode = stat.S_IMODE(os.stat(path).st_mode)
    fd, tmp = tempfile.mkstemp(dir=folder, prefix=".pyproject-", suffix=".tmp")
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.chmod(tmp, mode)
        os.replace(tmp, path)
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


def edit_file(path, requirement):
    """Adds `requirement` to the file at `path`. Returns True when the file was changed. Refused edits leave it as it was."""
    with open(path, "rb") as f:
        raw = f.read()
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as e:
        raise Refused("the file is not UTF-8") from e
    new_text = add_dependency(text, requirement)
    if new_text == text:
        return False
    _write_atomic(path, new_text.encode("utf-8"))
    return True


# ---- Command-line entry point, run by the plugin through the bundled interpreter ----
#
#   python -m pyproject_deps read <pyproject.toml>
#       prints {"status": "ok", "dependencies": [...]}, {"status": "absent"} or {"status": "refused", "reason": "..."}
#   python -m pyproject_deps project <pyproject.toml>
#       prints {"status": "ok", "name": ... or null, "version": ... or null, "requires_python": ... or null} or
#       {"status": "refused", "reason": "..."}. Each is null when [project] is absent or does not declare it;
#       this never looks at dependencies.
#   python -m pyproject_deps add <pyproject.toml>
#       reads {"requirement": "..."} from stdin and writes the file: {"status": "added" | "unchanged" | "refused", ...}
#   python -m pyproject_deps plan
#       reads {"requirement": "...", "text": "..."} from stdin and writes nothing: {"status": "planned", "text": "..."},
#       {"status": "unchanged"} or {"status": "refused", "reason": "..."}. The caller applies the new text itself.
#
#   python -m pyproject_deps remove <pyproject.toml>
#       the same, with a distribution name as "requirement": {"status": "removed" | "unchanged" | "refused", ...}
#   python -m pyproject_deps replace <pyproject.toml>
#       like add, taking the place of what the file declares for the same distribution
#
# Output is always one JSON object on one line, with non-ASCII escaped, so it does not depend on the device's locale.
# Stdin is read as UTF-8 bytes for the same reason. Exit status is 0 for every outcome the input caused, and 1 only for
# bad usage, so the caller can tell a refusal from a crash.

EDITS = {"add": add_dependency, "remove": remove_dependency, "replace": replace_dependency}


def _main(argv, stdin_bytes):
    import json
    import sys

    def emit(obj):
        print(json.dumps(obj, ensure_ascii=True))

    def stdin_json():
        return json.loads(stdin_bytes.decode("utf-8"))

    if argv == ["plan"]:
        try:
            data = stdin_json()
            requirement, text = data["requirement"], data["text"]
            if not isinstance(requirement, str) or not isinstance(text, str):
                raise TypeError
        except (ValueError, KeyError, TypeError):
            emit({"status": "refused", "reason": "stdin must be JSON with \"requirement\" and \"text\" strings"})
            return 0
        try:
            new_text = add_dependency(text, requirement)
        except Refused as e:
            emit({"status": "refused", "reason": str(e)})
            return 0
        if new_text == text:
            emit({"status": "unchanged"})
        else:
            emit({"status": "planned", "text": new_text})
        return 0

    if len(argv) != 2 or argv[0] not in ("read", "add", "remove", "replace", "project"):
        emit({"status": "usage", "reason": "use: read <file> | project <file> | add <file> | remove <file> | replace <file> | plan"})
        return 1
    command, path = argv
    try:
        with open(path, "rb") as f:
            raw = f.read()
    except OSError as e:
        emit({"status": "refused", "reason": f"cannot read the file: {e.strerror}"})
        return 0
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError:
        emit({"status": "refused", "reason": "the file is not UTF-8"})
        return 0

    if command == "read":
        try:
            deps = read_dependencies(text)
        except Refused as e:
            emit({"status": "refused", "reason": str(e)})
            return 0
        if deps is None:
            emit({"status": "absent"})
        else:
            emit({"status": "ok", "dependencies": sorted(set(d.strip() for d in deps))})
        return 0

    if command == "project":
        try:
            name, version, requires_python = read_project(text)
        except Refused as e:
            emit({"status": "refused", "reason": str(e)})
            return 0
        emit({"status": "ok", "name": name, "version": version, "requires_python": requires_python})
        return 0

    try:
        requirement = stdin_json()["requirement"]
        if not isinstance(requirement, str):
            raise TypeError
    except (ValueError, KeyError, TypeError):
        emit({"status": "refused", "reason": "stdin must be JSON with a \"requirement\" string"})
        return 0
    try:
        new_text = EDITS[command](text, requirement)
    except Refused as e:
        emit({"status": "refused", "reason": str(e)})
        return 0
    if new_text == text:
        emit({"status": "unchanged"})
        return 0
    try:
        _write_atomic(path, new_text.encode("utf-8"))
    except OSError as e:
        emit({"status": "refused", "reason": f"cannot write the file: {e.strerror}"})
        return 0
    status = "removed" if command == "remove" else "added"
    emit({"status": status, "dependencies": sorted(set(d.strip() for d in read_dependencies(new_text) or []))})
    return 0


if __name__ == "__main__":
    import sys

    stdin_bytes = sys.stdin.buffer.read() if sys.argv[1:2] in (["add"], ["remove"], ["replace"], ["plan"]) else b""
    raise SystemExit(_main(sys.argv[1:], stdin_bytes))
