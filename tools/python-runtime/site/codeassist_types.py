"""Checks a project's types with mypy and writes one problem per line.

Run in the project's folder. Argument: the folder for mypy's cache. Each line is
severity TAB path TAB line TAB column TAB code TAB message, with a 1-based line and column, 0 when unknown.
Exits 0 when the types agree, 1 when there are problems and 2, with the reason on stderr, when mypy cannot run.
"""
import configparser
import json
import os
import re
import sys
import tomllib

# Without settings of its own, a project gets checks that suit unannotated code and packages without stubs.
DEFAULTS = [
    "--check-untyped-defs",
    "--ignore-missing-imports",
    "--namespace-packages",
    "--explicit-package-bases",
    "--exclude", r"(^|/)(venv|env|build|dist)/",
]


def settings(folder="."):
    """The project's own mypy settings, or None when it has none."""
    for name in ("mypy.ini", ".mypy.ini", "setup.cfg"):
        parser = configparser.ConfigParser(interpolation=None)
        try:
            parser.read(os.path.join(folder, name), encoding="utf-8")
        except (configparser.Error, UnicodeDecodeError):
            continue
        if parser.has_section("mypy"):
            return dict(parser["mypy"])
    try:
        with open(os.path.join(folder, "pyproject.toml"), "rb") as file:
            return tomllib.load(file).get("tool", {}).get("mypy")
    except (OSError, ValueError):
        return None


# An error that stops mypy, such as a syntax error, is plain text even when JSON is asked for.
PLAIN = re.compile(r"(?P<file>.+?):(?P<line>\d+)(?::(?P<column>\d+))?: error: (?P<message>.*?)(?:  \[(?P<code>[\w-]+)\])?$")


def problems(output):
    lines = []
    for line in output.splitlines():
        try:
            found = json.loads(line)
        except ValueError:
            plain = PLAIN.match(line)
            if plain is None:
                continue
            found = {**plain.groupdict(), "severity": "error", "line": int(plain["line"])}
            found["column"] = int(plain["column"] or 0) - 1
        # mypy counts columns from 0 and gives -1 when it has none.
        message = " ".join(filter(None, (found["message"], found.get("hint")))).split()
        lines.append("\t".join((
            found["severity"], os.path.abspath(found["file"]), str(max(found["line"], 0)), str(found["column"] + 1),
            found.get("code") or "", " ".join(message),
        )))
    return lines


def check(cache):
    from mypy import api

    own = settings()
    arguments = ["--output", "json", "--no-error-summary", "--cache-dir", cache]
    if own is None:
        arguments += DEFAULTS
    if not own or not any(own.get(key) for key in ("files", "packages", "modules")):
        arguments.append(".")
    output, errors, status = api.run(arguments)
    return problems(output), errors.strip(), status


def main(arguments):
    found, errors, status = check(arguments[0])
    for line in found:
        print(line)
    if errors:
        print(errors, file=sys.stderr)
    return 1 if found else status


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
