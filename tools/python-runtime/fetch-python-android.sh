#!/usr/bin/env bash
# Stages the Python that runs on the device under build/out:
#
#   jniLibs/<abi>/      libpythonlaunch.so (built here from launcher/), libpython3.14.so and the libraries it loads
#   assets/common/      the standard library, the bundled tools (requirements.txt) and site/, the same for every ABI
#   assets/<abi>/       that ABI's extension modules and build description
#
# CPython is python.org's own Android build, checked against the pinned SHA-256 below (taken from the files after
# verifying their sigstore signatures; README.md has the command).
#
# Needs: curl, tar, rsync, uv, and an Android NDK (ANDROID_NDK_HOME, or the newest under $ANDROID_HOME/ndk).
# ABIS="arm64-v8a" stages one ABI only.
set -euo pipefail
cd "$(dirname "$0")"

VERSION=3.14.11
SERIES=3.14
MIN_SDK=26
ABIS="${ABIS:-arm64-v8a x86_64}"

triple_of() { case "$1" in arm64-v8a) echo aarch64-linux-android ;; x86_64) echo x86_64-linux-android ;; *) echo "no Python for $1" >&2; exit 1 ;; esac; }
sha_of() { case "$1" in
  arm64-v8a) echo 7d4ee7897a964d7045a4f0938d19491583a5e747165d69ad25dfa038189e8ab4 ;;
  x86_64) echo 01b813a6500a0408a5294883dec293ccd8aff1c8a906e4701aa097176c4b0cd0 ;;
esac; }
sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  ANDROID_NDK_HOME="$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/ndk/* 2>/dev/null | sort -V | tail -1)"
fi
CLANG_DIR="$(ls -d "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin | head -1)"

DL=build/dl
OUT=build/out
mkdir -p "$DL"
rm -rf "$OUT" build/src
COMMON="$OUT/assets/common/lib/python$SERIES"
mkdir -p "$COMMON"

# Not part of a phone's Python: CPython's own tests, desktop GUIs, the embedding files, and ensurepip (pip is
# installed below, and a virtual environment has no executable to link to on Android).
EXCLUDES=(--exclude=__pycache__ --exclude=/test --exclude=/idlelib --exclude=/turtledemo --exclude=/turtle.py
  --exclude=/tkinter --exclude=/ensurepip --exclude='/config-*' --exclude=/site-packages
  --exclude=/lib-dynload --exclude='/_sysconfigdata_*' --exclude='/_sysconfig_vars_*' --exclude=/build-details.json)

first=1
for abi in $ABIS; do
  triple="$(triple_of "$abi")"
  tarball="python-$VERSION-$triple.tar.gz"
  if [[ ! -f "$DL/$tarball" ]]; then
    curl -fsSL -o "$DL/$tarball.part" "https://www.python.org/ftp/python/$VERSION/$tarball"
    mv "$DL/$tarball.part" "$DL/$tarball"
  fi
  [[ "$(sha256 "$DL/$tarball")" == "$(sha_of "$abi")" ]] || { echo "checksum mismatch: $tarball" >&2; exit 1; }

  src="build/src/$abi"
  mkdir -p "$src"
  tar xzf "$DL/$tarball" -C "$src"
  prefix="$src/prefix"

  libs="$OUT/jniLibs/$abi"
  mkdir -p "$libs"
  cp "$prefix"/lib/lib{python$SERIES,crypto_python,ssl_python,sqlite3_python}.so "$libs/"
  "$CLANG_DIR/$triple$MIN_SDK-clang" -O2 -fPIE -pie -I"$prefix/include/python$SERIES" launcher/pythonlaunch.c \
    -L"$prefix/lib" "-lpython$SERIES" -Wl,-z,max-page-size=16384 -s -o "$libs/libpythonlaunch.so"

  if [[ $first == 1 ]]; then
    rsync -a "${EXCLUDES[@]}" "$prefix/lib/python$SERIES/" "$COMMON/"
    first=0
  fi

  abi_dir="$OUT/assets/$abi/lib/python$SERIES"
  mkdir -p "$abi_dir"
  rsync -a --exclude='_test*' --exclude='_ctypes_test*' --exclude='_xxtestfuzz*' --exclude='xx*' \
    "$prefix/lib/python$SERIES/lib-dynload" "$abi_dir/"
  cp "$prefix/lib/python$SERIES"/_sysconfigdata_*.py "$prefix/lib/python$SERIES"/_sysconfig_vars_*.json \
    "$prefix/lib/python$SERIES"/build-details.json "$abi_dir/"
done

# The tools the plugin runs. Hash-checked and pure Python: anything platform-specific would serve one ABI only.
SITE="$COMMON/site-packages"
uv venv -q --clear --seed -p "$SERIES" build/venv
build/venv/bin/python -m pip install -q --disable-pip-version-check --no-deps --require-hashes \
  --only-binary=:all: --platform any --python-version "$SERIES" --implementation py --abi none \
  --no-compile --target "$SITE" -r requirements.txt
# mypy brings its compiler and its tests, which checking types does not use.
rm -rf "$SITE/bin" "$SITE/mypyc" "$SITE/mypy/test"
if find "$SITE" -name '*.so' | grep -q .; then echo "a bundled tool is not pure Python" >&2; exit 1; fi

cp site/*.py "$SITE/"
# The standard library's names, for the undefined-name quick fix.
PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=site build/venv/bin/python -m codeassist_index "$COMMON" "$SITE/codeassist_index.txt"

echo "$VERSION" > "$OUT/PYTHON_VERSION"
du -sh "$OUT"/jniLibs/* "$OUT"/assets/*
