#!/usr/bin/env python3
"""Prepares a built wheel for publishing:   clean-wheel.py <wheel> [local-path...]

- Removes the AARCH64_BTI_PLT entry from the dynamic section of its libraries. The NDK's libc++_shared.so carries it.
  Android 11 and older print a warning about the entry each time the library loads, into the console of the user's
  program; later versions ignore it.
- Blanks every local-path, the build machine's folders, which compilers and build tools write into libraries and
  generated modules. Each becomes slashes of the same length: offsets inside a library do not change,
  and a library search path stays absolute, which the linker insists on.
"""
import base64
import csv
import hashlib
import io
import os
import struct
import sys
import zipfile

EM_AARCH64 = 183
PT_DYNAMIC = 2
DT_NULL = 0
DT_AARCH64_BTI_PLT = 0x70000001
ENTRY = struct.Struct("<QQ")


def without_tag(elf):
    """[elf] without the entry, or None when it has none."""
    if elf[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<H", elf, 18)[0] != EM_AARCH64:
        return None
    phoff = struct.unpack_from("<Q", elf, 32)[0]
    phentsize, phnum = struct.unpack_from("<HH", elf, 54)
    for at in range(phoff, phoff + phentsize * phnum, phentsize):
        if struct.unpack_from("<I", elf, at)[0] != PT_DYNAMIC:
            continue
        start, size = struct.unpack_from("<Q", elf, at + 8)[0], struct.unpack_from("<Q", elf, at + 32)[0]
        entries = [ENTRY.unpack_from(elf, pos) for pos in range(start, start + size, ENTRY.size)]
        kept = [entry for entry in entries if entry[0] != DT_AARCH64_BTI_PLT]
        if len(kept) == len(entries):
            return None
        kept += [(DT_NULL, 0)] * (len(entries) - len(kept))
        return elf[:start] + b"".join(ENTRY.pack(*entry) for entry in kept) + elf[start + size:]
    return None


def without_paths(data, paths):
    for path in paths:
        data = data.replace(path, b"/" * len(path))
    return data


def fix(path, paths):
    with zipfile.ZipFile(path) as wheel:
        files = [(info, wheel.read(info)) for info in wheel.infolist()]
    changed = {}
    for i, (info, data) in enumerate(files):
        fixed = without_paths(data, paths)
        if info.filename.endswith(".so"):
            fixed = without_tag(fixed) or fixed
        if fixed != data:
            files[i] = (info, fixed)
            changed[info.filename] = fixed
    if not changed:
        return []
    for i, (info, data) in enumerate(files):
        if info.filename.endswith(".dist-info/RECORD"):
            rows = list(csv.reader(io.StringIO(data.decode())))
            for row in rows:
                if row[0] in changed:
                    digest = hashlib.sha256(changed[row[0]]).digest()
                    row[1] = "sha256=" + base64.urlsafe_b64encode(digest).rstrip(b"=").decode()
            text = io.StringIO()
            csv.writer(text, lineterminator="\n").writerows(rows)
            files[i] = (info, text.getvalue().encode())
    with zipfile.ZipFile(path + ".part", "w") as wheel:
        for info, data in files:
            wheel.writestr(info, data, compress_type=info.compress_type)
    os.replace(path + ".part", path)
    return list(changed)


if __name__ == "__main__":
    folders = {spelling for folder in sys.argv[2:] for spelling in (folder.rstrip("/"), os.path.realpath(folder))}
    longest_first = sorted((folder.encode() for folder in folders if len(folder) > 1), key=len, reverse=True)
    print(os.path.basename(sys.argv[1]), *(fix(sys.argv[1], longest_first) or ["unchanged"]))
