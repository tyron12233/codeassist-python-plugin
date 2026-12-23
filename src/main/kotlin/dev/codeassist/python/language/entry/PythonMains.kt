package dev.codeassist.python.language.entry

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.extension

/**
 * Finds runnable `.py` files in a module directory using [PythonEntryScan], mirroring the C# plugin's
 * `CsMains` (same cache shape, same "does the Run picker need one row per file" question) — simplified
 * because Python's entry unit is a file, not a class name string.
 *
 * Results are cached per file by modified time + size, so the Run picker and editor gutter don't rescan
 * unchanged files.
 */
internal object PythonMains {

    private class Cached(
        val modified: Long,
        val size: Long,
        val hasEntry: Boolean,
    )

    private val cache = ConcurrentHashMap<Path, Cached>()

    /** A directory's listing from [sourcesOf], and when it was taken. */
    private class Listing(
        val atMillis: Long,
        val files: List<Path>,
    )

    private val listings = ConcurrentHashMap<Path, Listing>()

    /**
     * Every `.py` file under [dir], in subpackages too, sorted by path. Hidden folders and virtual-environment,
     * cache and dependency folders are skipped, so only the project's own sources are listed.
     *
     * The walk itself is cached per [dir] for [LISTING_TTL_MS]: [candidates] and [testFiles] are called from
     * the gutter providers, which reruns on every edit to a file that itself has a guard/is a test file — without this,
     * every keystroke in such a file re-walks the whole module tree from scratch, even though the file list
     * changes only when files are added or removed, not on every edit. A new or deleted file is picked up
     * within the TTL; [scanned]'s own per-file cache still reflects content edits immediately either way.
     */
    private fun sourcesOf(dir: Path): List<Path> {
        val now = System.currentTimeMillis()
        listings[dir]?.let {
            if (now - it.atMillis < LISTING_TTL_MS) return it.files
        }

        val files = runCatching {
            Files.walk(dir, MAX_DEPTH).use { stream ->
                stream.filter {
                    Files.isRegularFile(it) &&
                    it.extension == "py" &&
                    !inSkippedFolder(dir, it)
                }
                .sorted(compareBy { it.toString() })
                .iterator().asSequence().toList()
            }
        }.getOrDefault(emptyList())

        listings[dir] = Listing(now, files)
        return files
    }

    /** Whether [file] sits under a hidden or skipped folder, relative to [dir]. */
    private fun inSkippedFolder(dir: Path, file: Path): Boolean =
    dir.relativize(file).parent?.any { part ->
        val name = part.toString()
        name.startsWith(".") || name in SKIPPED_FOLDERS
    } ?: false

    /** How many folders below the module folder are searched for sources. */
    private const val MAX_DEPTH = 8

    /** How long a directory listing from [sourcesOf] is reused before re-walking the module tree. */
    private const val LISTING_TTL_MS = 2_000L

    private val SKIPPED_FOLDERS = setOf(
        "__pycache__",
        "venv",
        "site-packages",
        "node_modules",
        "build",
    )

    /** Every `.py` file in [dir] with a module-level entry point — see [PythonEntryScan] — in file-name order. */
    fun candidates(dir: Path): List<Path> = sourcesOf(dir).filter { scanned(it) }

    /** Every test file in [dir], by the names its test runner looks for. */
    fun testFiles(dir: Path, pytest: Boolean = false): List<Path> =
        sourcesOf(dir).filter { isTestFile(it, pytest) }

    /** Whether [file] is named like a test file: `test*.py`, and with [pytest] also `*_test.py`. */
    fun isTestFile(file: Path, pytest: Boolean = false): Boolean {
        val name = file.fileName.toString()
        return name.endsWith(".py") && (name.startsWith("test") || (pytest && name.endsWith("_test.py")))
    }

    /**
     * The file the module's own Run row executes, or null when there is none.
     *
     * Priority: [override] (Module Settings > Run, a path relative to [dir]), then `main.py` if present —
     * even without an entry point, since the original fixed-`main.py` behavior relied on nothing else — then
     * the first file with one (see [PythonEntryScan]).
     */
    fun entry(dir: Path, override: String?): Path? {
        override?.let {
            val resolved = dir.resolve(it)
            if (Files.isRegularFile(resolved)) return resolved
        }

        val main = dir.resolve("main.py")
        if (Files.isRegularFile(main)) return main

        return candidates(dir).firstOrNull()
    }

    private fun scanned(file: Path): Boolean {
        val modified = runCatching {
            Files.getLastModifiedTime(file).toMillis()
        }.getOrNull() ?: return false

        val size = runCatching {
            Files.size(file)
        }.getOrNull() ?: return false

        cache[file]?.let {
            if (it.modified == modified && it.size == size) return it.hasEntry
        }

        val text = runCatching {
            String(Files.readAllBytes(file), Charsets.UTF_8)
        }.getOrDefault("")

        val hasEntry = runCatching {
            PythonEntryScan.hasEntry(text)
        }.getOrDefault(false)

        cache[file] = Cached(modified, size, hasEntry)
        return hasEntry
    }
}
