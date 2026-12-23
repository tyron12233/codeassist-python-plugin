package dev.codeassist.python.project

import dev.ide.analysis.REANALYSIS
import dev.ide.analysis.Reanalysis
import dev.ide.build.RUN_SETTINGS
import dev.ide.model.Module
import dev.ide.model.Workspace
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/**
 * The entry point the user chose for a module on its Run card in Module Settings, mirroring the C# plugin's
 * `CsWorkspace`/`CsRunConfig` (merged into one file here: Python needs none of `CsWorkspace`'s reanalysis
 * bookkeeping).
 *
 * Asked of the host through `RunSettings` (SPI 3.7.0) once a workspace has been seen — the plugin does not
 * receive one at `register()` time, only through [dev.ide.lang.CompilationContextProvider.contextFor], which
 * is why [PythonContextProvider] exists purely to catch it. A host older than 3.7.0, or before a workspace has
 * been seen, falls back to the IDE's own `<project>/.platform/settings.properties`, key
 * `module.pythonEntry.<module id>` — the same file (and the same fallback shape) the C# plugin reads, under
 * its own key.
 */
internal object PythonRunSettings {

    @Volatile
    private var entryPoints: ((Module) -> String?)? = null

    @Volatile
    private var reanalysis: Reanalysis? = null

    /** Finds and remembers the workspace's `RunSettings` and `Reanalysis` services, once, the first time a workspace is seen. */
    fun remember(workspace: Workspace) {
        if (entryPoints == null) {
            entryPoints = runCatching {
                val settings = workspace.service(RUN_SETTINGS)
                val lookup: (Module) -> String? = { module -> settings.entryPoint(module) }
                lookup
            }.getOrNull()
        }

        if (reanalysis == null) {
            reanalysis = runCatching {
                workspace.service(REANALYSIS)
            }.getOrNull()
        }
    }

    /**
     * Requests another analysis pass for all open files. Used after a `requirements.txt` install: the source
     * files have not changed, but names that were unresolved may now exist (for diagnostics providers like
     * `PythonPyflakesProvider` — NOT for the already-running language server, which does not re-read its
     * sys.path; see `PythonLanguageServer`'s doc comment). A no-op until a workspace has been seen, or on a
     * host older than SPI 3.5.0.
     */
    fun reanalyzeOpenFiles() {
        runCatching {
            reanalysis?.reanalyzeOpenFiles()
        }
    }

    /** The configured entry point for [module] — a path relative to [moduleDir] — or null when none is set. */
    fun entryPoint(module: Module, moduleDir: Path): String? {
        val fromWorkspace = entryPoints
            ?.let { runCatching { it(module) }.getOrNull() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        return fromWorkspace ?: propertyOverride("module.pythonEntry.${module.id.value}", moduleDir)
    }

    /** The working directory for [module]'s runs — a path relative to [moduleDir] — or null for the module folder. */
    fun workingDir(module: Module, moduleDir: Path): String? =
        propertyOverride("module.pythonWorkingDir.${module.id.value}", moduleDir)

    /**
     * Extra command-line arguments for [module]'s runs, or an empty list when none are set. Stored as one
     * property value, split the same way a shell would: double quotes group an argument containing spaces,
     * a backslash escapes the next character. See [splitArguments].
     */
    fun arguments(module: Module, moduleDir: Path): List<String> =
        propertyOverride("module.pythonArgs.${module.id.value}", moduleDir)
            ?.let(::splitArguments)
            ?: emptyList()

    /** The file fed to [module]'s runs as standard input — a path relative to [moduleDir] — or null for the console. */
    fun stdinFile(module: Module, moduleDir: Path): String? =
        propertyOverride("module.pythonStdin.${module.id.value}", moduleDir)

    /** Maximum number of parent directories searched for `.platform`. */
    private const val LEVELS = 6

    private fun propertyOverride(key: String, moduleDir: Path): String? {
        var dir: Path? = moduleDir.toAbsolutePath().normalize()

        repeat(LEVELS) {
            val current = dir ?: return null
            val file = current.resolve(".platform/settings.properties")

            if (Files.isRegularFile(file)) {
                return runCatching {
                    Properties()
                        .apply { Files.newBufferedReader(file).use { load(it) } }
                        .getProperty(key)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                }.getOrNull()
            }

            dir = current.parent
        }

        return null
    }

    /** Splits a one-line argument string the way a shell would: "a b" is one argument, \" escapes a quote. */
    private fun splitArguments(value: String): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var sawToken = false
        var i = 0

        while (i < value.length) {
            val c = value[i]

            when {
                c == '\\' && i + 1 < value.length -> {
                    current.append(value[i + 1])
                    i++
                }

                c == '"' -> {
                    inQuotes = !inQuotes
                    sawToken = true
                }

                c.isWhitespace() && !inQuotes -> {
                    if (sawToken) {
                        out += current.toString()
                        current.clear()
                        sawToken = false
                    }
                }

                else -> {
                    current.append(c)
                    sawToken = true
                }
            }

            i++
        }

        if (sawToken) out += current.toString()
        return out
    }
}

