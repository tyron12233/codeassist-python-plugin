# Android wheels

Wheels for packages that publish none for Android, built from their unmodified PyPI sources with
[cibuildwheel](https://cibuildwheel.pypa.io). `packages.txt` pins the versions.

They are assets of this repository's `wheels-cp314` release. `docs/simple` is the index that lists them, served by GitHub
Pages and passed to pip next to PyPI (`WHEEL_INDEX` in `PythonSdk.kt`). When a project starts to publish its own Android
wheels, pip takes the newer version from there.

## Building

```
../python-runtime/fetch-python-android.sh
export ANDROID_HOME=...            # with NDK 27.3.13750724
for abi in arm64-v8a x86_64; do
  ./build-deps.sh $abi             # the libraries inside Pillow
  for name in $(grep -o '^[a-z][^ ]*' packages.txt); do ./build-wheel.sh $name $abi; done
done
```

## Publishing

Upload first, so the index never lists a file that is not there:

```
gh release create wheels-cp314 --prerelease --title "Android wheels for Python 3.14"   # once
gh release upload wheels-cp314 build/out/*.whl
./make-index.py
```

Then commit `docs/simple`. A published wheel is never replaced: its hash is in the index and in lock files. Rebuild under a
[build number](https://packaging.python.org/specifications/binary-distribution-format/) instead.
