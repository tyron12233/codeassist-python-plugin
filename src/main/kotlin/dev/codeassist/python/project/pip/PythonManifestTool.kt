package dev.codeassist.python.project.pip

import dev.codeassist.python.language.diagnostics.declaredNames
import dev.codeassist.python.sdk.PythonSdk
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * Where a module's packages come from: the dependency list of `pyproject.toml`, the `requirements.txt` fallback,
 * or a refusal to read the file. Kotlin never parses TOML: every read and edit goes through the bundled
 * interpreter's `pyproject_deps` command line (see `pyproject_deps.py`).
 */
internal sealed interface ManifestSource {

    class Dependencies(val lines: List<String>) : ManifestSource {
        val stamp: String get() = PythonPackages.depsStamp(lines)
    }

    /** No `[project].dependencies` array, or no `pyproject.toml` at all: `requirements.txt` decides. */
    object Requirements : ManifestSource

    class Refused(val reason: String) : ManifestSource
}

/** The result of planning an edit to `pyproject.toml` using text held by the caller. Nothing is written by the planner. */
internal sealed interface ManifestPlan {

    class Planned(val text: String) : ManifestPlan

    object Unchanged : ManifestPlan

    class Refused(val reason: String) : ManifestPlan
}

/**
 * `[project].name`, `.version`, and `.requires-python` as read by [PythonManifestTool.readProject].
 * Each field is null when `pyproject.toml` is absent, has no `[project]` table, or does not declare that field.
 */
internal data class ProjectMetadata(
    val name: String?,
    val version: String?,
    val requiresPython: String?
) {
    companion object {
        val EMPTY = ProjectMetadata(null, null, null)
    }
}

/** The result of [PythonManifestTool.add]: whether the file on disk was actually changed. */
internal sealed interface AddOutcome {

    /** Written; the full dependency list afterward, in the same shape as `read`'s `ok` status. */
    class Added(val dependencies: List<String>) : AddOutcome

    /** The requirement was already declared exactly as given; nothing was written. */
    object Unchanged : AddOutcome

    class Refused(val reason: String) : AddOutcome
}

/**
 * The interpreter-side reader and editor of `pyproject.toml`. Calls block on a process: run them on `Dispatchers.IO`,
 * never from `QuickFixProvider.fixes()`, which is not suspend.
 */
internal object PythonManifestTool {

    /** The declared names last read per module folder, with the file stamp they were read at. */
    private class Declared(val stamp: String, val names: Set<String>?)

    private val declared = ConcurrentHashMap<String, Declared>()

    /** Reads `[project].dependencies` from [pyproject]. A missing file is [ManifestSource.Requirements]. */
    fun read(sdk: PythonSdk, pyproject: Path): ManifestSource {
        if (!Files.isRegularFile(pyproject)) return ManifestSource.Requirements

        val json = run(sdk, listOf("read", pyproject.toString()), stdin = null)
        ?: return ManifestSource.Refused("could not read pyproject.toml with the interpreter")

        return when (json.optString("status")) {
            "ok" -> {
                val array = json.getJSONArray("dependencies")
                ManifestSource.Dependencies(List(array.length()) { array.getString(it) })
            }
            "absent" -> ManifestSource.Requirements
            "refused" -> ManifestSource.Refused(
                "pyproject.toml: ${json.optString("reason", "cannot be read")}"
            )
            else -> ManifestSource.Refused(
                "pyproject.toml could not be read: ${json.optString("reason", "no answer from the interpreter")}"
            )
        }
    }

    /**
     * Reads `[project].name`, `.version`, and `.requires-python` from [pyproject]. A missing file, a missing
     * `[project]` table, or a refused (malformed) read all return [ProjectMetadata.EMPTY] rather than throwing.
     * A project importer treats "no metadata yet" the same as "not declared": it still has a module to create.
     */
    fun readProject(sdk: PythonSdk, pyproject: Path): ProjectMetadata {
        if (!Files.isRegularFile(pyproject)) return ProjectMetadata.EMPTY

        val json = run(sdk, listOf("project", pyproject.toString()), stdin = null)
        ?: return ProjectMetadata.EMPTY
        if (json.optString("status") != "ok") return ProjectMetadata.EMPTY

        return ProjectMetadata(
            name = json.opt("name") as? String,
            version = json.opt("version") as? String,
            requiresPython = json.opt("requires_python") as? String,
        )
    }

    /**
     * Adds [requirement] to [pyproject]'s `[project].dependencies` and writes the file (`pyproject_deps add`).
     * See the command's own documentation for the verification it performs: it provides the same safety as
     * [plan], but decides and writes after reading the file fresh from disk.
     *
     * Use this for the file-tree "Add Python Dependency" action, which has no live editor buffer to protect.
     * Use [plan] instead when the caller already holds the text (an open tab).
     *
     * Refuses (does not write) when `pyproject.toml` has no `[project].dependencies` array to add to, when the
     * same package is already declared under a different specifier, or when the file can't be read or parsed safely.
     */
    fun add(sdk: PythonSdk, pyproject: Path, requirement: String): AddOutcome {
        val input = JSONObject().put("requirement", requirement).toString()
        val json = run(sdk, listOf("add", pyproject.toString()), stdin = input)
        ?: return AddOutcome.Refused("could not run the interpreter")

        return when (json.optString("status")) {
            "added" -> {
                val array = json.optJSONArray("dependencies")
                AddOutcome.Added(
                    if (array != null) List(array.length()) { array.getString(it) } else emptyList()
                )
            }
            "unchanged" -> AddOutcome.Unchanged
            else -> AddOutcome.Refused(json.optString("reason", "could not add the dependency"))
        }
    }

    /**
     * Plans adding [requirement] to the `pyproject.toml` text [text] that the editor holds. Writes nothing:
     * the caller applies [ManifestPlan.Planned] through a WorkspaceEdit, so the framework owns the write.
     */
    fun plan(sdk: PythonSdk, requirement: String, text: String): ManifestPlan {
        val input = JSONObject().put("requirement", requirement).put("text", text).toString()
        val json = run(sdk, listOf("plan"), stdin = input)
        ?: return ManifestPlan.Refused("could not run the interpreter")

        return when (json.optString("status")) {
            "planned" -> ManifestPlan.Planned(json.getString("text"))
            "unchanged" -> ManifestPlan.Unchanged
            else -> ManifestPlan.Refused(json.optString("reason", "refused"))
        }
    }

    /**
     * Re-reads the declared names of [moduleDir] when its `pyproject.toml` changes, keeping [cachedDeclared] current.
     * Call on `Dispatchers.IO`, from the diagnostics pass. An unchanged file costs no process.
     */
    fun refreshDeclared(sdk: PythonSdk, moduleDir: Path) {
        val key = key(moduleDir)
        val pyproject = PythonPackages.pyprojectFile(moduleDir)

        if (!Files.isRegularFile(pyproject)) {
            declared.remove(key)
            return
        }

        val stamp = "${Files.getLastModifiedTime(pyproject).toMillis()} ${Files.size(pyproject)}"
        if (declared[key]?.stamp == stamp) return

        val names = when (val source = read(sdk, pyproject)) {
            is ManifestSource.Dependencies -> declaredNames(source.lines.joinToString("\n"))

            // The fallback: the names come from requirements.txt, read directly.
            ManifestSource.Requirements -> declaredNames(readRequirements(moduleDir))

            is ManifestSource.Refused -> null
        }

        declared[key] = Declared(stamp, names)
    }

    /**
     * Returns the names declared by [moduleDir]'s `pyproject.toml` at the last [refreshDeclared],
     * or null when unknown. Never runs the interpreter.
     */
    fun cachedDeclared(moduleDir: Path): Set<String>? = declared[key(moduleDir)]?.names

    private fun readRequirements(moduleDir: Path): String {
        val file = PythonPackages.manifestFile(moduleDir)
        return if (Files.isRegularFile(file)) {
            runCatching {
                String(Files.readAllBytes(file), Charsets.UTF_8)
            }.getOrDefault("")
        } else {
            ""
        }
    }

    private fun key(moduleDir: Path): String =
    moduleDir.toAbsolutePath().normalize().toString()

    /** Runs `python -m pyproject_deps <args>` and parses its one-line JSON answer. */
    private fun run(sdk: PythonSdk, args: List<String>, stdin: String?): JSONObject? {
        val launcher = sdk.launcher ?: return null
        var stderrFile: Path? = null

        return try {
            val errorFile = Files.createTempFile("pyproject-deps-", ".stderr")
            stderrFile = errorFile

            val process = ProcessBuilder(
                listOf(launcher.toString(), "-m", "pyproject_deps") + args
            )
            .redirectError(errorFile.toFile())
            .apply { environment().putAll(sdk.environment()) }
            .start()

            process.outputStream.bufferedWriter(Charsets.UTF_8).use {
                it.write(stdin.orEmpty())
            }

            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use {
                it.readText()
            }

            val exitCode = process.waitFor()

            val stderr = String(
                Files.readAllBytes(errorFile),
                Charsets.UTF_8
            ).trim()

            val jsonLine = output.lineSequence()
            .lastOrNull { it.isNotBlank() }

            if (exitCode != 0) {
                return JSONObject()
                .put("status", "refused")
                .put(
                    "reason",
                    buildString {
                        append("pyproject_deps exited with code ")
                        append(exitCode)

                        val details = stderr.ifBlank { output.trim() }
                        if (details.isNotBlank()) {
                            append(": ")
                            append(details.take(4000))
                        }
                    }
                )
            }

            if (jsonLine == null) {
                return JSONObject()
                .put("status", "refused")
                .put(
                    "reason",
                    "pyproject_deps returned no JSON output" +
                    if (stderr.isNotBlank()) ": ${stderr.take(4000)}" else ""
                )
            }

            try {
                JSONObject(jsonLine)
            } catch (e: Exception) {
                JSONObject()
                .put("status", "refused")
                .put(
                    "reason",
                    "pyproject_deps returned invalid JSON: " +
                    (e.message ?: e.javaClass.simpleName)
                )
            }
        } catch (e: Exception) {
            JSONObject()
            .put(
                "status",
                "refused"
            )
            .put(
                "reason",
                "Could not execute pyproject_deps: " +
                (e.message ?: e.javaClass.simpleName)
            )
        } finally {
            stderrFile?.let {
                runCatching { Files.deleteIfExists(it) }
            }
        }
    }

}
