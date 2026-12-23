package dev.codeassist.python.project.pip

import dev.codeassist.python.language.diagnostics.lookupDistribution
import dev.codeassist.python.language.imports.metadataDistributionName
import dev.codeassist.python.language.imports.normalize
import dev.codeassist.python.project.PythonModules
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.model.Module
import dev.ide.platform.ServiceKey
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** What the packages screen shows and does; registered by the engine side, resolved by the screen. */
internal val PYTHON_PACKAGES = ServiceKey<PythonPackagesModel>("dev.codeassist.python.packages")

/** One package of a module. */
internal data class PackageRow(
    val name: String,
    /** As the manifest declares it, or null for a package another one brought along. */
    val requirement: String?,
    /** Null until it is installed. */
    val installed: String?,
)

internal data class ModulePackages(
    val dir: Path,
    /** The file the packages come from. */
    val manifest: Path,
    /** Whether the screen can edit [manifest]. A requirements.txt is edited by hand. */
    val editable: Boolean,
    val rows: List<PackageRow>,
    /** Why the packages are not what the manifest says, or null. */
    val problem: String?,
)

internal class PythonPackagesModel(
    private val sdk: PythonSdk,
    private val installer: PythonPackageInstaller,
) : AutoCloseable {

    /** Edits and installs run here, so leaving the screen does not stop one halfway. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun close() = scope.cancel()

    /** Module folders with an install running. */
    val installing: StateFlow<Set<Path>> get() = installer.running

    fun modules(projectPath: String?): List<Module> =
        PythonModules.all().filter { projectPath == null || Paths.get(it.dir.path).startsWith(projectPath) }

    suspend fun load(dir: Path): ModulePackages = withContext(Dispatchers.IO) {
        val pyproject = PythonPackages.pyprojectFile(dir)
        val source = PythonManifestTool.read(sdk, pyproject)
        val fromRequirements = source is ManifestSource.Requirements && PythonPackages.hasRequirements(dir)
        val declared = when (source) {
            is ManifestSource.Dependencies -> source.lines
            is ManifestSource.Refused -> emptyList()
            ManifestSource.Requirements -> if (fromRequirements) requirementLines(PythonPackages.manifestFile(dir)) else emptyList()
        }
        val problem = (source as? ManifestSource.Refused)?.reason
            ?: installer.failuresFor(dir).takeIf { it.isNotEmpty() }?.joinToString("\n")
        ModulePackages(
            dir = dir,
            manifest = if (fromRequirements) PythonPackages.manifestFile(dir) else pyproject,
            editable = source is ManifestSource.Dependencies,
            rows = packageRows(declared, installedVersions(PythonPackages.stagedDir(sdk.home, dir))),
            problem = problem,
        )
    }

    /** Declares [requirement] and installs. A bare name is pinned to the newest version this device can use. */
    suspend fun add(dir: Path, requirement: String): String? = detached {
        val wanted = requirement.trim()
        val pinned = if (BARE_NAME.matches(wanted)) {
            when (val found = lookupDistribution(sdk, wanted)) {
                is IndexLookup.Found -> "${found.name}==${found.version}"
                IndexLookup.Missing ->
                    return@detached "No version of '$wanted' can be installed here. Check the name and the connection; a " +
                        "package with compiled code also needs a build for Android."
            }
        } else {
            wanted
        }
        edit(dir, PythonManifestTool.Edit.ADD, pinned)
    }

    suspend fun remove(dir: Path, name: String): String? =
        detached { edit(dir, PythonManifestTool.Edit.REMOVE, name) }

    suspend fun update(dir: Path, name: String, version: String): String? =
        detached { edit(dir, PythonManifestTool.Edit.REPLACE, "$name==$version") }

    /** Installs again after a failure, whether or not the manifest changed. */
    suspend fun install(dir: Path): String? =
        detached { installer.install(dir, force = true, notify = false).firstOrNull() }

    /** The newer versions of [dir]'s installed packages, by normalized name. Null when pip could not say. */
    suspend fun updates(dir: Path): Map<String, String>? = withContext(Dispatchers.IO) {
        PythonPackages.acquire(sdk.home, dir)?.use { lease ->
            runCatching {
                val process = sdk.python(
                    "-m", "pip", "list", "--outdated", "--only-binary=:all:", "--format=json",
                    "--path", lease.path.toString(),
                ).redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                if (process.waitFor() == 0) parseOutdated(output) else null
            }.getOrNull()
        }
    }

    private suspend fun <T> detached(block: suspend () -> T): T = scope.async { block() }.await()

    /** Returns what went wrong, or null. The edit stays when only the install failed, and [load] shows why. */
    private suspend fun edit(dir: Path, edit: PythonManifestTool.Edit, requirement: String): String? {
        val outcome = PythonManifestTool.edit(sdk, PythonPackages.pyprojectFile(dir), edit, requirement)
        if (outcome is EditOutcome.Refused) return outcome.reason
        return installer.install(dir, notify = false).firstOrNull()
    }

    private companion object {
        val BARE_NAME = Regex("""[A-Za-z0-9][A-Za-z0-9._-]*""")
    }
}

/** Declared packages first, in the manifest's order, then what they brought along by name. */
internal fun packageRows(declared: List<String>, installed: Map<String, Pair<String, String>>): List<PackageRow> {
    val rows = declared.map { line ->
        val name = line.trim().takeWhile { it.isLetterOrDigit() || it in "._-" }
        val found = installed[normalize(name)]
        PackageRow(found?.first ?: name, line, found?.second)
    }
    val direct = rows.map { normalize(it.name) }.toSet()
    return rows + installed.filterKeys { it !in direct }.values
        .sortedBy { it.first.lowercase() }
        .map { (name, version) -> PackageRow(name, null, version) }
}

/** `pip list --outdated --format=json`: the latest version by normalized name. */
internal fun parseOutdated(json: String): Map<String, String> {
    val packages = JSONArray(json)
    return (0 until packages.length()).map(packages::getJSONObject)
        .associate { normalize(it.getString("name")) to it.getString("latest_version") }
}

/** The name and version of each distribution installed in [dir], by normalized name. */
internal fun installedVersions(dir: Path): Map<String, Pair<String, String>> {
    if (!Files.isDirectory(dir)) return emptyMap()
    val infos = Files.list(dir).use { entries ->
        entries.filter { it.fileName.toString().endsWith(".dist-info") }.iterator().asSequence().toList()
    }
    return infos.mapNotNull { info ->
        val metadata = runCatching { String(Files.readAllBytes(info.resolve("METADATA")), Charsets.UTF_8) }.getOrNull()
            ?: return@mapNotNull null
        val name = metadataDistributionName(metadata) ?: return@mapNotNull null
        val version = metadata.lineSequence().takeWhile(String::isNotBlank)
            .firstOrNull { it.startsWith("Version:") }?.substringAfter(':')?.trim() ?: return@mapNotNull null
        normalize(name) to (name to version)
    }.toMap()
}

/** The package lines of a requirements file; options and included files are not followed. */
private fun requirementLines(file: Path): List<String> =
    runCatching { Files.readAllLines(file, Charsets.UTF_8) }.getOrDefault(emptyList())
        .map { it.substringBefore(" #").trim() }
        .filter { it.isNotEmpty() && it.first().isLetterOrDigit() }
