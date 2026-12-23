package dev.codeassist.python.language.entry

import java.nio.file.Files
import java.nio.file.Path

/**
 * Finds the runnable parts of a test file: each `unittest.TestCase` class and each `test*` method directly
 * inside one. Text-based, like [PythonEntryScan]: the plugin has no Python parser on the device.
 *
 * A class is a test class when its bases name `TestCase` (or a subclass of it, such as
 * `IsolatedAsyncioTestCase`), when a base is another test class in the same file, or when a base is imported
 * with `from <module> import <name>` from a module in the project and is a test class there. Imports are read
 * from the file's own text, so the SDK's stdlib name index is not used. A relative import (`from .base import X`)
 * is not followed, and neither is a multi-line import written in parentheses across lines.
 *
 * A method may be `async def`, not just `def` - needed for `IsolatedAsyncioTestCase`, whose test methods are
 * routinely coroutines.
 */
internal object PythonTestScan {

    /**
     * A test target: a class ([method] null), one of its methods, or a pytest function ([cls] empty). [offset] is
     * where its `class` or `def` starts.
     */
    class Target(val cls: String, val method: String?, val offset: Int) {
        /** `Class`, `Class.method` or `function`. */
        val name: String get() = listOfNotNull(cls.ifEmpty { null }, method).joinToString(".")
        val isClass: Boolean get() = method == null
    }

    /** One imported name: the module it comes from and its name in that module. */
    private class Imported(val module: String, val original: String)

    private val CLASS = Regex("""(?m)^class\s+(\w+)\s*(?:\(([^)]*)\))?\s*:""")
    private val METHOD = Regex("""(?m)^ {4}(?:async\s+)?def\s+(test\w*)\s*\(""")
    private val FUNCTION = Regex("""(?m)^(?:async\s+)?def\s+(test\w*)\s*\(""")
    private val FROM_IMPORT = Regex("""(?m)^from\s+([\w.]+)\s+import\s+(.+)$""")

    /** Maximum number of files to follow when resolving imported base classes. */
    private const val MAX_IMPORT_DEPTH = 4

    /**
     * Returns every test class and test method in [text], in file order. [moduleDir] allows a base class imported
     * from another project module to count too; without it, only same-file bases are followed. [pytest] adds what
     * only pytest runs: top-level `test*` functions and plain `Test*` classes.
     */
    fun targets(text: String, moduleDir: Path? = null, pytest: Boolean = false): List<Target> {
        val classes = CLASS.findAll(text).toList()
        val imports = importsOf(text)
        val testNames = testClassNames(classes) { base ->
            moduleDir != null && importedTest(base, imports, moduleDir, MAX_IMPORT_DEPTH)
        } + if (pytest) classes.map { it.groupValues[1] }.filter { it.startsWith("Test") } else emptyList()

        val out = mutableListOf<Target>()
        for (cls in classes) {
            if (cls.groupValues[1] in testNames) {
                out += Target(cls.groupValues[1], null, cls.range.first)
            }
        }

        for (method in METHOD.findAll(text)) {
            // A method belongs to the last top-level class before it and counts only when that class is a test class.
            val owner = classes.lastOrNull { it.range.first < method.range.first } ?: continue
            if (owner.groupValues[1] !in testNames) continue

            out += Target(owner.groupValues[1], method.groupValues[1], method.range.first)
        }

        if (pytest) {
            for (function in FUNCTION.findAll(text)) out += Target("", function.groupValues[1], function.range.first)
        }

        return out.sortedBy { it.offset }
    }

    /**
     * Finds test class names: classes with a base ending in `TestCase`, a base that is already a test class,
     * or a base accepted by [externalTest]. Repeats until no more classes are added, following subclass chains.
     */
    private fun testClassNames(
        classes: List<MatchResult>,
        externalTest: (String) -> Boolean
    ): Set<String> {
        val bases = classes.associate { it.groupValues[1] to baseNames(it.groupValues[2]) }
        val names = mutableSetOf<String>()

        var changed = true
        while (changed) {
            changed = false
            for ((name, parents) in bases) {
                if (
                    name !in names &&
                    parents.any { it.endsWith("TestCase") || it in names || externalTest(it) }
                ) {
                    names += name
                    changed = true
                }
            }
        }

        return names
    }

    /** Checks whether [local] is a test class imported from a project module, following at most [depth] files. */
    private fun importedTest(
        local: String,
        imports: Map<String, Imported>,
        moduleDir: Path,
        depth: Int
    ): Boolean {
        if (depth == 0) return false

        val imported = imports[local] ?: return false
        if (imported.original.endsWith("TestCase")) return true
        if (imported.module.startsWith(".")) return false

        val file = locate(moduleDir, imported.module) ?: return false
        val text = readText(file)
        val classes = CLASS.findAll(text).toList()
        val fileImports = importsOf(text)
        val names = testClassNames(classes) { base ->
            importedTest(base, fileImports, moduleDir, depth - 1)
        }

        return imported.original in names
    }

    /** Finds the project file for a dotted [module] under [moduleDir]: `a/b.py` or `a/b/__init__.py`. */
    private fun locate(moduleDir: Path, module: String): Path? {
        val relative = module.replace('.', '/')
        return listOf(
            moduleDir.resolve("$relative.py"),
            moduleDir.resolve("$relative/__init__.py")
        ).firstOrNull { Files.isRegularFile(it) }
    }

    /** Reads `from <module> import <name> [as <alias>]` entries, keyed by their local names in this file. */
    private fun importsOf(text: String): Map<String, Imported> {
        val out = mutableMapOf<String, Imported>()

        for (match in FROM_IMPORT.findAll(text)) {
            val module = match.groupValues[1]
            val names = match.groupValues[2].trim().removeSurrounding("(", ")")

            for (entry in names.split(',')) {
                val parts = entry.trim().split(Regex("""\s+as\s+"""))
                val original = parts[0].trim()
                if (original.isEmpty() || original == "*") continue

                val local = parts.getOrNull(1)?.trim() ?: original
                out[local] = Imported(module, original)
            }
        }

        return out
    }

    private fun readText(file: Path): String =
        runCatching { String(Files.readAllBytes(file), Charsets.UTF_8) }.getOrDefault("")

    /**
     * Extracts base class names from a class header, reducing dotted names to their final part and
     * dropping keyword arguments such as `metaclass=`.
     */
    private fun baseNames(header: String): List<String> =
        header.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && '=' !in it }
            .map { it.substringAfterLast('.') }
}

