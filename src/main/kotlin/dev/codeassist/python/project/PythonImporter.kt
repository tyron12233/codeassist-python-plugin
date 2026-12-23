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
 * Opens a folder with a `pyproject.toml` as a Python project: one module, rooted where the file is.
 *
 * The file is read by the bundled interpreter ([PythonManifestTool]). When that is not possible the sync still
 * succeeds, with a warning and an empty facet, so the project opens either way. The sync also warns when
 * `requires-python` does not admit the bundled version ([PythonVersionSpec]).
 *
 * The IDE owns the model ([ModelOwnership.IDE]): the packages come from the manifest itself, not from the model,
 * so a project does not have to be synced again after every edit.
 */
internal class PythonImporter(
    private val sdk: PythonSdk,
) : ProjectImporter {

    override val id: BuildSystemId = BuildSystemId(ID)

    override val displayName: String = "pyproject.toml"

    override val ownership: ModelOwnership = ModelOwnership.IDE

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
                    "is ${status.version}.",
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

