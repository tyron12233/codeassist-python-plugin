#!/usr/bin/env bash
# Builds the static libraries Pillow links into itself (JPEG, FreeType, WebP; zlib is Android's own) under
# build/deps/<abi>:   build-deps.sh [abi]
#
# Needs curl, cmake, and ANDROID_HOME with the NDK below.
set -euo pipefail
cd "$(dirname "$0")"
here="$PWD"
abi="${1:-arm64-v8a}"
: "${ANDROID_HOME:?set ANDROID_HOME}"
NDK="$ANDROID_HOME/ndk/27.3.13750724"
API=24

case "$abi" in
  arm64-v8a) triple=aarch64-linux-android ;;
  x86_64) triple=x86_64-linux-android ;;
  *) echo "unsupported ABI $abi" >&2; exit 1 ;;
esac
prefix="$here/build/deps/$abi"
src="$here/build/deps-src/$abi"
rm -rf "$prefix" "$src"
mkdir -p "$prefix/include" "$prefix/lib" "$src" build/dl build/log
sha() { if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

# library <name> <version> <sha256> <url> [cmake options]
library() {
  local file="$here/build/dl/$1-$2.tar.gz"
  if [[ ! -f "$file" ]]; then
    curl -fsSL -o "$file.part.$abi" "$4"
    mv "$file.part.$abi" "$file"
  fi
  [[ "$(sha "$file")" == "$3" ]] || { echo "checksum mismatch: $file $(sha "$file")" >&2; exit 1; }
  mkdir -p "$src/$1"
  tar xzf "$file" -C "$src/$1" --strip-components=1
  {
    cmake -S "$src/$1" -B "$src/$1/out" -G "Unix Makefiles" \
      -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$abi" -DANDROID_PLATFORM=$API \
      -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
      -DCMAKE_INSTALL_PREFIX="$prefix" "${@:5}"
    cmake --build "$src/$1/out" -j4
    cmake --install "$src/$1/out"
  } > "$here/build/log/$abi-$1.log" 2>&1 || { echo "FAILED $1, see build/log/$abi-$1.log" >&2; exit 1; }
  # Linked into Pillow, so its wheel has to carry their terms (build-wheel.sh adds them).
  mkdir -p "$prefix/licenses"
  local terms
  for terms in LICENSE.md LICENSE.TXT docs/FTL.TXT COPYING PATENTS; do
    [[ ! -f "$src/$1/$terms" ]] || cp "$src/$1/$terms" "$prefix/licenses/$1-$(basename "$terms")"
  done
  echo "built $1 $2 for $abi"
}

library libjpeg-turbo 3.1.2 8f0012234b464ce50890c490f18194f913a7b1f4e6a03d6644179fa0f867d0cf \
  https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/3.1.2/libjpeg-turbo-3.1.2.tar.gz \
  -DENABLE_SHARED=OFF -DWITH_TURBOJPEG=OFF
library freetype 2.14.1 174d9e53402e1bf9ec7277e22ec199ba3e55a6be2c0740cb18c0ee9850fc8c34 \
  https://download.savannah.gnu.org/releases/freetype/freetype-2.14.1.tar.gz \
  -DFT_DISABLE_HARFBUZZ=ON -DFT_DISABLE_BROTLI=ON -DFT_DISABLE_PNG=ON -DFT_DISABLE_BZIP2=ON -DFT_DISABLE_ZLIB=ON
library libwebp 1.6.0 93a852c2b3efafee3723efd4636de855b46f9fe1efddd607e1f42f60fc8f2136 \
  https://github.com/webmproject/libwebp/archive/refs/tags/v1.6.0.tar.gz \
  -DWEBP_BUILD_ANIM_UTILS=OFF -DWEBP_BUILD_CWEBP=OFF -DWEBP_BUILD_DWEBP=OFF -DWEBP_BUILD_GIF2WEBP=OFF \
  -DWEBP_BUILD_IMG2WEBP=OFF -DWEBP_BUILD_VWEBP=OFF -DWEBP_BUILD_WEBPINFO=OFF -DWEBP_BUILD_WEBPMUX=OFF \
  -DWEBP_BUILD_EXTRAS=OFF

# Pillow asks for libwebp alone, and a static libwebp needs libsharpyuv with it.
ar="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-ar | head -1)"
(cd "$prefix/lib" && mv libwebp.a libwebp-only.a \
  && printf 'create libwebp.a\naddlib libwebp-only.a\naddlib libsharpyuv.a\nsave\nend\n' | "$ar" -M)

# zlib is in the NDK's sysroot, which Pillow's setup does not search.
sysroot="$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/sysroot/usr | head -1)"
cp "$sysroot"/include/{zlib,zconf}.h "$prefix/include/"
cp "$sysroot/lib/$triple/$API/libz.so" "$prefix/lib/"
