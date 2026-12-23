# CodeAssist Python plugin

Python for [CodeAssist](https://github.com/tyron12233/CodeAssist), shipped as its own Android app. Install it next to
CodeAssist and the IDE picks it up (Plugins > Get plugins lists the released builds). It needs CodeAssist 3.51.0 or
later, on a 64-bit device.

Written by **themoon** ([@ItIsMeYourMoon](https://github.com/ItIsMeYourMoon)), and maintained here together with the
CodeAssist project.

## What it does

- Runs scripts with CPython 3.14, included in the app. Input, output and the exit code are in the Run console.
- Completion, parameter help and navigation from Jedi; errors and warnings from pyflakes as you type.
- Highlighting that tells classes, functions, parameters, constants and modules apart, and folding of blocks, docstrings,
  imports and long literals. Both keep working while a line is half typed.
- **Reformat code** formats with Black, using the `[tool.black]` settings of the project's `pyproject.toml`.
- **Check types** in the Run menu checks the project with mypy and lists what it finds under Problems. A project's own
  mypy settings are used when it has any.
- **Python console** in the Run menu is an interactive interpreter with the project's files and packages.
- Runs unittest and pytest tests from the gutter, with results in the Tests tab. pytest is used when the project has it
  installed.
- Installs packages from PyPI into the project, declared in `pyproject.toml` (or `requirements.txt`). **Python packages**
  in the command palette lists, adds, updates and removes them. A quick fix adds the package of an import that has none.
- Opens an existing folder that has a `pyproject.toml`.

## Packages with compiled code

pip installs wheels only, since a device has no compiler. A package written in Python always works. One with compiled
code needs a wheel for Android, which few projects publish yet, so this repository builds some: numpy, pandas, Pillow,
matplotlib, contourpy and kiwisolver. pip finds them by itself. See [tools/python-wheels](tools/python-wheels).

Android's Python has no `curses`, `readline` or working `multiprocessing`.

## Build

```
tools/python-runtime/fetch-python-android.sh
./gradlew assembleDebug
```

The first command stages the interpreter and the bundled tools; see [tools/python-runtime](tools/python-runtime).
Without it the APK still builds and installs, and reports that it has no Python for the device.

It compiles against the CodeAssist plugin SPI, which [JitPack](https://jitpack.io/#tyron12233/CodeAssist) builds from a
CodeAssist release tag (`codeassistSpi` in `gradle/libs.versions.toml`).

Tests: `./gradlew testDebugUnitTest` for the plugin, and for the Python modules it bundles:

```
cd tools/python-runtime/tests
PYTHONPATH=../site:../build/out/assets/common/lib/python3.14/site-packages python3.14 -m unittest
```

## Release

Publishing a GitHub release tagged `v<version>` runs the workflow in `.github/workflows`, which builds a signed APK per
ABI and attaches it to that release. The version is in `src/main/res/raw/codeassist_plugin.toml` and `build.gradle.kts`.

## License

GPL-3.0, like CodeAssist; see [LICENSE](LICENSE). The Python runtime, the bundled tools and the wheels keep their own
licenses, which are included with each of them.
