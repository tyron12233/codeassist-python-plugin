// The `python` command. python.org's Android build ships libpython only, for apps that embed it; the plugin runs
// Python as a child process, so it needs an executable. Named lib*.so because Android extracts only such files
// from an installed APK, and only the extracted copies may be executed.
#include <Python.h>

int main(int argc, char **argv) {
    return Py_BytesMain(argc, argv);
}
