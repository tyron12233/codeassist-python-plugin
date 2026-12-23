#!/usr/bin/env python3
"""Writes docs/simple, the package index (PEP 503) of the wheels in build/out:   make-index.py [base-url] [out-dir]"""
import hashlib
import html
import pathlib
import re
import sys

HERE = pathlib.Path(__file__).resolve().parent
RELEASE = "https://github.com/tyron12233/codeassist-python-plugin/releases/download/wheels-cp314"


def page(title, links):
    body = "\n".join(f'<a href="{html.escape(url)}">{html.escape(text)}</a><br>' for url, text in links)
    return (f'<!DOCTYPE html>\n<html>\n<head><meta charset="utf-8"><meta name="pypi:repository-version" content="1.0">'
            f"<title>{title}</title></head>\n<body>\n{body}\n</body>\n</html>\n")


def main():
    base = sys.argv[1] if len(sys.argv) > 1 else RELEASE
    out = pathlib.Path(sys.argv[2]) if len(sys.argv) > 2 else HERE.parent.parent / "docs" / "simple"
    projects = {}
    for wheel in sorted((HERE / "build" / "out").glob("*.whl")):
        name = re.sub(r"[-_.]+", "-", wheel.name.split("-")[0]).lower()
        digest = hashlib.sha256(wheel.read_bytes()).hexdigest()
        projects.setdefault(name, []).append((f"{base}/{wheel.name}#sha256={digest}", wheel.name))
    for name, links in projects.items():
        (out / name).mkdir(parents=True, exist_ok=True)
        (out / name / "index.html").write_text(page(name, links))
    (out / "index.html").write_text(page("Android wheels", [(f"{name}/", name) for name in sorted(projects)]))
    print(f"{sum(map(len, projects.values()))} wheels of {len(projects)} projects in {out}")


if __name__ == "__main__":
    main()
