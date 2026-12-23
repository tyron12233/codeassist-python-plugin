package dev.codeassist.python.project

import dev.codeassist.python.language.PythonVersionSpec
import dev.codeassist.python.project.pip.ManifestSource
import dev.codeassist.python.project.pip.PythonManifestTool
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.model.BuildSystemId
import dev.ide.model.sync.Detection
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
 * succeeds, with a warning, so the project opens either way. The sync also warns when
 * `requires-python` does not admit the bundled version ([PythonVersionSpec]).
 *
 * The model takes only the project's name from the file. Its dependencies stay there, the one place they are declared
 * and installed from. The IDE owns the model ([ModelOwnership.IDE]), so an edit to the file needs no new sync.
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
        val declaredName = withContext(Dispatchers.IO) {
            readName(pyproject, notes)
        }

        val name = declaredName ?: (root.fileName?.toString() ?: "python-project")
        val module = ExternalModule(
            name = name,
            dirRelPath = ".",
            typeId = PythonModuleType.ID,
        )
        val model = ExternalProjectModel(
            name = name,
            buildSystemId = id,
            modules = listOf(module),
        )

        return SyncOutcome(model, notes)
    }

    /**
     * `[project].name`, or null when there is none. Adds a warning to [notes] for what the plugin cannot use.
     * Blocks on the bundled interpreter; call only from [Dispatchers.IO].
     */
    private fun readName(
        pyproject: Path,
        notes: MutableList<SyncMessage>,
    ): String? {
        val status = sdk.prepare()
        if (status !is PythonSdk.Status.Ready) {
            notes += SyncMessage(
                SyncSeverity.WARNING,
                "The Python interpreter is not ready yet, so pyproject.toml could not be read this sync.",
            )
            return null
        }

        val metadata = PythonManifestTool.readProject(sdk, pyproject)
        val source = PythonManifestTool.read(sdk, pyproject)
        if (source is ManifestSource.Refused) {
            notes += SyncMessage(SyncSeverity.WARNING, "pyproject.toml: ${source.reason}")
        }

        val requiresPython = metadata.requiresPython
        if (requiresPython != null && !PythonVersionSpec.satisfies(requiresPython, status.version)) {
            notes += SyncMessage(
                SyncSeverity.WARNING,
                "pyproject.toml declares requires-python = \"$requiresPython\", but the bundled interpreter " +
                    "is ${status.version}.",
            )
        }

        return metadata.name
    }

    companion object {
        const val ID = "python-pyproject"
        const val PYPROJECT_FILE = "pyproject.toml"
    }
}

