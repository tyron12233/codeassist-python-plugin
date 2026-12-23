package dev.codeassist.python.language

import dev.codeassist.python.project.PythonModules
import dev.codeassist.python.project.pip.PythonPackageInstaller
import dev.codeassist.python.project.pip.PythonPackages
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.lang.LanguageId
import dev.ide.lsp.LanguageServerConnection
import dev.ide.lsp.LanguageServerContext
import dev.ide.lsp.LanguageServerDefinition
import dev.ide.platform.log.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

internal class PythonLanguageServer(
    private val sdk: PythonSdk,
    private val log: Logger,
    private val installer: PythonPackageInstaller,
) : LanguageServerDefinition {

    override val id = "python"
    override val displayName = "Jedi Language Server"
    override val languages = setOf(LanguageId("python"))

    /**
     * Every project this server is currently running for, so [onPackagesChanged] can restart each of them.
     * Entries are never removed: a stale context is harmless (`restart` does nothing once its session is gone),
     * and there is normally at most one project open anyway.
     */
    private val contexts = ConcurrentHashMap<Path, LanguageServerContext>()

    override fun start(context: LanguageServerContext): LanguageServerConnection? {
        val status = sdk.prepare()
        if (status is PythonSdk.Status.Unavailable) {
            log.warn(status.reason)
            return null
        }

        val launcher = sdk.launcher ?: return null

        contexts[context.projectRoot] = context

        // Drop staged copies whose module or manifest is gone, rather than letting sdk.home/packages accumulate
        // orphans forever. This is cheap and runs once per server start.
        runCatching { PythonPackages.sweepStaged(sdk.home) }

        // Include everything already staged in initializationOptions, which is read at the handshake.
        // installInBackground below covers the rest: onPackagesChanged() restarts the server once it lands.
        refreshLeases()
        for (module in PythonModules.all()) {
            val dir = Paths.get(module.dir.path)
            if (PythonPackages.hasManifest(dir) && !PythonPackages.isInstalled(sdk.home, dir)) {
                installer.installInBackground(dir)
            }
        }

        logPackageState("server start")

        return LanguageServerConnection.process(
            // Jedi reports syntax errors. PythonPyflakesProvider reports syntax errors and pyflakes findings.
            // UNVERIFIED: check the installed package to confirm that `jedi_language_server.cli` defines `cli()`.
            listOf(
                launcher.toString(),
                "-c",
                "import sys; from jedi_language_server.cli import cli; sys.exit(cli())",
            ),
            context.root,
            sdk.environment(),
        )
    }

    // Jedi's own diagnostics are off: PythonPyflakesProvider reports every syntax error and every pyflakes finding.
    // The package folders go here, not in configuration(): jedi-language-server reads workspace.extraPaths once, in
    // its initialize handler, and ignores workspace/didChangeConfiguration (its did_change_configuration does nothing).
    // The host reads this again on every server start, so onPackagesChanged() restarts the server to apply a change.
    override fun initializationOptions(context: LanguageServerContext): String {
        return JediInitializationOptions.json(extraPaths())
    }

    /**
     * One lease per module on its currently staged packages directory, keyed by module folder.
     * Unlike a one-shot snapshot, this is refreshed by [refreshLeases] whenever packages change,
     * and the superseded lease is closed so an old generation stops being held alive once nothing reads it.
     */
    private val leases = ConcurrentHashMap<String, PythonPackages.Lease>()

    /**
     * Re-leases every known module's active generation, swapping out and closing any lease that no longer
     * matches what's actually active. [PythonPackages.stagedDir] is a cheap read with no lease of its own,
     * so a module whose generation hasn't changed costs nothing beyond that comparison.
     *
     * Returns whether any module's staged generation actually moved, so [onPackagesChanged] can skip
     * [LanguageServerContext.restart] for a failed or no-op install attempt. See its own doc comment for why.
     */
    private fun refreshLeases(): Boolean {
        var changed = false
        for (module in PythonModules.all()) {
            val dir = Paths.get(module.dir.path)
            val key = dir.toAbsolutePath().normalize().toString()
            val current = PythonPackages.stagedDir(sdk.home, dir)
            if (leases[key]?.path == current) continue

            val lease = PythonPackages.acquire(sdk.home, dir) ?: continue
            leases.put(key, lease)?.close()
            changed = true
        }
        return changed
    }

    /**
     * Called by [PythonPackageInstaller] after every install attempt
     * (see its own doc comment). A successful install, a failed one, and a no-op reseal all call this the same way.
     *
     * Restarting is gated on [refreshLeases] actually finding a moved generation. A failed install (bad
     * `pyproject.toml` mid-edit, pip offline) or a reseal (same deps, only the digest moved) changes nothing
     * a restart would fix.
     *
     * Restarting on every attempt—which [PythonPackageWatcher]'s debounced auto-install can trigger several
     * times a minute while editing a manifest—would tear down and reinitialize a perfectly good running server
     * for no reason, discarding whatever Jedi had already indexed and making every in-flight request against it
     * fail, right as the user is mid-edit.
     *
     * CORRECTION: an earlier version of this comment claimed `restart()` also spends the host's crash-loop
     * budget ("several [restarts] within a few minutes leave the server down until the project is reopened").
     * CONFIRMED FALSE by reading the host's own `LspSessionManager.kt`: `restart()` calls `session.shutdown()`,
     * which sets the session to `State.CLOSED`—a state `sessionFor()` always replaces with a fresh session on
     * the next request, with no budget check. Only `State.FAILED` (an actual crash) is counted toward the
     * crash-loop limit.
     *
     * So the guard below is not a crash-loop safeguard; it is purely to avoid the disruption described above.
     * Only an attempt that actually staged a new generation restarts the server now.
     */
    fun onPackagesChanged() {
        val changed = refreshLeases()
        logPackageState("packages changed")
        if (!changed) return

        contexts.values.forEach { it.restart() }
    }

    /**
     * Diagnostic only: one debug line per module with what Jedi will be given.
     * `stagedExists` is the folder Jedi's extraPaths would name, `leased` says whether a lease holds it,
     * and `current` and `source` are the pointer and the module record in the staged root.
     * Changes nothing.
     */
    private fun logPackageState(reason: String) {
        for (module in PythonModules.all()) {
            val dir = Paths.get(module.dir.path)
            val staged = PythonPackages.stagedDir(sdk.home, dir)
            val root = staged.parent
            val key = dir.toAbsolutePath().normalize().toString()

            log.debug(
                "jedi packages ($reason): module=${dir.fileName} staged=${staged.fileName} " +
                    "stagedExists=${Files.isDirectory(staged)} current=${Files.exists(root.resolve("current"))} " +
                    "source=${Files.exists(root.resolve("source.txt"))} leased=${leases[key]?.path == staged} " +
                    "manifest=${PythonPackages.hasManifest(dir)} installed=${PythonPackages.isInstalled(sdk.home, dir)} " +
                    "extraPaths=${extraPaths().size}",
            )
        }
    }

    /**
     * The staged packages folder of every known module, the folders Jedi adds to its `sys.path` as `workspace.extraPaths`.
     *
     * [PythonPackages.stagedDir], not [PythonPackages.packagesDir]: the project folder is often external
     * storage, which cannot `dlopen` a compiled extension module—see that doc comment. Jedi itself only
     * needs these for name resolution, not execution, but it still has to `import` a C-extension-backed
     * package to introspect it. The same restriction applies either way.
     */
    private fun extraPaths(): List<String> =
        leases.values.map { it.path.toString() }.distinct()

    override fun rootFor(file: Path, context: LanguageServerContext): Path? =
        context.projectRoot
}

