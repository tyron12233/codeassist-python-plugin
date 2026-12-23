"""Highlighting and folding for a Python source, from the interpreter's own parser.

Works on one file alone: nothing is imported or resolved across files, so both answer in milliseconds.
A source that does not parse is repaired line by line first (see tolerant_tree), so a half-typed statement does
not lose the rest of the file.
"""
import ast
import builtins
import re
import time

MAX_REPAIRS = 40
MAX_REPAIR_SECONDS = 0.4


def _indent(line):
    return line[: len(line) - len(line.lstrip())]


def _placeholder(lines, index):
    """A statement to stand in for lines[index]: a block opener when the lines below are indented under it."""
    indent = _indent(lines[index])
    for line in lines[index + 1:]:
        if line.strip():
            return indent + ("if 1:" if len(_indent(line)) > len(indent) else "pass")
    return indent + "pass"


def _culprit(lines, err):
    """The index of the line to replace and its replacement, or None when the error names no usable line."""
    index = (getattr(err, "lineno", None) or 0) - 1
    message = getattr(err, "msg", None) or ""
    opener = re.search(r"expected an indented block after .* on line (\d+)", message)
    if opener:
        # The header is fine and has no body yet. The error is reported on whatever follows it.
        header = int(opener.group(1)) - 1
        return header, _indent(lines[header]) + "pass"
    if message.startswith("expected 'except' or 'finally' block"):
        # The `try` has no handler yet. The error is reported on the first line after its body.
        limit = len(_indent(lines[index])) if 0 <= index < len(lines) and lines[index].strip() else len(lines[-1])
        for i in range(min(index, len(lines)) - 1, -1, -1):
            if re.match(r"\s*try\s*:", lines[i]) and len(_indent(lines[i])) >= limit:
                return i, _indent(lines[i]) + "if 1:"
    if not 0 <= index < len(lines) or not lines[index].strip():
        return None
    stand_in = _placeholder(lines, index)
    return index, "" if lines[index] == stand_in or lines[index].strip() == "pass" else stand_in


def repair(source):
    """[source] parsed with each line the parser rejects replaced: its tree, and the errors met on the way.

    The tree is None when the repairs do not converge. They are capped, because each one parses the file again.
    An error is (line, column, message), the line 1-based and the column 0-based, counted in characters, with at
    most one a line. The first is the interpreter's own; the rest come from the repaired text.
    """
    lines = source.split("\n")
    errors = {}
    deadline = time.monotonic() + MAX_REPAIR_SECONDS
    for _ in range(MAX_REPAIRS):
        try:
            return ast.parse("\n".join(lines)), list(errors.values())
        except (SyntaxError, ValueError) as err:
            line = min(max(getattr(err, "lineno", None) or 1, 1), len(lines))
            message = getattr(err, "msg", None) or str(err)
            errors.setdefault(line, (line, max((getattr(err, "offset", None) or 1) - 1, 0), message))
            found = _culprit(lines, err)
            if found is None or lines[found[0]] == found[1] or time.monotonic() > deadline:
                break
            lines[found[0]] = found[1]
    return None, list(errors.values())


def tolerant_tree(source):
    return repair(source)[0]


# ---------------------------------------------------------------------------------------------- highlighting

TOKEN_TYPES = [
    "namespace", "class", "enum", "enumMember", "typeParameter", "parameter", "variable", "property",
    "function", "method", "macro", "decorator", "keyword",
]
TOKEN_MODIFIERS = ["declaration", "readonly", "async"]
DECLARATION, READONLY, ASYNC = 1, 2, 4

CONSTANT = re.compile(r"_*[A-Z][A-Z0-9_]+$")
CLASS_LIKE = re.compile(r"_*[A-Z]\w*[a-z]\w*$")
ENUM_BASES = {"Enum", "IntEnum", "StrEnum", "Flag", "IntFlag", "ReprEnum"}
TYPE_VARIABLES = {"TypeVar", "ParamSpec", "TypeVarTuple"}
FUNCTIONS = (ast.FunctionDef, ast.AsyncFunctionDef)


class _Binding:
    __slots__ = ("kind", "called", "accessed")

    def __init__(self, kind):
        self.kind = kind
        self.called = False
        self.accessed = False


class _Scope:
    __slots__ = ("kind", "parent", "names", "globals")

    def __init__(self, kind, parent=None):
        self.kind = kind  # "module", "class", "enum" or "function"
        self.parent = parent
        self.names = {}
        self.globals = set()

    def bind(self, name, kind):
        # A name keeps its most telling kind: `except ImportError: json = None` leaves json a module.
        known = self.names.get(name)
        if known is None:
            self.names[name] = _Binding(kind)
        elif known.kind == "variable" and kind != "variable":
            known.kind = kind

    def lookup(self, name):
        scope, first = self, True
        while scope is not None:
            if name in scope.globals:
                while scope.parent is not None:
                    scope = scope.parent
                return scope.names.get(name), scope
            # A class body's names are not visible from the functions inside it.
            if (first or scope.kind not in ("class", "enum")) and name in scope.names:
                return scope.names[name], scope
            scope, first = scope.parent, False
        return None, None


def _builtin_kinds():
    kinds = {}
    for name in dir(builtins):
        value = getattr(builtins, name)
        if isinstance(value, type):
            kinds[name] = "class"
        elif callable(value):
            kinds[name] = "function"
    return kinds


BUILTINS = _builtin_kinds()


def _last_name(node):
    if isinstance(node, ast.Subscript):
        node = node.value
    return node.id if isinstance(node, ast.Name) else node.attr if isinstance(node, ast.Attribute) else ""


class _Highlighter:
    def __init__(self, source, tree):
        self.lines = source.split("\n")
        self.found = {}  # (line, char) -> (length, type, modifiers)
        self.uses = []  # (Name node, scope, called)
        self.walk(tree)
        self.resolve()

    # ---- positions ----

    def char(self, line, byte_column):
        text = self.lines[line - 1]
        return byte_column if text.isascii() else len(text.encode()[:byte_column].decode(errors="ignore"))

    def put(self, line, char, name, kind, modifiers=0):
        # The text is compared, so a repaired line or an unusual layout loses a token instead of misplacing one.
        if 1 <= line <= len(self.lines) and self.lines[line - 1].startswith(name, char):
            self.found.setdefault((line, char), (len(name), kind, modifiers))

    def put_at(self, node, name, kind, modifiers=0):
        if node.lineno <= len(self.lines):
            self.put(node.lineno, self.char(node.lineno, node.col_offset), name, kind, modifiers)

    def put_before_end(self, node, name, kind, modifiers=0):
        if node.end_lineno <= len(self.lines):
            end = self.char(node.end_lineno, node.end_col_offset)
            self.put(node.end_lineno, end - len(name), name, kind, modifiers)

    def put_after(self, node, pattern, name, kind, modifiers=0):
        """[name] where [pattern] ends, matched from the start of [node]."""
        if node.lineno <= len(self.lines):
            text = self.lines[node.lineno - 1]
            match = re.compile(pattern).match(text, self.char(node.lineno, node.col_offset))
            if match:
                self.put(node.lineno, match.end(), name, kind, modifiers)

    # ---- one walk, collecting names per scope ----

    def walk(self, tree):
        # A stack rather than recursion: a long chain of operators nests deeper than Python recurses.
        self.stack = [(tree, _Scope("module"))]
        while self.stack:
            node, scope = self.stack.pop()
            visit = getattr(self, "visit_" + type(node).__name__, None)
            if visit is None:
                self.push(ast.iter_child_nodes(node), scope)
            else:
                visit(node, scope)

    def push(self, nodes, scope):
        for node in nodes:
            if node is not None:
                self.stack.append((node, scope))

    def visit_FunctionDef(self, node, scope):
        is_async = isinstance(node, ast.AsyncFunctionDef)
        kind = "method" if scope.kind in ("class", "enum") else "function"
        scope.bind(node.name, kind)
        modifiers = DECLARATION | (ASYNC if is_async else 0)
        self.put_after(node, r"(?:async\s+)?def\s+", node.name, kind, modifiers)
        self.decorators(node, scope)
        inner = _Scope("function", scope)
        self.type_parameters(node, inner)
        self.arguments(node.args, inner, inner if node.type_params else scope)
        self.push([node.returns], inner if node.type_params else scope)
        self.push(node.body, inner)

    visit_AsyncFunctionDef = visit_FunctionDef

    def visit_Lambda(self, node, scope):
        inner = _Scope("function", scope)
        self.arguments(node.args, inner, scope)
        self.push([node.body], inner)

    def arguments(self, args, inner, outer):
        for arg in (*args.posonlyargs, *args.args, args.vararg, *args.kwonlyargs, args.kwarg):
            if arg is not None:
                inner.bind(arg.arg, "parameter")
                self.put_at(arg, arg.arg, "parameter", DECLARATION)
                self.push([arg.annotation], outer)
        self.push(args.defaults, outer)
        self.push(args.kw_defaults, outer)

    def visit_ClassDef(self, node, scope):
        is_enum = any(_last_name(base) in ENUM_BASES for base in node.bases)
        kind = "enum" if is_enum else "class"
        scope.bind(node.name, kind)
        self.put_after(node, r"class\s+", node.name, kind, DECLARATION)
        self.decorators(node, scope)
        outer = scope
        if node.type_params:
            outer = _Scope("function", scope)
            self.type_parameters(node, outer)
        self.push(node.bases, outer)
        self.push(node.keywords, outer)
        self.push(node.body, _Scope(kind, outer))

    def decorators(self, node, scope):
        for decorator in node.decorator_list:
            target = decorator.func if isinstance(decorator, ast.Call) else decorator
            while isinstance(target, ast.Attribute):
                self.put_before_end(target, target.attr, "decorator")
                target = target.value
            if isinstance(target, ast.Name):
                self.put_at(target, target.id, "decorator")
                self.uses.append((target, scope, True))
            self.push([decorator], scope)

    def type_parameters(self, node, scope):
        for parameter in node.type_params:
            scope.bind(parameter.name, "typeParameter")
            stars = {"TypeVarTuple": 1, "ParamSpec": 2}.get(type(parameter).__name__, 0)
            self.put_after(parameter, r"\*" * stars + r"\s*", parameter.name, "typeParameter", DECLARATION)
            self.push(ast.iter_child_nodes(parameter), scope)

    def visit_TypeAlias(self, node, scope):
        self.put_at(node, "type", "keyword")
        inner = _Scope("function", scope)
        self.type_parameters(node, inner)
        scope.bind(node.name.id, "class")
        self.push([node.name], scope)
        self.push([node.value], inner)

    def visit_Import(self, node, scope):
        for alias in node.names:
            self.dotted(alias, alias.name)
            scope.bind(alias.asname or alias.name.partition(".")[0], "namespace")
            if alias.asname:
                self.put_before_end(alias, alias.asname, "namespace", DECLARATION)

    def dotted(self, node, name):
        if node.lineno <= len(self.lines):
            self.dotted_at(node.lineno, self.char(node.lineno, node.col_offset), name)

    def dotted_at(self, line, char, name):
        for part in name.split("."):
            self.put(line, char, part, "namespace")
            char += len(part) + 1

    def visit_ImportFrom(self, node, scope):
        if node.module and node.lineno <= len(self.lines):
            text = self.lines[node.lineno - 1]
            match = re.compile(r"from[\s.]*").match(text, self.char(node.lineno, node.col_offset))
            if match:
                self.dotted_at(node.lineno, match.end(), node.module)
        for alias in node.names:
            if alias.name == "*":
                continue
            name = alias.asname or alias.name
            future = node.module == "__future__"
            scope.bind(name, "variable" if future else "imported")
            self.uses.append((alias, scope, False))

    def visit_Global(self, node, scope):
        scope.globals.update(node.names)

    def visit_Name(self, node, scope):
        if not isinstance(node.ctx, ast.Load):
            scope.bind(node.id, "variable")
        self.uses.append((node, scope, False))

    def visit_Assign(self, node, scope):
        value = node.value
        if isinstance(value, ast.Call) and _last_name(value.func) in TYPE_VARIABLES:
            for target in node.targets:
                if isinstance(target, ast.Name):
                    scope.bind(target.id, "typeParameter")
        self.push(ast.iter_child_nodes(node), scope)

    def visit_Call(self, node, scope):
        if isinstance(node.func, ast.Name):
            self.uses.append((node.func, scope, True))
        elif isinstance(node.func, ast.Attribute):
            self.attribute(node.func, scope, called=True)
        else:
            self.push([node.func], scope)
        self.push(node.args, scope)
        self.push(node.keywords, scope)

    def visit_Attribute(self, node, scope):
        self.attribute(node, scope, called=False)

    def attribute(self, node, scope, called):
        name = node.attr
        if CONSTANT.match(name):
            self.put_before_end(node, name, "macro", READONLY)
        elif CLASS_LIKE.match(name):
            self.put_before_end(node, name, "class")
        else:
            self.put_before_end(node, name, "method" if called else "property")
        if isinstance(node.value, ast.Name):
            self.uses.append((node.value, scope, None))
        else:
            self.push([node.value], scope)

    def visit_keyword(self, node, scope):
        if node.arg:
            self.put_at(node, node.arg, "parameter")
        self.push([node.value], scope)

    def visit_ExceptHandler(self, node, scope):
        if node.name:
            scope.bind(node.name, "variable")
            if node.type is not None and node.type.end_lineno <= len(self.lines):
                line = node.type.end_lineno
                text = self.lines[line - 1]
                match = re.compile(r"[\s)]*as\s+").match(text, self.char(line, node.type.end_col_offset))
                if match:
                    self.put(line, match.end(), node.name, "variable", DECLARATION)
        self.push([node.type], scope)
        self.push(node.body, scope)

    def visit_Match(self, node, scope):
        self.put_at(node, "match", "keyword")
        for case in node.cases:
            line = case.pattern.lineno
            if line <= len(self.lines):
                self.put(line, len(_indent(self.lines[line - 1])), "case", "keyword")
        self.push(ast.iter_child_nodes(node), scope)

    def capture(self, node, name, scope):
        if name:
            scope.bind(name, "variable")
            self.put_before_end(node, name, "variable", DECLARATION)
        self.push(ast.iter_child_nodes(node), scope)

    def visit_MatchAs(self, node, scope):
        self.capture(node, node.name, scope)

    visit_MatchStar = visit_MatchAs

    def visit_MatchMapping(self, node, scope):
        if node.rest:
            scope.bind(node.rest, "variable")
        self.push(ast.iter_child_nodes(node), scope)

    # ---- names, once every binding is known ----

    def resolve(self):
        for node, scope, called in self.uses:
            if isinstance(node, ast.Name):
                binding, _ = scope.lookup(node.id)
                if binding is not None:
                    binding.called = binding.called or called is True
                    binding.accessed = binding.accessed or called is None
        for node, scope, called in self.uses:
            if isinstance(node, ast.alias):
                self.imported_name(node, scope)
                continue
            kind, modifiers = self.kind_of(node.id, scope, called)
            if not isinstance(node.ctx, ast.Load):
                modifiers |= DECLARATION
            if kind:
                self.put_at(node, node.id, kind, modifiers)

    def imported_name(self, alias, scope):
        name = alias.asname or alias.name
        kind, modifiers = self.kind_of(name, scope, False)
        self.put_at(alias, alias.name, kind, modifiers)
        if alias.asname:
            self.put_before_end(alias, name, kind, modifiers | DECLARATION)

    def kind_of(self, name, scope, called):
        binding, owner = scope.lookup(name)
        if binding is None:
            if name in BUILTINS:
                return BUILTINS[name], 0
            return ("function" if called else "variable"), 0
        kind = binding.kind
        if kind == "imported":
            # What another file defines is not known here, so its name and its use decide.
            if CONSTANT.match(name):
                return "macro", READONLY
            if CLASS_LIKE.match(name):
                return "class", 0
            return ("function" if binding.called else "namespace" if binding.accessed else "variable"), 0
        if kind == "variable":
            if owner.kind == "enum" and not name.startswith("_"):
                return "enumMember", READONLY
            if CONSTANT.match(name):
                return "macro", READONLY
            if owner.kind in ("class", "enum"):
                return "property", 0
        return kind, 0


def highlight(source, tree):
    """The names of [source] as (line, char, length, type, modifiers), in source order.

    Line is 0-based and char is counted in characters.
    """
    found = _Highlighter(source, tree).found
    return [(line - 1, char, *found[line, char]) for line, char in sorted(found)]


def utf16(text):
    return len(text) if text.isascii() else len(text.encode("utf-16-le", "surrogatepass")) // 2


def encode(source, tokens):
    """[tokens] as the integers of an LSP SemanticTokens answer: relative positions in UTF-16 units."""
    lines = source.split("\n")
    data = []
    last_line = last_char = 0
    for line, char, length, kind, modifiers in tokens:
        text = lines[line]
        if not text.isascii():
            length = utf16(text[char:char + length])
            char = utf16(text[:char])
        if line != last_line:
            last_char = 0
        data += (line - last_line, char - last_char, length, TOKEN_TYPES.index(kind), modifiers)
        last_line, last_char = line, char
    return data


# ---------------------------------------------------------------------------------------------- folding

BRACKETED = (ast.Call, ast.List, ast.Tuple, ast.Set, ast.Dict, ast.ListComp, ast.SetComp, ast.DictComp, ast.GeneratorExp)


def folds(source, tree):
    """The foldable regions of [source] as (start line, start char, end line, end char, kind).

    Lines are 0-based and chars are UTF-16 units. At most one region starts on a line. Kind is "comment" for a
    docstring and "region" otherwise.
    """
    lines = source.split("\n")
    regions = {}

    def add(start, start_char, end, end_char, kind="region"):
        if end > start:
            regions.setdefault(start, (start, start_char, end, end_char, kind))

    def width(line):
        return utf16(lines[line].rstrip("\r"))

    def block(statements):
        if not statements:
            return
        first = statements[0]
        top = min([first.lineno] + [d.lineno for d in getattr(first, "decorator_list", [])]) - 1
        header = top - 1
        while header >= 0 and (not lines[header].strip() or lines[header].lstrip().startswith("#")):
            header -= 1
        # A body on its header's own line has nothing to fold.
        if header < 0 or not lines[top][: _byte_to_char(lines[top], first.col_offset)].isspace():
            return
        end = statements[-1].end_lineno - 1
        add(header, width(header), end, width(end))

    nodes = list(ast.walk(tree))
    for node in nodes:
        if not isinstance(node, (ast.Module, ast.Lambda, ast.IfExp, ast.Expression)):
            block(node.body if isinstance(getattr(node, "body", None), list) else None)
        if isinstance(node, ast.Match):
            end = node.end_lineno - 1
            add(node.subject.end_lineno - 1, width(node.subject.end_lineno - 1), end, width(end))
        for branch in ("orelse", "finalbody"):
            statements = getattr(node, branch, None)
            if not isinstance(statements, list) or not statements:
                continue
            line = lines[statements[0].lineno - 1].lstrip()
            if not (isinstance(statements[0], ast.If) and line.startswith("elif")):
                block(statements)
    for node in nodes:
        if isinstance(node, (ast.Module, ast.ClassDef, *FUNCTIONS)) and node.body:
            doc = node.body[0]
            if isinstance(doc, ast.Expr) and isinstance(doc.value, ast.Constant) and isinstance(doc.value.value, str):
                end = doc.end_lineno - 1
                add(doc.lineno - 1, width(doc.lineno - 1), end, max(width(end) - 3, 0), "comment")
        if isinstance(node, BRACKETED):
            start = (node.func.end_lineno if isinstance(node, ast.Call) else node.lineno) - 1
            end = node.end_lineno - 1
            if end > start:
                closing = lines[end][: _byte_to_char(lines[end], node.end_col_offset)]
                bare = not closing.endswith((")", "]", "}"))
                add(start, width(start), end, utf16(closing) - (0 if bare else 1))
    imports(tree.body, add, width)
    return [regions[start] for start in sorted(regions)]


def _byte_to_char(line, column):
    return column if line.isascii() else len(line.encode()[:column].decode(errors="ignore"))


MIN_IMPORTS = 3


def imports(body, add, width):
    run = []
    for node in [*body, None]:
        if isinstance(node, (ast.Import, ast.ImportFrom)):
            run.append(node)
            continue
        if len(run) >= MIN_IMPORTS:
            start, end = run[0].lineno - 1, run[-1].end_lineno - 1
            add(start, width(start), end, width(end))
        run = []
