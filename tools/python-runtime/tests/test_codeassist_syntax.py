"""Tests for codeassist_syntax: highlighting, folding and the repair of half-typed sources."""
import textwrap
import unittest

import codeassist_syntax as cs


def tokens(source):
    """{(line, text): (type, modifiers)} for [source], the first one on a line winning."""
    source = textwrap.dedent(source)
    lines = source.split("\n")
    found = {}
    for line, char, length, kind, modifiers in cs.highlight(source, cs.tolerant_tree(source)):
        found.setdefault((line, lines[line][char:char + length]), (kind, modifiers))
    return found


def kinds(source):
    return {key: kind for key, (kind, _) in tokens(source).items()}


def fold_lines(source):
    source = textwrap.dedent(source)
    return [(a, c) for a, _, c, _, _ in cs.folds(source, cs.tolerant_tree(source))]


class HighlightTests(unittest.TestCase):
    def test_functions_parameters_and_calls(self):
        got = tokens("async def load(path, *rest, n=1):\n    return path + n\nload(1, n=2)\n")
        self.assertEqual(got[0, "load"], ("function", cs.DECLARATION | cs.ASYNC))
        self.assertEqual(got[0, "rest"], ("parameter", cs.DECLARATION))
        self.assertEqual(got[1, "path"][0], "parameter")
        self.assertEqual(got[2, "load"], ("function", 0))
        self.assertEqual(got[2, "n"][0], "parameter")

    def test_class_members(self):
        got = kinds("""\
            class Box(Base):
                LIMIT = 3
                size: int = 0
                def grow(self):
                    self.size += Box.LIMIT
                    self.grow()
            """)
        self.assertEqual(got[0, "Box"], "class")
        self.assertEqual(got[1, "LIMIT"], "macro")
        self.assertEqual(got[2, "size"], "property")
        self.assertEqual(got[2, "int"], "class")
        self.assertEqual(got[3, "grow"], "method")
        self.assertEqual(got[4, "self"], "parameter")
        self.assertEqual(got[4, "size"], "property")
        self.assertEqual(got[5, "grow"], "method")

    def test_class_names_are_not_visible_in_methods(self):
        got = kinds("class A:\n    def f(self): pass\n    def g(self):\n        return f\n")
        self.assertEqual(got[3, "f"], "variable")

    def test_enum(self):
        got = kinds("from enum import Enum\nclass Color(Enum):\n    RED = 1\n    blue = 2\n")
        self.assertEqual(got[1, "Color"], "enum")
        self.assertEqual(got[2, "RED"], "enumMember")
        self.assertEqual(got[3, "blue"], "enumMember")

    def test_imports(self):
        got = kinds("import os.path as p, sys\nfrom a.b import Thing, run, helpers, MAX\nrun()\nhelpers.x\np.join(sys)\n")
        self.assertEqual([got[0, n] for n in ("os", "path", "p", "sys")], ["namespace"] * 4)
        self.assertEqual([got[1, n] for n in ("a", "b", "helpers")], ["namespace"] * 3)
        self.assertEqual(got[1, "Thing"], "class")
        self.assertEqual(got[1, "run"], "function")
        self.assertEqual(got[1, "MAX"], "macro")
        self.assertEqual(got[4, "join"], "method")

    def test_module_with_a_fallback_stays_a_module(self):
        got = kinds("try:\n    import json\nexcept ImportError as err:\n    json = None\n    print(err)\n")
        self.assertEqual(got[3, "json"], "namespace")
        self.assertEqual(got[2, "err"], "variable")
        self.assertEqual(got[2, "ImportError"], "class")
        self.assertEqual(got[4, "print"], "function")

    def test_decorators(self):
        got = kinds("@app.route('/')\n@staticmethod\ndef f(): pass\n")
        self.assertEqual([got[0, "app"], got[0, "route"], got[1, "staticmethod"]], ["decorator"] * 3)
        self.assertEqual(got[2, "f"], "function")

    def test_imported_decorator_is_a_function(self):
        self.assertEqual(kinds("from dataclasses import dataclass\n@dataclass\nclass A: pass\n")[0, "dataclass"], "function")

    def test_type_parameters_and_soft_keywords(self):
        got = kinds("type Pair[T] = tuple[T, T]\ndef f[U](a: U) -> U: return a\nmatch x:\n    case [a, *b]: pass\n")
        self.assertEqual(got[0, "type"], "keyword")
        self.assertEqual(got[0, "T"], "typeParameter")
        self.assertEqual(got[1, "U"], "typeParameter")
        self.assertEqual(got[2, "match"], "keyword")
        self.assertEqual(got[3, "case"], "keyword")

    def test_global_statement(self):
        got = kinds("import cache\ndef f():\n    global cache\n    cache = 1\n")
        self.assertEqual(got[3, "cache"], "namespace")

    def test_positions_after_an_emoji_are_utf16(self):
        source = 'x = "\U0001F600"; name = 1\n'
        data = cs.encode(source, cs.highlight(source, cs.tolerant_tree(source)))
        # The emoji is one character, two UTF-16 units and four UTF-8 bytes.
        self.assertEqual(data[5:8], [0, source.index("name") + 1, 4])

    def test_tokens_never_overlap(self):
        with open(cs.__file__, encoding="utf-8") as file:
            source = file.read()
        end = (0, 0)
        for line, char, length, _, _ in cs.highlight(source, cs.tolerant_tree(source)):
            self.assertGreaterEqual((line, char), end)
            end = (line, char + length)

    def test_long_expression_does_not_overflow(self):
        source = "x = " + "+".join(["a"] * 900) + "\n"
        self.assertEqual(len(cs.highlight(source, cs.tolerant_tree(source))), 901)


class RepairTests(unittest.TestCase):
    def errors(self, source):
        tree, errors = cs.repair(source)
        self.assertIsNotNone(tree)
        return [(line, message) for line, _, message in errors]

    def test_new_syntax_is_not_an_error(self):
        for source in (
            "type X = int\n",
            "try:\n    pass\nexcept A, B:\n    pass\n",
            'x = t"a{1}"\n',
            "def f[T](a: T) -> T: return a\n",
        ):
            self.assertEqual(self.errors(source), [], source)

    def test_header_without_a_body_keeps_what_follows(self):
        source = "def a():\n\ndef b(x):\n    return x\ny = 1\n"
        self.assertEqual(len(self.errors(source)), 1)
        self.assertEqual(kinds(source)[2, "b"], "function")

    def test_broken_header_keeps_its_body(self):
        source = "def a(x:\n    y = 1\n    return y\ndef b(): pass\n"
        self.assertEqual(len(self.errors(source)), 1)
        self.assertEqual(kinds(source)[3, "b"], "function")

    def test_try_without_a_handler(self):
        source = "try:\n    a = 1\nb = 2\ndef c(): pass\n"
        self.assertEqual(len(self.errors(source)), 1)
        self.assertEqual(kinds(source)[3, "c"], "function")

    def test_half_typed_attribute(self):
        source = "import os\nos.\nprint(os)\n"
        self.assertEqual(len(self.errors(source)), 1)
        self.assertEqual(kinds(source)[2, "print"], "function")

    def test_many_errors_stop_early(self):
        tree, errors = cs.repair("x = = 1\n" * 500)
        self.assertIsNone(tree)
        self.assertLessEqual(len(errors), cs.MAX_REPAIRS)


class FoldTests(unittest.TestCase):
    def test_blocks_and_branches(self):
        got = fold_lines("""\
            def f(
                a,
            ):
                if a:
                    b = 1
                elif c:
                    d = 2
                else:
                    e = 3
            """)
        self.assertEqual(got, [(2, 8), (3, 4), (5, 6), (7, 8)])

    def test_try_and_decorated_first_statement(self):
        got = fold_lines("""\
            class A:
                @property
                def f(self):
                    try:
                        pass
                    except ValueError:
                        pass
                    finally:
                        pass
            """)
        self.assertEqual(got, [(0, 8), (2, 8), (3, 4), (5, 6), (7, 8)])

    def test_docstring_literal_and_imports(self):
        source = 'import a\nimport b\nimport c\ndef f():\n    """One.\n\n    Two.\n    """\n    x = [\n        1,\n    ]\n'
        got = cs.folds(source, cs.tolerant_tree(source))
        self.assertEqual([(a, c, k) for a, _, c, _, k in got],
                         [(0, 2, "region"), (3, 10, "region"), (4, 7, "comment"), (8, 10, "region")])
        # What stays visible after a folded region is its closing delimiter.
        self.assertEqual(source.split("\n")[7][got[2][3]:], '"""')
        self.assertEqual(source.split("\n")[10][got[3][3]:], "]")

    def test_one_line_bodies_do_not_fold(self):
        self.assertEqual(fold_lines("if a: b = 1\nfor x in y: pass\n"), [])
