#!/usr/bin/env bash
# Builds one package's Android wheel with cibuildwheel:   build-wheel.sh <package> [abi]
#
# packages.txt pins each package's source and says how it is built. Wheels land in build/out, which is also where a
# later package finds the ones it needs to build against. Run ../python-runtime/fetch-python-android.sh and
# build-deps.sh first. Needs uv, cmake, a JDK, and ANDROID_HOME with NDK
# 27.3.13750724 (cibuildwheel installs it when $ANDROID_HOME/cmdline-tools is there).
set -euo pipefail
cd "$(dirname "$0")"
here="$PWD"
name="$1"
abi="${2:-arm64-v8a}"
: "${ANDROID_HOME:?set ANDROID_HOME}"

read -r _ version sha256 kind settings < <(grep "^$name " packages.txt) || { echo "$name is not in packages.txt" >&2; exit 1; }
sha() { if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

mkdir -p build/dl build/out build/log "build/src/$abi"
sdist="build/dl/$name-$version.tar.gz"
if [[ ! -f "$sdist" ]]; then
  url="$(curl -fsSL "https://pypi.org/pypi/$name/$version/json" | python3 -c 'import json,sys; print(next(u["url"] for u in json.load(sys.stdin)["urls"] if u["packagetype"] == "sdist"))')"
  curl -fsSL -o "$sdist.part" "$url" && mv "$sdist.part" "$sdist"
fi
[[ "$(sha "$sdist")" == "$sha256" ]] || { echo "checksum mismatch: $sdist" >&2; exit 1; }
src="$here/build/src/$abi/$name"
rm -rf "$src" && mkdir -p "$src"
tar xzf "$sdist" -C "$src" --strip-components=1

export CIBW_ARCHS="${abi//-/_}"
export CIBW_BUILD="cp314-android_$CIBW_ARCHS"
export CIBW_TEST_SKIP='*' CIBW_BEFORE_ALL='' CIBW_BEFORE_BUILD='' CIBW_ENABLE='' CIBW_SKIP=''
export MAKEFLAGS=-j4 CMAKE_BUILD_PARALLEL_LEVEL=4
export PIP_FIND_LINKS="$here/build/out"

deps="$here/build/deps/$abi"
case "$kind" in
  meson)
    work="$here/build/cross/$abi-$name"
    mkdir -p "$work"
    install -m 755 cc-wrapper.sh "$work/android-cc"
    install -m 755 cc-wrapper.sh "$work/android-cxx"
    # An Android extension module has to name libpython itself; meson leaves it out.
    link="['-L$here/../python-runtime/build/src/$abi/prefix/lib', '-lpython3.14', '-lm', '-Wl,-z,max-page-size=16384', '-Wl,--no-undefined']"
    cat > "$work/android.ini" <<INI
[binaries]
c = '$work/android-cc'
cpp = '$work/android-cxx'

[properties]
longdouble_format = 'IEEE_QUAD_LE'

[built-in options]
c_link_args = $link
cpp_link_args = $link
INI
    export CIBW_CONFIG_SETTINGS="setup-args=--cross-file=$work/android.ini $settings" ;;
  setuptools)
    if [[ "$name" == pillow ]]; then
      for terms in "$deps"/licenses/*; do
        printf '\n\n===== %s =====\n\n' "$(basename "$terms")"
        cat "$terms"
      done >> "$src/LICENSE"
    fi
    export CIBW_ENVIRONMENT="JPEG_ROOT=$deps ZLIB_ROOT=$deps FREETYPE_ROOT=$deps WEBP_ROOT=$deps"
    export CIBW_CONFIG_SETTINGS="$settings" ;;
esac

log="$here/build/log/$abi-$name.log"
start=$SECONDS
if uvx -q --python 3.14 "cibuildwheel==4.4.0" --platform android --output-dir build/out "$src" > "$log" 2>&1; then
  python3 clean-wheel.py "build/out/$name-$version-"*"_$CIBW_ARCHS.whl" "$here" "$ANDROID_HOME" "${TMPDIR:-/tmp}" "$HOME"
  echo "built $name $version for $abi in $((SECONDS - start))s"
else
  echo "FAILED $name $version for $abi after $((SECONDS - start))s, see $log" >&2
  exit 1
fi
