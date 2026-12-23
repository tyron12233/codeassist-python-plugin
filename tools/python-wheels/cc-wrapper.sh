#!/usr/bin/env bash
# The compiler meson is given (see build-wheel.sh). When cross-compiling, meson can write an rpath option with no
# path, "-Wl,-rpath,", and the linker then takes the next argument, usually a static library, as the path.
args=()
for arg in "$@"; do
  [[ "$arg" == "-Wl,-rpath," ]] || args+=("$arg")
done
case "$(basename "$0")" in
  *cxx*) exec $CXX "${args[@]}" ;;
  *) exec $CC "${args[@]}" ;;
esac
