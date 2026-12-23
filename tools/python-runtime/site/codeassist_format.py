"""Formats a Python source with Black, set up by the project's own pyproject.toml.

Run as a program: the source on stdin, the formatted source on stdout. Arguments: the file's path, then
optionally a first and a last line (1-based, inclusive) to format only those. Exits 2 with a one-line reason on
stderr when the source cannot be formatted.
"""
import sys


def mode_for(path):
    import black
    from black.files import find_pyproject_toml, parse_pyproject_toml

    config = {}
    pyproject = find_pyproject_toml((path,))
    if pyproject:
        config = parse_pyproject_toml(pyproject)
    versions = config.get("target_version") or []
    if isinstance(versions, str):
        versions = [versions]
    return black.Mode(
        target_versions={v if isinstance(v, black.TargetVersion) else black.TargetVersion[v.upper()] for v in versions},
        line_length=int(config.get("line_length", black.DEFAULT_LINE_LENGTH)),
        string_normalization=not config.get("skip_string_normalization", False),
        magic_trailing_comma=not config.get("skip_magic_trailing_comma", False),
        skip_source_first_line=bool(config.get("skip_source_first_line", False)),
        preview=bool(config.get("preview", False)),
        unstable=bool(config.get("unstable", False)),
    )


def format_source(source, path, lines=None):
    import black

    crlf = "\r\n" in source
    formatted = black.format_str(source.replace("\r\n", "\n"), mode=mode_for(path), lines=[lines] if lines else ())
    return formatted.replace("\n", "\r\n") if crlf else formatted


def main(arguments):
    source = sys.stdin.buffer.read().decode("utf-8")
    lines = (int(arguments[1]), int(arguments[2])) if len(arguments) == 3 else None
    try:
        formatted = format_source(source, arguments[0], lines)
    except Exception as err:
        print(" ".join(str(err).split()) or type(err).__name__, file=sys.stderr)
        return 2
    sys.stdout.buffer.write(formatted.encode("utf-8"))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
