package dev.codeassist.python.project.pip

import dev.codeassist.python.project.PythonModules
import dev.codeassist.python.project.PythonRunSettings
import dev.ide.platform.MessageBus
import dev.ide.vfs.FileMoved
import dev.ide.vfs.VfsEvent
import dev.ide.vfs.VfsListener
import dev.ide.vfs.VfsTopics
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Watches dependency manifests and their included requirements files.
 *
 * A change schedules package installation for the owning module. The installer decides which manifest
 * takes precedence and whether installation is necessary.
 *
 * Deleting a manifest does not remove installed packages: the installer returns early when no manifest
 * is available.
 */
internal class PythonPackageWatcher(
    bus: MessageBus,
    private val installer: PythonPackageInstaller,
) : AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = ConcurrentHashMap<Path, Job>()

    private val connection = bus.connect().also { connection ->
        connection.subscribe(
            VfsTopics.CHANGES,
            VfsListener { events -> onEvents(events) },
        )
    }

    override fun close() {
        connection.dispose()
        scope.cancel()
    }

    private fun onEvents(events: List<VfsEvent>) {
        for (event in events) {
            val path = if (event is FileMoved) event.to else event.file.path
            val file = Paths.get(path.toString())

            // Resolving included requirements files reads manifests from disk.
            // Keep that work off the VFS callback thread.
            scope.launch {
                val moduleDir = moduleOwning(file) ?: return@launch
                schedule(moduleDir)
            }
        }
    }

    private fun schedule(moduleDir: Path) {
        pending.remove(moduleDir)?.cancel()

        pending[moduleDir] = scope.launch {
            delay(DEBOUNCE_MS)
            installer.install(moduleDir)

            // Recheck diagnostics even when install() returns early because the
            // current dependencies are already satisfied.
            PythonRunSettings.reanalyzeOpenFiles()
        }
    }

    /**
     * Returns the module whose dependencies include [file], or null if the file is unrelated.
     *
     * Included files are considered only for `.txt` paths, matching the installer's requirements-file
     * handling.
     */
    private fun moduleOwning(file: Path): Path? {
        if (PythonPackages.isManifest(file.toString())) {
            return file.parent
        }

        if (!file.toString().endsWith(".txt")) {
            return null
        }

        val absoluteFile = file.toAbsolutePath().normalize()

        for (module in PythonModules.all()) {
            val moduleDir = Paths.get(module.dir.path)
            if (absoluteFile in PythonPackages.manifestInputs(moduleDir)) {
                return moduleDir
            }
        }

        return null
    }

    private companion object {
        const val DEBOUNCE_MS = 500L
    }
}

