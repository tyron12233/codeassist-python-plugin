package dev.codeassist.python.project

import dev.codeassist.python.language.PythonVersionSpec
import dev.codeassist.python.project.pip.ManifestSource
import dev.codeassist.python.project.pip.PythonManifestTool
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.model.BuildSystemId
import dev.ide.model.sync.Detection
import dev.ide.model.sync.ExternalFacet
import dev.ide.model.sync.ExternalModule
import dev.ide.model.sync.ExternalProjectModel
import dev.ide.model.sync.ModelOwnership
import dev.ide.model.sync.ProjectImporter
import dev.ide.model.sync.SyncMessage
import dev.ide.model.sync.SyncOutcome
import dev.ide.model.sync.SyncRequest
import dev.ide.model.sync.SyncSeverity
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Opens a Python project by reading `pyproject.toml`, the way `AmperProjectImporter` reads Amper's YAML:
 * the file stays the source of truth and every sync re-derives the `[python]` facet from it
 * ([ModelOwnership.EXTERNAL]). `module.toml` is still what the rest of the project model (source sets, the
 * module itself) is read from — this importer only re-derives the one facet a `pyproject.toml` can speak to.
 *
 * The project directory is also its one module's source root (see [PythonModuleType]'s doc comment), so
 * there is exactly one [ExternalModule] per project, at the project root.
 *
 * Reading `pyproject.toml` always goes through the bundled interpreter ([PythonManifestTool]; Kotlin never
 * parses TOML), so [resolve] needs the interpreter unpacked. When it is not ready, the sync still succeeds
 * with an empty facet (name/version/dependencies/requiresPython all unset) and a warning: a project the IDE
 * cannot yet read the manifest of is still a project the user can open and the interpreter can finish
 * preparing.
 *
 * Also surfaces a sync warning when `[project].requires-python` doesn't admit the bundled interpreter's own
 * version ([PythonVersionSpec]) — the one piece of `pyproject.toml` that has a real pass/fail answer rather
 * than just metadata to display.
 */
internal class PythonImporter(
    private val sdk: PythonSdk,
) : ProjectImporter {

    override val id: BuildSystemId = BuildSystemId(ID)

    override val displayName: String = "pyproject.toml"

    override val ownership: ModelOwnership = ModelOwnership.EXTERNAL

    override fun detect(root: Path): Detection? {
        val pyproject = root.resolve(PYPROJECT_FILE)
        if (!Files.isRegularFile(pyproject)) return null

        // Below Gradle (10) and Amper (15): a pyproject.toml can sit beside a Gradle build for a mixed-language
        // repo's Python tooling config (linters, packaging), and that build system should own the root instead.
        return Detection(
            root.fileName?.toString() ?: "python-project",
            listOf(pyproject),
            confidence = 5,
        )
    }

    override fun syncFiles(): List<String> = listOf(PYPROJECT_FILE)

    // The user edits pyproject.toml by hand, not through a tool that rewrites it on its own schedule — but
    // unlike a Gradle script there is nothing else that would make them tap Sync before the next run: no
    // IDE action re-triggers a build config read. Without this, "add a dependency, hit Run" sees a stale
    // [python] facet until a manual Re-sync. Safe to run before every build: resolve() only reads
    // pyproject.toml and is a no-op when it hasn't changed (isStale() gates it).
    override val syncBeforeBuild: Boolean = true

    override suspend fun resolve(request: SyncRequest): SyncOutcome {
        request.progress.report(-1.0, "Reading pyproject.toml")

        val root = request.root
        val pyproject = root.resolve(PYPROJECT_FILE)
        if (!Files.isRegularFile(pyproject)) {
            return SyncOutcome.failed("No pyproject.toml was found to sync from.")
        }

        val notes = ArrayList<SyncMessage>()
        val facet = withContext(Dispatchers.IO) {
            readFacet(pyproject, notes)
        }

        val name = facet.name ?: (root.fileName?.toString() ?: "python-project")
        val module = ExternalModule(
            name = name,
            dirRelPath = ".",
            typeId = PythonModuleType.ID,
            facets = listOf(
                ExternalFacet(
                    PythonFacetCodec.tomlTable,
                    PythonFacetCodec.encode(facet),
                ),
            ),
        )
        val model = ExternalProjectModel(
            name = name,
            buildSystemId = id,
            modules = listOf(module),
        )

        return SyncOutcome(model, notes)
    }

    /** Blocks on the bundled interpreter; call only from [Dispatchers.IO]. */
    private fun readFacet(
        pyproject: Path,
        notes: MutableList<SyncMessage>,
    ): PythonFacet {
        val status = sdk.prepare()
        if (status !is PythonSdk.Status.Ready) {
            notes += SyncMessage(
                SyncSeverity.WARNING,
                "The Python interpreter is not ready yet, so pyproject.toml could not be read this sync.",
            )
            return PythonFacet()
        }

        val metadata = PythonManifestTool.readProject(sdk, pyproject)
        val dependencies = when (val source = PythonManifestTool.read(sdk, pyproject)) {
            is ManifestSource.Dependencies -> source.lines

            // No [project].dependencies: requirements.txt is the active manifest instead, which this facet
            // (a projection of pyproject.toml alone) leaves empty rather than guessing at.
            ManifestSource.Requirements -> emptyList()

            is ManifestSource.Refused -> {
                notes += SyncMessage(
                    SyncSeverity.WARNING,
                    "pyproject.toml: ${source.reason}",
                )
                emptyList()
            }
        }

        val requiresPython = metadata.requiresPython
        if (requiresPython != null && !PythonVersionSpec.satisfies(requiresPython, status.version)) {
            notes += SyncMessage(
                SyncSeverity.WARNING,
                "pyproject.toml declares requires-python = \"$requiresPython\", but the bundled interpreter " +
                    "is ${status.version} — it does not satisfy that constraint.",
            )
        }

        return PythonFacet(
            name = metadata.name,
            version = metadata.version,
            dependencies = dependencies,
            requiresPython = requiresPython,
        )
    }

    companion object {
        const val ID = "python-pyproject"
        const val PYPROJECT_FILE = "pyproject.toml"
    }
}

