# The bundled Python

`fetch-python-android.sh` stages what the APK carries under `build/out`:

- **CPython**: python.org's own Android build, for arm64-v8a and x86_64. python.org publishes no 32-bit build.
- **`launcher/`**: a small executable that starts it. python.org's build is a library without one.
- **`requirements.txt`**: the tools the plugin runs (pip, the Jedi language server, pyflakes, Black, mypy, tzdata), pinned with
  hashes. All are pure Python, so one copy serves every ABI.
- **`site/`**: this plugin's own modules, which read and edit `pyproject.toml`, check open files, index importable names
  and run tests.

## Updating CPython

1. Set `VERSION` in the script, and `VERSION` in `PythonSdk.kt`.
2. Download both tarballs from `https://www.python.org/ftp/python/<version>/` with their `.sigstore` files and verify each.
   The release manager's identity for a series is listed at <https://www.python.org/downloads/metadata/sigstore/>.

   ```
   sigstore verify identity --bundle python-<version>-aarch64-linux-android.tar.gz.sigstore \
     --cert-identity hugo@python.org --cert-oidc-issuer https://github.com/login/oauth \
     python-<version>-aarch64-linux-android.tar.gz
   ```
3. Put the SHA-256 of the verified files in the script.

A new series (3.15) also needs new wheels: a wheel for `cp314` does not install on it.

## Updating the tools

Edit `requirements.in`, then:

```
uv pip compile --universal --generate-hashes --python-version 3.14 requirements.in -o requirements.txt
```
