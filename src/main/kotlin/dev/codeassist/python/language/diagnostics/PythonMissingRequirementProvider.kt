package dev.codeassist.python.language.diagnostics

import dev.codeassist.python.language.imports.DISTRIBUTIONS
import dev.codeassist.python.language.imports.PythonImportScan
import dev.codeassist.python.language.imports.classifyImports
import dev.codeassist.python.language.imports.importOffset
import dev.codeassist.python.language.imports.normalize
import dev.codeassist.python.project.pip.IndexLookup
import dev.codeassist.python.project.pip.ManifestPlan
import dev.codeassist.python.project.pip.ManifestSource
import dev.codeassist.python.project.pip.PythonManifestTool
import dev.codeassist.python.project.pip.PythonPackageManifest
import dev.codeassist.python.project.pip.PythonPackageManifest.PYPROJECT
import dev.codeassist.python.project.pip.PythonPackages
import dev.codeassist.python.project.pip.Resolution
import dev.codeassist.python.project.pip.Verdict
import dev.codeassist.python.project.pip.parseIndexResult
import dev.codeassist.python.project.pip.pipDownloadCommand
import dev.codeassist.python.project.pip.resolveRequirement
import dev.codeassist.python.project.pip.verifiedMessage
import dev.codeassist.python.project.pip.verifyDistribution
import dev.codeassist.python.sdk.PythonSdk
import dev.codeassist.python.sdk.readInstalledDistributions
import dev.ide.analysis.AnalysisTarget
import dev.ide.analysis.AnalyzerId
import dev.ide.analysis.CodeActionKind
import dev.ide.analysis.Diagnostic
import dev.ide.analysis.DiagnosticProvider
import dev.ide.analysis.DiagnosticSource
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.analysis.WorkspaceEdit
import dev.ide.lang.LanguageId
import dev.ide.lang.dom.Severity
import dev.ide.lang.dom.TextRange
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.platform.notify.UserMessages
import dev.ide.platform.notify.info
import dev.ide.platform.notify.warn
import dev.ide.vfs.VirtualFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Flags a third-party import the project does not declare and offers to add it.
 *
 * Tier: per-file. Imports come from the bundled interpreter's `ast` through the check worker's "imports"
 * operation. Comments, docstrings and strings are never imports, and relative imports are never candidates.
 *
 * [classifyImports] then decides for each import:
 * - Standard-library, project-local and declared names are already satisfied.
 * - A distribution identified by installed metadata or the known table is a confirmed missing requirement
 *   and offers [AddRequirement].
 * - Anything else is unidentified, gets a note and no fix, and is never installed based on a guess.
 *
 * No network use occurs during diagnostics. The added line is pinned to the newest version pip reports,
 * so the install following the save downloads that exact version.
 */
internal class PythonMissingRequirementProvider(
    private val sdk: PythonSdk,
    private val stdlib: PythonStdlibModules,
    private val imports: PythonImportScan,
    private val messages: UserMessages? = null,
) : DiagnosticProvider {

    override val id = "python.missing-requirement"
    override val languages = setOf(LanguageId("python"))

    private val analyzer = AnalyzerId("python.missing-requirement")
    private val latestRequest = AtomicLong(0)

    override suspend fun diagnose(target: AnalysisTarget): List<Diagnostic> {
        // Load this for every file, not only files with imports: the quick fix on an undefined name reads it too.
        // Without the stdlib list, a stdlib import would be flagged, so report nothing at all.
        val launcher = sdk.launcher ?: return emptyList()
        val stdlibNames = stdlib.names() ?: return emptyList()
        val text = target.parsed.text().toString()
        target.checkCanceled()

        val moduleDir = Paths.get(target.module.dir.path)

        // Any request, cached or not, supersedes one still waiting in its debounce,
        // so a stale request cannot publish results for old text.
        val request = latestRequest.incrementAndGet()

        // Reads pyproject.toml through the interpreter when it changed. declaredFor() only reads the cache.
        withContext(Dispatchers.IO) {
            PythonManifestTool.refreshDeclared(sdk, moduleDir)
        }
        val declared = declaredFor(moduleDir) ?: return emptyList()

        // Debounce: wait, then drop this request if a newer one arrived during the wait.
        delay(DEBOUNCE_MS)
        if (request != latestRequest.get()) return emptyList()
        target.checkCanceled()

        val refs = imports.refs(launcher.toString(), text) ?: return emptyList()
        target.checkCanceled()
        if (request != latestRequest.get()) return emptyList()

        val installed = withContext(Dispatchers.IO) {
            readInstalledDistributions(PythonPackages.stagedDir(sdk.home, moduleDir))
        }
        val primary = PythonPackages.primaryManifestName(moduleDir)

        return classifyImports(
            refs = refs,
            stdlib = stdlibNames,
            // pip (and setuptools) are bundled into the interpreter's own site-packages via ensurepip:
            // always importable, on every project. They are not in sys.stdlib_module_names (pip is not part
            // of the standard library) and were not covered by moduleDir alone. As a result, "import pip"
            // fell through to knownDistributions (which has no entry for it) and was flagged UNIDENTIFIED.
            // That offered an AddRequirement("pip") fix, adding a working import as a manifest dependency
            // and then trying to pip-install pip into itself, which is unnecessary and risks replacing
            // its own running files.
            isLocal = {
                isLocalModule(moduleDir, it) || isLocalModule(sdk.sitePackages, it)
            },
            installed = installed,
            declared = declared,
            knownDistributions = DISTRIBUTIONS,
        ).mapNotNull { finding ->
            val start = importOffset(text, finding.line, finding.column)

            // Only report a name that the buffer really has at that spot.
            // A mismatch means the location is unreliable.
            if (!text.startsWith(finding.top, start)) return@mapNotNull null

            val range = TextRange(start, start + finding.top.length)
            val distribution = finding.distribution

            if (distribution == null) {
                // The name is checked against the package index only when the user runs the fix.
                // Nothing is checked here.
                Diagnostic(
                    range = range,
                    severity = Severity.INFO,
                    message = "'${finding.top}' is not installed or known as a distribution. " +
                        "The quick fix checks the package index before adding it to $primary",
                    source = DiagnosticSource.Analyzer(analyzer),
                    code = CODE_UNIDENTIFIED,
                    fixes = listOf(
                        AddRequirement(
                            finding.top,
                            finding.top,
                            moduleDir,
                            sdk,
                            messages = messages,
                        )
                    ),
                )
            } else {
                Diagnostic(
                    range = range,
                    severity = Severity.WARNING,
                    message = if (distribution == finding.top) {
                        "'${finding.top}' is not in $primary"
                    } else {
                        "'${finding.top}' is provided by '$distribution', which is not in $primary"
                    },
                    source = DiagnosticSource.Analyzer(analyzer),
                    code = CODE,
                    fixes = restoreFixes(sdk, moduleDir) + AddRequirement(
                        distribution,
                        finding.top,
                        moduleDir,
                        sdk,
                        messages = messages,
                    ),
                )
            }
        }
    }

    companion object {
        const val CODE = "python.missing-requirement"
        const val CODE_UNIDENTIFIED = "python.unidentified-import"
        private const val DEBOUNCE_MS = 300L
    }
}

/**
 * The distribution to add for an import of [module], or null when nothing needs adding:
 * the module is standard library, local to the project, or already declared.
 *
 * Also returns null when the standard-library list is not known yet.
 */
internal fun requirementFor(
    sdk: PythonSdk,
    moduleDir: Path,
    module: String,
    stdlibNames: Set<String>?,
): String? {
    if (stdlibNames == null || module in stdlibNames) return null

    if (
        isLocalModule(moduleDir, module) ||
        isLocalModule(PythonPackages.stagedDir(sdk.home, moduleDir), module)
    ) {
        return null
    }

    if (isLocalModule(PythonPackages.packagesDir(moduleDir), module)) return null

    // pip (and setuptools) live in the bundled interpreter's own site-packages via ensurepip:
    // always importable, on every project, independent of any manifest.
    // They are not in sys.stdlib_module_names (pip is not part of the standard library), and they
    // are not under any of the project-local or staged paths checked above either. Without this
    // check, the fix would offer to add "pip" as a manifest dependency and then try to pip-install
    // pip into itself. That can fail (pip replacing its own running files) and is never needed,
    // since the import already works without an install.
    if (isLocalModule(sdk.sitePackages, module)) return null

    val dist = distributionFor(module)

    // Unknown while pyproject.toml has not been read: nothing is offered until the diagnostics pass has read it.
    val declared = declaredFor(moduleDir) ?: return null

    return if (normalize(dist) in declared) null else dist
}

/**
 * The names [moduleDir] declares: the cached read of `pyproject.toml` when the module has one,
 * otherwise `requirements.txt`.
 *
 * Null when `pyproject.toml` exists but has not been read yet. Never runs the interpreter.
 */
internal fun declaredFor(moduleDir: Path): Set<String>? =
    if (Files.isRegularFile(PythonPackages.pyprojectFile(moduleDir))) {
        PythonManifestTool.cachedDeclared(moduleDir)
    } else {
        declaredNames(readManifest(moduleDir))
    }

internal fun isLocalModule(dir: Path, module: String): Boolean =
    Files.isRegularFile(dir.resolve("$module.py")) || Files.isDirectory(dir.resolve(module))

private fun readManifest(moduleDir: Path): String {
    val file = PythonPackages.manifestFile(moduleDir)
    return if (Files.isRegularFile(file)) {
        runCatching {
            String(Files.readAllBytes(file), Charsets.UTF_8)
        }.getOrDefault("")
    } else {
        ""
    }
}

/** The names of the standard library, as reported by the bundled interpreter. Asked once, then kept. */
internal class PythonStdlibModules(private val sdk: PythonSdk) {

    private val lock = Mutex()

    @Volatile
    private var names: Set<String>? = null

    /** The standard-library names once they are known, without asking the interpreter. */
    fun cachedNames(): Set<String>? = names

    /** Null when the interpreter could not be asked, in which case nothing should be flagged. */
    suspend fun names(): Set<String>? {
        names?.let { return it }

        return lock.withLock {
            names ?: ask()?.also { names = it }
        }
    }

    private suspend fun ask(): Set<String>? = withContext(Dispatchers.IO) {
        if (sdk.prepare() !is PythonSdk.Status.Ready) return@withContext null

        val launcher = sdk.launcher ?: return@withContext null

        runCatching {
            val process = ProcessBuilder(launcher.toString(), "-c", PROGRAM)
                .redirectErrorStream(true)
                .apply { environment().putAll(sdk.environment()) }
                .start()

            val output = process.inputStream.bufferedReader().use { it.readText() }

            if (process.waitFor() != 0) {
                null
            } else {
                output.lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
            }
        }.getOrNull()
    }

    private companion object {
        // chr(10) avoids a newline escape inside the Kotlin string.
        const val PROGRAM = "import sys; print(chr(10).join(sorted(sys.stdlib_module_names)))"
    }
}

/**
 * What pip's index says about [dist]: its name and newest version when the index has it.
 * Waits at most [LOOKUP_SECONDS].
 *
 * Runs pip, so call it only from a user action, never from diagnostics.
 */
internal suspend fun lookupDistribution(
    sdk: PythonSdk,
    dist: String,
): IndexLookup = withContext(Dispatchers.IO) {
    if (sdk.prepare() !is PythonSdk.Status.Ready) return@withContext IndexLookup.Missing

    val launcher = sdk.launcher ?: return@withContext IndexLookup.Missing

    runCatching {
        val process = ProcessBuilder(
            launcher.toString(),
            "-m",
            "pip",
            "index",
            "versions",
            dist,
            "--disable-pip-version-check",
        )
            .redirectErrorStream(true)
            .apply { environment().putAll(sdk.environment()) }
            .start()

        if (!process.waitFor(LOOKUP_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return@runCatching IndexLookup.Missing
        }

        val output = process.inputStream.bufferedReader().use { it.readText() }
        parseIndexResult(process.exitValue(), output)
    }.getOrDefault(IndexLookup.Missing)
}

private const val LOOKUP_SECONDS = 20L

internal fun distributionFor(module: String): String =
    DISTRIBUTIONS[module] ?: module

/** Names declared in a manifest, normalized the way pip does: lower case, with runs of `-`, `_` and `.` as `-`. */
internal fun declaredNames(manifest: String): Set<String> =
    manifest.lineSequence()
        .map { it.substringBefore('#').trim() }
        .filter { it.isNotEmpty() && !it.startsWith('-') }
        .mapNotNull { NAME.find(it)?.value }
        .map(::normalize)
        .toSet()

private val NAME = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]*""")

/**
 * The copies of `pyproject.toml` and `requirements.txt` taken at the last successful install of a module.
 * They are kept in sdk.home, not in the project, so a deleted manifest can be restored.
 *
 * `requirements.txt` keeps the file name it had before `pyproject.toml` existed,
 * so earlier backups still restore.
 */
internal object ManifestBackup {

    private fun file(sdk: PythonSdk, moduleDir: Path, manifest: String): Path {
        val suffix = if (manifest == PythonPackageManifest.PYPROJECT) ".pyproject.txt" else ".txt"
        return sdk.home.resolve("manifests").resolve(PythonPackages.moduleKey(moduleDir) + suffix)
    }

    /** Copies each manifest of [moduleDir] that exists. A manifest that is absent keeps its previous backup. */
    fun save(sdk: PythonSdk, moduleDir: Path) {
        for (
            manifest in listOf(
                PythonPackages.pyprojectFile(moduleDir),
                PythonPackages.manifestFile(moduleDir),
            )
        ) {
            if (!Files.isRegularFile(manifest)) continue

            runCatching {
                val target = file(sdk, moduleDir, manifest.fileName.toString())
                Files.createDirectories(target.parent)
                Files.copy(manifest, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    /** The backup of [manifest] (a file name such as `pyproject.toml`), or null when there is none. */
    fun read(sdk: PythonSdk, moduleDir: Path, manifest: String): String? =
        file(sdk, moduleDir, manifest)
            .takeIf { Files.isRegularFile(it) }
            ?.let {
                runCatching {
                    String(Files.readAllBytes(it), Charsets.UTF_8)
                }.getOrNull()
            }
}

/** Offered for each manifest that is gone but has a backup of the last install. */
internal fun restoreFixes(sdk: PythonSdk, moduleDir: Path): List<QuickFix> =
    listOf(
        PythonPackages.pyprojectFile(moduleDir),
        PythonPackages.manifestFile(moduleDir),
    )
        .filter {
            !Files.isRegularFile(it) &&
                ManifestBackup.read(sdk, moduleDir, it.fileName.toString()) != null
        }
        .map { RestoreManifest(sdk, moduleDir, it.fileName.toString()) }

/** Writes the last installed copy of [name] back, when the module does not have that file. */
private class RestoreManifest(
    private val sdk: PythonSdk,
    private val moduleDir: Path,
    private val name: String,
) : QuickFix {

    override val title = "Restore $name from the last install"
    override val kind = CodeActionKind.QUICK_FIX

    override suspend fun computeEdits(ctx: FixContext): WorkspaceEdit {
        val target = moduleDir.resolve(name)
        if (Files.isRegularFile(target)) return WorkspaceEdit.EMPTY

        val backup = ManifestBackup.read(sdk, moduleDir, name) ?: return WorkspaceEdit.EMPTY
        return WorkspaceEdit.createFile(target.toString(), backup)
    }
}

/**
 * Adds one requirement line to the module's manifest, but only for a release verified to provide [importName].
 *
 * The check runs on invocation only: it looks up the index, downloads that exact wheel without installing it,
 * and reads its archive. A release that fails any step changes nothing.
 *
 * There is no flag that skips the check, so every caller (known distribution, import candidate, undefined name)
 * is verified the same way.
 */
internal class AddRequirement(
    private val dist: String,
    /** The top-level name the code imports. The downloaded release must provide it. */
    private val importName: String,
    private val moduleDir: Path,
    private val sdk: PythonSdk,
    /** Where a refusal, or a verified addition, is explained to the user. Without it both are silent. */
    private val messages: UserMessages? = null,
) : QuickFix {

    override val title = "Add '$dist' to ${PythonPackages.primaryManifestName(moduleDir)}"
    override val kind = CodeActionKind.QUICK_FIX

    override suspend fun computeEdits(ctx: FixContext): WorkspaceEdit {
        val resolution = resolveRequirement(dist, lookupDistribution(sdk, dist)) { index ->
            verifyRelease(index)
        }

        if (resolution is Resolution.Reject) {
            messages?.warn(resolution.reason)
            return WorkspaceEdit.EMPTY
        }

        val (name, line) = resolution as Resolution.Add
        val edit = addEdit(ctx, name, line)

        // Reported only when an edit is planned. The edit is not confirmed applied yet.
        if (edit != WorkspaceEdit.EMPTY) {
            messages?.info(verifiedMessage(importName, name))
        }

        return edit
    }

    /**
     * Downloads the release the index named, and accepts it only when its archive provides [importName].
     *
     * Blocking work runs on an IO thread under runInterruptible, so cancelling the fix stops the download
     * and removes its folder.
     */
    private suspend fun verifyRelease(index: IndexLookup.Found): Verdict {
        val launcher = sdk.launcher ?: return Verdict.Refused(UNVERIFIED_REASON)
        val env = sdk.environment()

        return runInterruptible(Dispatchers.IO) {
            verifyDistribution(
                importName,
                index,
                sdk.root.resolve("verify"),
                env,
                { dest ->
                    pipDownloadCommand(launcher.toString(), dest, index.name, index.version)
                },
            )
        }
    }

    /** The edit that adds [line] to the manifest. Unchanged or refused manifests give an empty edit. */
    private suspend fun addEdit(
        ctx: FixContext,
        name: String,
        line: String,
    ): WorkspaceEdit {
        // pyproject.toml is the primary manifest. Only the interpreter edits TOML, and it plans on the buffer's text.
        val pyproject = ctx.target.module.dir.children().firstOrNull { it.name == "pyproject.toml" }

        if (pyproject != null) {
            when (
                withContext(Dispatchers.IO) {
                    PythonManifestTool.read(sdk, PythonPackages.pyprojectFile(moduleDir))
                }
            ) {
                is ManifestSource.Dependencies -> return planPyproject(pyproject, line)
                is ManifestSource.Refused -> return WorkspaceEdit.EMPTY
                ManifestSource.Requirements -> Unit // no dependency array: the requirements.txt fallback below
            }
        }

        val manifest = ctx.target.module.dir.children().firstOrNull { it.name == "requirements.txt" }
            ?: return WorkspaceEdit.createFile(
                PythonPackages.manifestFile(moduleDir).toString(),
                "$line\n",
            )

        val current = manifest.readText().toString()
        if (normalize(name) in declaredNames(current)) return WorkspaceEdit.EMPTY

        val separator = if (current.isEmpty() || current.endsWith("\n")) "" else "\n"
        return WorkspaceEdit.of(manifest, DocumentEdit(current.length, 0, "$separator$line\n"))
    }

    /** The whole pyproject.toml replaced by the interpreter's planned text. Unchanged or refused plans edit nothing. */
    private suspend fun planPyproject(pyproject: VirtualFile, line: String): WorkspaceEdit {
        val current = pyproject.readText().toString()

        return when (
            val plan = withContext(Dispatchers.IO) {
                PythonManifestTool.plan(sdk, line, current)
            }
        ) {
            is ManifestPlan.Planned -> WorkspaceEdit.of(
                pyproject,
                DocumentEdit(0, current.length, plan.text),
            )

            ManifestPlan.Unchanged, is ManifestPlan.Refused -> WorkspaceEdit.EMPTY
        }
    }
}

private const val UNVERIFIED_REASON =
    "The Python interpreter is not ready, so the import could not be checked. Nothing was added."

