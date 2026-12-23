"""Writes the name index that the undefined-name quick fix reads.

Run with the packaged interpreter, either over the stdlib at SDK build time or over a folder of installed packages:
    libpythonlaunch.so -m codeassist_index <stdlib or packages dir> <output file>

Each output line is name<TAB>kind:module. The kind is "from" when the name is defined in the module, so the
import is "from module import name". It is "import" when the name is the module itself, so the import is
"import name". Sources are parsed with ast and never imported.

A package's names include what its __init__.py re-exports, including through star imports from its private
submodules, so `Path` is offered from `pathlib`. Private modules are never offered, since an import of them
would be wrong.
"""
import ast
import os
import sys

SKIP_DIRS = {"test", "idlelib", "turtledemo", "ensurepip", "site-packages", "dist-packages", "lib2to3", "__pycache__"}
SKIP_MODULES = {"antigravity", "this", "winreg", "msvcrt", "_winapi", "winsound", "nt", "_msi"}


def module_of(root, path):
    parts = os.path.relpath(path, root)[: -len(".py")].split(os.sep)
    if parts[-1] == "__init__":
        parts.pop()
    return ".".join(parts)


def module_path(root, module):
    base = os.path.join(root, *module.split("."))
    for candidate in (base + ".py", os.path.join(base, "__init__.py")):
        if os.path.isfile(candidate):
            return candidate
    return None


def parse(path):
    try:
        with open(path, encoding="utf-8") as source:
            return ast.parse(source.read(), path)
    except (OSError, SyntaxError, UnicodeDecodeError, ValueError):
        return None


def top_statements(body):
    # Module-level statements, including those inside top-level try, if and with blocks, as in collections.
    for node in body:
        yield node
        if isinstance(node, ast.Try):
            yield from top_statements(node.body)
            for handler in node.handlers:
                yield from top_statements(handler.body)
            yield from top_statements(node.orelse)
        elif isinstance(node, ast.If):
            yield from top_statements(node.body)
            yield from top_statements(node.orelse)
        elif isinstance(node, ast.With):
            yield from top_statements(node.body)


def defined_names(tree):
    names = set()
    for node in top_statements(tree.body):
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            names.add(node.name)
        elif isinstance(node, ast.Assign):
            names.update(target.id for target in node.targets if isinstance(target, ast.Name))
        elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
            names.add(node.target.id)
    return names


def star_names(root, module):
    # The names a star import brings in: the module's __all__ when it has one, else its public names.
    path = module_path(root, module)
    tree = parse(path) if path else None
    if tree is None:
        return set()
    for node in tree.body:
        if (
            isinstance(node, ast.Assign)
            and any(isinstance(t, ast.Name) and t.id == "__all__" for t in node.targets)
            and isinstance(node.value, (ast.List, ast.Tuple))
        ):
            return {e.value for e in node.value.elts if isinstance(e, ast.Constant) and isinstance(e.value, str)}
    return {name for name in defined_names(tree) if not name.startswith("_")}


def imported_module(package, node):
    # The absolute name of what a "from" import names, for an __init__.py of [package].
    if node.level:
        return ".".join(package.split(".") + ([node.module] if node.module else []))
    return node.module or ""


def names_of(root, module, tree, is_package):
    names = defined_names(tree)
    if is_package:
        # A package exports what its __init__ imports, even when the source is a private module.
        for node in top_statements(tree.body):
            if not isinstance(node, ast.ImportFrom):
                continue
            target = imported_module(module, node)
            if any(alias.name == "*" for alias in node.names):
                names |= star_names(root, target)
            else:
                names |= {alias.asname or alias.name for alias in node.names}
    return names


def entries(root):
    # Built-in modules (compiled into the interpreter: sys, builtins, _thread, ...) have no .py file anywhere
    # under root, so the os.walk below never sees them - "import sys" was never offered, while a real source
    # file like site.py was. sys.builtin_module_names is the only way to find them; it is global to the
    # interpreter, not to root, so this yields the same names whether root is the stdlib or an installed-packages
    # folder, which is harmless (they are genuinely always importable, and main()'s sorted(set(...)) dedupes).
    for name in sorted(sys.builtin_module_names):
        if not name.startswith("_"):
            yield name, f"import:{name}"
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for filename in filenames:
            if not filename.endswith(".py"):
                continue
            path = os.path.join(dirpath, filename)
            module = module_of(root, path)
            parts = module.split(".")
            # A folder such as "foo-1.0" is not importable, so no name under it can be offered.
            if not all(part.isidentifier() for part in parts):
                continue
            if any(part.startswith("_") for part in parts) or parts[0] in SKIP_MODULES:
                continue
            tree = parse(path)
            if tree is None:
                continue
            for name in names_of(root, module, tree, filename == "__init__.py"):
                if not name.startswith("_"):
                    yield name, f"from:{module}"
            if len(parts) == 1:
                yield module, f"import:{module}"


def main(argv):
    if len(argv) != 2:
        print("usage: python -m codeassist_index <dir> <output file>", file=sys.stderr)
        return 2
    root, output = argv
    lines = sorted({f"{name}\t{kind}" for name, kind in entries(root)})
    with open(output, "w", encoding="utf-8") as out:
        out.write("".join(line + "\n" for line in lines))
    print(f"wrote {len(lines)} entries")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
