package dev.codeassist.python.language.imports

import dev.codeassist.python.project.pip.PythonPackages
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.platform.log.Logger
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * The names an undefined name can be imported from: the stdlib and the installed packages of the module
 * where the name is used.
 *
 * The stdlib index is written by codeassist_index.py when the SDK is built. A module's package index is written
 * by the same script, run over its staged packages whenever a staged copy has none ([PACKAGE_INDEX], see
 * [PythonPackageInstaller]).
 *
 * The stdlib index is read on first use. A module's package index is reread when its file's modification time
 * changes. A missing or unreadable file contributes no names.
 */
internal class PythonNameIndex(
    private val sdk: PythonSdk,
    private val log: Logger,
) {

    /** `from module import name`, or `import module` when [isModule] is true and the name is the module itself. */
    class Import(val module: String, val isModule: Boolean)

    private val stdlib: Map<String, List<Import>> by lazy {
        if (sdk.prepare() is PythonSdk.Status.Ready) {
            read(sdk.sitePackages.resolve(PACKAGE_INDEX))
        } else {
            emptyMap()
        }
    }

    private class Cached(
        val modified: Long,
        val entries: Map<String, List<Import>>,
    )

    /** Each package index by path, reloaded when its file changes. */
    private val packages = ConcurrentHashMap<Path, Cached>()

    /** The stdlib imports for [name], then those of the packages installed for the module at [moduleDir]. */
    fun candidates(name: String, moduleDir: Path): List<Import> {
        // The lease keeps the generation's index on disk while it is read. Without one, cleanup may delete it mid-read.
        val lease = PythonPackages.acquire(sdk.home, moduleDir)
        val stagedDir = lease?.path ?: PythonPackages.stagedDir(sdk.home, moduleDir)

        val fromPackages = try {
            packageIndex(stagedDir)[name].orEmpty()
        } finally {
            lease?.close()
        }

        val fromStdlib = stdlib[name].orEmpty()

        // Was android.util.Log.d("CsPython", ...): invisible under this plugin's own logcat tag namespace and
        // outside the host's log routing/levels - the rest of the plugin logs through the host Logger instead
        // (e.g. PythonLanguageServer.logPackageState()), so this did too.
        log.debug(
            "candidates $name: module=$moduleDir staged=$stagedDir indexExists=${Files.isRegularFile(stagedDir.resolve(PACKAGE_INDEX))} stdlib=${fromStdlib.size} packages=${fromPackages.size}",
        )

        return fromStdlib + fromPackages
    }

    private fun packageIndex(stagedDir: Path): Map<String, List<Import>> {
        val file = stagedDir.resolve(PACKAGE_INDEX)
        val modified = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrNull()
            ?: return emptyMap()

        packages[file]?.let {
            if (it.modified == modified) return it.entries
        }

        val entries = read(file)

        // Entries for generations that were deleted are dropped, so the cache holds at most the live generations.
        packages.keys.removeIf { !Files.isRegularFile(it) }
        packages[file] = Cached(modified, entries)

        return entries
    }

    private fun read(file: Path): Map<String, List<Import>> {
        if (!Files.isRegularFile(file)) return emptyMap()

        val map = HashMap<String, MutableList<Import>>()

        try {
            Files.newBufferedReader(file, Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    // Each line is name<TAB>kind:module, where kind is "from" or "import".
                    val (name, entry) = line.split('\t', limit = 2).takeIf { it.size == 2 } ?: continue
                    val (kind, module) = entry.split(':', limit = 2).takeIf { it.size == 2 } ?: continue

                    map.getOrPut(name) { mutableListOf() }.add(Import(module, kind == "import"))
                }
            }
        } catch (e: IOException) {
            return emptyMap()
        }

        return map
    }

    companion object {
        /** The file name of an index, inside a staged packages folder or [PythonSdk.sitePackages] alike. */
        const val PACKAGE_INDEX = "codeassist_index.txt"
    }
}

