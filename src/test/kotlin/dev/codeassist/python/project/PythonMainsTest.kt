package dev.codeassist.python.project

import dev.codeassist.python.language.entry.PythonMains
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** [PythonMains] walks the real filesystem, so these use a throwaway module directory per test ([TempDir]). */
class PythonMainsTest {

    private fun write(dir: Path, relative: String, text: String) {
        val file = dir.resolve(relative)
        Files.createDirectories(file.parent)
        Files.write(file, text.toByteArray())
    }

    @Test
    fun `candidates lists only files with a module-level guard, in path order`(@TempDir dir: Path) {
        write(dir, "a.py", "print('no guard')\n")
        write(dir, "b.py", "if __name__ == '__main__':\n    pass\n")
        write(dir, "sub/c.py", "if __name__ == '__main__':\n    pass\n")

        val candidates = PythonMains.candidates(dir).map { dir.relativize(it).toString() }
        assertEquals(listOf("b.py", "sub/c.py"), candidates)
    }

    @Test
    fun `files under skipped folders are never offered, guard or not`(@TempDir dir: Path) {
        write(dir, "venv/lib/d.py", "if __name__ == '__main__':\n    pass\n")
        write(dir, "__pycache__/e.py", "if __name__ == '__main__':\n    pass\n")
        write(dir, ".hidden/f.py", "if __name__ == '__main__':\n    pass\n")

        assertTrue(PythonMains.candidates(dir).isEmpty())
    }

    @Test
    fun `testFiles matches the unittest-discover naming, not any guard`(@TempDir dir: Path) {
        write(dir, "test_things.py", "import unittest\n")
        write(dir, "testthings.py", "import unittest\n")
        write(dir, "things_test.py", "import unittest\n") // suffix form is not what `unittest discover` finds
        write(dir, "main.py", "if __name__ == '__main__':\n    pass\n")

        val tests = PythonMains.testFiles(dir).map { it.fileName.toString() }
        assertEquals(listOf("test_things.py", "testthings.py"), tests)
    }

    @Test
    fun `entry prefers the configured override, then main py, then the first guarded file`(@TempDir dir: Path) {
        write(dir, "main.py", "print('no guard needed here')\n")
        write(dir, "app.py", "if __name__ == '__main__':\n    pass\n")

        // main.py wins even without a guard, once it exists.
        assertEquals(dir.resolve("main.py"), PythonMains.entry(dir, override = null))

        // An override beats main.py.
        assertEquals(dir.resolve("app.py"), PythonMains.entry(dir, override = "app.py"))

        // A non-existent override is ignored, falling back through the same priority.
        assertEquals(dir.resolve("main.py"), PythonMains.entry(dir, override = "missing.py"))
    }

    @Test
    fun `entry falls back to the first guarded file when there is no main py`(@TempDir dir: Path) {
        write(dir, "z.py", "print('nope')\n")
        write(dir, "a.py", "if __name__ == '__main__':\n    pass\n")

        assertEquals(dir.resolve("a.py"), PythonMains.entry(dir, override = null))
    }

    @Test
    fun `entry is null for a module with nothing runnable`(@TempDir dir: Path) {
        write(dir, "lib.py", "def helper(): pass\n")
        assertNull(PythonMains.entry(dir, override = null))
    }

    @Test
    fun `scripts are files that call something, without a guard, and not tests or tool files`(@TempDir dir: Path) {
        write(dir, "app.py", "print(1)\n")
        write(dir, "guarded.py", "print(1)\nif __name__ == '__main__':\n    pass\n")
        write(dir, "library.py", "def f():\n    print(1)\n")
        write(dir, "setup.py", "setup()\n")
        write(dir, "test_app.py", "print(1)\n")
        write(dir, "app_test.py", "print(1)\n")

        assertEquals(listOf(dir.resolve("app.py")), PythonMains.scripts(dir))
        assertEquals(dir.resolve("guarded.py"), PythonMains.entry(dir, override = null))
    }

    @Test
    fun `entry falls back to a script when no file has a guard`(@TempDir dir: Path) {
        write(dir, "app.py", "print(1)\n")
        write(dir, "library.py", "X = 1\n")

        assertEquals(dir.resolve("app.py"), PythonMains.entry(dir, override = null))
    }
}
