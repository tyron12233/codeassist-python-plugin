package dev.codeassist.python.project.pip

import dev.codeassist.python.build.killableProcess
import dev.codeassist.python.language.diagnostics.ManifestBackup
import dev.codeassist.python.language.imports.PythonNameIndex
import dev.codeassist.python.project.PythonRunSettings
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.platform.log.Logger
import dev.ide.platform.notify.UserMessages
import dev.ide.platform.notify.info
import dev.ide.platform.notify.warn
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Installs a module's `requirements.txt` with the bundled interpreter's own pip, mirroring the C# plugin's
 * `CsPackageRestorer` (NuGet) and, less closely, the Dart plugin's `pub get`. Both were read in full before
 * this was written.
 *
 * Unlike NuGet's `isRestored()`/parsed `<PackageReference>` list and `pub get`'s mtime check, this does no
 * package-level parsing: pip is handed the manifest file and does its own resolution. Each install builds the
 * module's complete package set in a private folder ([PythonPackages.newBuildDir]), checks that the manifest did
 * not change meanwhile, and activates the build as a new generation ([PythonPackages.activate]). The environment
 * in use is never modified. Currentness is a content hash of `requirements.txt` (see [PythonPackages]).
 *
 * Requires outbound network access from the device pip runs on, just like any `pip install`. Unlike the SDK's
 * own bundled packages, this is not something the plugin controls or can pre-stage.
 *
 * After an install, whether successful or not, the editor is asked to reanalyze open files through
 * [PythonRunSettings.reanalyzeOpenFiles]. This lets [PythonPyflakesProvider]
 * and other diagnostics pick up anything that depended on the install's outcome.
 *
 * [onPackagesChanged] is also invoked at the same point. It is wired by [PythonPlugin]
 * using the same post-construction `attach`and calls
 * [PythonLanguageServer.onPackagesChanged].
 *
 * That call is cheap to make unconditionally: a failed or no-op attempt is a no-op there too, by design.
 * See its own KDoc for why that distinction matters. It re-leases whatever is now staged and, only when that
 * actually moved, restarts any running language server via `LanguageServerContext.restart()` so Jedi picks up
 * the new packages.
 */
internal class PythonPackageInstaller(
    private val sdk: PythonSdk,
    private val log: Logger,
    private val messages: UserMessages? = null,
) {
    private val mutex = Mutex()

    /** Set by [PythonPlugin] to [PythonLanguageServer.onPackagesChanged]. */
    private var onPackagesChanged: (() -> Unit)? = null

    fun setOnPackagesChanged(callback: (() -> Unit)?) {
        onPackagesChanged = callback
    }

    /** The manifest hash last attempted per module folder, so a failed attempt is not retried on every keystroke. */
    private val lastAttempt = ConcurrentHashMap<String, String>()

    /** Problems from the last install of each module folder. Removed after a successful install. */
    private val failures = ConcurrentHashMap<String, List<String>>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Module folders with a background install queued or running. */
    private val queued = ConcurrentHashMap.newKeySet<String>()

    fun close() = scope.cancel()

    fun failuresFor(moduleDir: Path): List<String> =
        failures[key(moduleDir)].orEmpty()

    /** Whether [install] would do something now: a manifest exists, is out of date, and was not just tried. */
    fun pending(moduleDir: Path): Boolean {
        if (!PythonPackages.hasManifest(moduleDir)) return false
        if (PythonPackages.isInstalled(sdk.home, moduleDir)) return false

        val hash = manifestKey(moduleDir) ?: return false
        return lastAttempt[key(moduleDir)] != hash
    }

    /** Starts [install] in the background so the caller (a diagnostics pass or save) does not wait on it. */
    fun installInBackground(moduleDir: Path) {
        val dirKey = key(moduleDir)
        if (!queued.add(dirKey)) return

        scope.launch {
            try {
                install(moduleDir)
            } finally {
                queued.remove(dirKey)
            }
        }
    }

    /**
     * Adds [requirement] to [moduleDir]'s `pyproject.toml` ([PythonManifestTool.add] performs a verified
     * single append, not a free-text rewrite) and, once written, queues an install of whatever changed.
     *
     * Runs in the background on [scope]. [onResult] is called from that background thread, so a caller
     * updating Compose state must use thread-safe state (a `MutableStateFlow`), never a direct Compose call.
     */
    fun addDependency(moduleDir: Path, requirement: String, onResult: (AddOutcome) -> Unit) {
        scope.launch {
            val outcome = PythonManifestTool.add(sdk, PythonPackages.pyprojectFile(moduleDir), requirement)
            if (outcome is AddOutcome.Added || outcome is AddOutcome.Unchanged) {
                installInBackground(moduleDir)
            }
            onResult(outcome)
        }
    }

    /**
     * Installs [moduleDir]'s `requirements.txt` if it is not already satisfied.
     *
     * [force] bypasses the previous-attempt check (the Run picker's manual "Install requirements" row).
     * [notify] controls whether failures are shown as a notification. The Run picker's own console shows
     * them regardless, so it passes false.
     *
     * Returns the problems from the install this call performed, or an empty list if nothing ran.
     */
    suspend fun install(
        moduleDir: Path,
        force: Boolean = false,
        notify: Boolean = true
    ): List<String> =
        // File copies and the pip and index processes block; none of that runs on the caller's thread.
        withContext(Dispatchers.IO) {
            installOnIo(moduleDir, force, notify)
        }

    private suspend fun installOnIo(
        moduleDir: Path,
        force: Boolean,
        notify: Boolean
    ): List<String> {
        // A deleted project's install must not run: its results would be written back into the removed folder.
        if (!Files.isDirectory(moduleDir) || !PythonPackages.hasManifest(moduleDir)) return emptyList()

        val launcher = sdk.launcher ?: return emptyList()

        mutex.withLock {
            // Checked inside the lock so a caller waiting on a concurrent install sees its result.
            // An active generation is never written to here: a running language server or program may read it.
            if (PythonPackages.isInstalled(sdk.home, moduleDir)) {
                failures.remove(key(moduleDir))
                return emptyList()
            }

            val hash = manifestKey(moduleDir) ?: return emptyList()
            if (!force && lastAttempt[key(moduleDir)] == hash) return emptyList()

            // Read before pip runs. The new environment is recorded as built from this digest.
            // manifestKey() above IS this same digestOf+digestHex computation over the same moduleDir with
            // nothing mutating the manifest in between, so reuse it instead of hashing every manifest input a
            // second time (digestOf walks -r/-c includes recursively — not free on the common no-op path).
            val digest = hash

            // Which manifest decides the packages. A pyproject.toml that cannot be read stops the install (see Refused).
            val source = PythonManifestTool.read(sdk, PythonPackages.pyprojectFile(moduleDir))
            val stamp = (source as? ManifestSource.Dependencies)?.stamp
            val manifestLabel = if (source is ManifestSource.Dependencies) {
                "pyproject.toml"
            } else {
                "requirements.txt"
            }

            // Builds left by an interrupted run are removed here, under the lock, so no build in progress is touched.
            PythonPackages.discardBuilds(sdk.home)
            val build = PythonPackages.newBuildDir(sdk.home, moduleDir)

            // The list pip reads for pyproject.toml. Beside the build, so cleanup below removes it with the build.
            val generated = build.resolveSibling(build.fileName.toString() + ".requirements.txt")

            // Checked before pip: a linked input would install, but later edits to it would never trigger a rebuild.
            val linkProblem = PythonPackages.unsupportedLink(moduleDir)
            var changed = false

            // Set when pip ran and its packages were activated. Gates the one-time download notice.
            var downloaded = false

            // What pip did with each wheel. Set with [downloaded], and used by the notice.
            var activity = PipActivity.NONE

            val problems = try {
                when {
                    linkProblem != null -> listOf(linkProblem)
                    source is ManifestSource.Refused -> listOf(source.reason)

                    // The raw bytes changed but the dependencies did not: the active environment is still right,
                    // so only its recorded digest moves. No pip, no new generation, no project-copy change.
                    stamp != null &&
                        PythonPackages.resealIfSameDeps(sdk.home, moduleDir, digest, stamp) -> emptyList()

                    else -> {
                        val toInstall: Path? = when (source) {
                            is ManifestSource.Dependencies -> {
                                if (source.lines.isEmpty()) null else writeRequirements(generated, source.lines)
                            }
                            ManifestSource.Requirements -> {
                                PythonPackages.manifestFile(moduleDir)
                                    .takeIf { PythonPackages.hasRequirements(moduleDir) }
                            }
                            is ManifestSource.Refused -> null
                        }

                        // Offline or a bad requirement: pip fails here, nothing is activated, the previous environment stays.
                        val run = if (toInstall != null) {
                            runPip(launcher, toInstall, build)
                        } else {
                            PipRun(emptyList(), PipActivity.NONE)
                        }

                        when {
                            run.problems.isNotEmpty() -> run.problems

                            // The build is for the manifest as it was read before pip. A later edit means it is not current.
                            PythonPackages.digestOf(moduleDir)?.let { PythonPackages.digestHex(it) } != digest -> {
                                changed = true
                                listOf(
                                    "$manifestLabel changed during the install, so the new packages were not activated"
                                )
                            }

                            else -> {
                                val built = build.takeIf { toInstall != null && Files.isDirectory(it) }
                                built?.let { writeIndex(launcher, it) }

                                PythonPackages.activate(sdk.home, moduleDir, built, digest, stamp)
                                runCatching { PythonPackages.mirrorProjectCopy(sdk.home, moduleDir) }
                                    .onFailure {
                                        log.warn("could not update the project copy of the packages: ${it.message}")
                                    }

                                downloaded = toInstall != null
                                activity = run.activity
                                emptyList<String>()
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                listOf("could not install packages: ${e.message}")
            } finally {
                runCatching { build.toFile().deleteRecursively() }
                runCatching { Files.deleteIfExists(generated) }
            }

            // A manifest that changed during the install is not recorded as attempted, so its edit can trigger
            // another install. A failure is recorded, so it is not retried on every check (see pending()).
            if (changed) {
                lastAttempt.remove(key(moduleDir))
            } else {
                lastAttempt[key(moduleDir)] = hash
            }

            val name = moduleDir.fileName?.toString() ?: moduleDir.toString()

            if (problems.isEmpty()) {
                ManifestBackup.save(sdk, moduleDir)
                val hadFailed = failures.remove(key(moduleDir)) != null

                // One notice per install that ran pip, not per package. A reseal runs no pip and gets no notice.
                if (downloaded && notify) {
                    messages?.info(activityNotice(name, activity) ?: "Installed the packages for $name.")
                }

                if (hadFailed && !downloaded && notify) {
                    messages?.info("Python packages installed for $name")
                }

                // Conversion notice: requirements.txt still works, but pyproject.toml is the manifest the plugin prefers.
                if (source is ManifestSource.Requirements && notify && PythonPackages.hasRequirements(moduleDir)) {
                    messages?.info(
                        "$name installs from requirements.txt. Move its packages to [project].dependencies in pyproject.toml to use the standard manifest."
                    )
                }
            } else {
                problems.forEach { log.warn(it) }
                failures[key(moduleDir)] = problems

                if (notify) {
                    messages?.warn("Could not install Python packages for $name: ${problems.first()}")
                }
            }

            // Diagnostics recheck unconditionally; the language server (if any is running) is told to
            // re-pull its configuration so newly staged packages reach Jedi without an app restart.
            PythonRunSettings.reanalyzeOpenFiles()
            onPackagesChanged?.invoke()

            return problems
        }
    }

    /** Writes [lines] as a requirements file at [file] for pip. Returns [file]. */
    private fun writeRequirements(file: Path, lines: List<String>): Path {
        Files.createDirectories(file.parent)
        Files.write(file, lines.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8))
        return file
    }

    /** Runs pip to build [manifest]'s complete package set into [target]. Returns its problems and download/reuse activity. */
    private suspend fun runPip(launcher: Path, manifest: Path, target: Path): PipRun =
        killableProcess { cancellation ->
            val process = ProcessBuilder(
                pipInstallCommand(launcher.toString(), manifest.toString(), target.toString())
            )
                .redirectErrorStream(true)
                .apply { environment().putAll(sdk.environment()) }
                .start()

            cancellation.attach(process)

            val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
            val exitCode = process.waitFor()

            // TEMPORARY debugging: the full pip output, so a failed install is visible in logcat. Remove after debugging.
            log.info("pip install exit $exitCode:\n$output")

            if (exitCode == 0) {
                PipRun(emptyList(), parsePipActivity(output))
            } else {
                PipRun(listOf(installFailureMessage(output, exitCode)), PipActivity.NONE)
            }
        }

    /**
     * Writes the import index ([PythonNameIndex.PACKAGE_INDEX]) of the packages in [dir] when it is missing.
     *
     * `codeassist_index.py` parses the sources and imports nothing. A failed run leaves an empty index, so the run
     * is not repeated on every install check. A new build gets its index before it is activated, so an active
     * environment always has one.
     */
    private fun writeIndex(launcher: Path, dir: Path) {
        val index = dir.resolve(PythonNameIndex.PACKAGE_INDEX)
        if (!Files.isDirectory(dir)) return
        if (Files.isRegularFile(index)) return

        val exitCode = runCatching {
            ProcessBuilder(
                launcher.toString(),
                "-m",
                "codeassist_index",
                dir.toString(),
                index.toString(),
            )
                .redirectErrorStream(true)
                .apply { environment().putAll(sdk.environment()) }
                .start()
                .also { it.inputStream.readBytes() }
                .waitFor()
        }.getOrDefault(-1)

        if (exitCode != 0) {
            log.warn("could not index packages in ${dir.fileName}: exit $exitCode")
            runCatching { Files.write(index, ByteArray(0)) }
        }
    }

    /** The digest of every input pip reads (see [PythonPackages.digestOf]), so edits to included files also count. */
    private fun manifestKey(moduleDir: Path): String? =
        PythonPackages.digestOf(moduleDir)?.let { PythonPackages.digestHex(it) }

    private fun key(moduleDir: Path): String =
        moduleDir.toAbsolutePath().normalize().toString()
}

