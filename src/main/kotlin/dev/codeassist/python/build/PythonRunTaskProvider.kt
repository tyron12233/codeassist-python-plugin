package dev.codeassist.python.build

import dev.codeassist.python.language.entry.PythonMains
import dev.codeassist.python.project.PythonModuleType
import dev.codeassist.python.project.PythonRunSettings
import dev.codeassist.python.project.pip.PythonPackageInstaller
import dev.codeassist.python.project.pip.PythonPackages
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.build.BuildContext
import dev.ide.build.RunAction
import dev.ide.build.RunConsole
import dev.ide.build.RunTaskProvider
import dev.ide.build.RunTaskSpec
import dev.ide.build.TaskName
import dev.ide.model.Module
import dev.ide.model.Project
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Provides Run, Install, Python console and Check types tasks for Python modules. Tests are [PythonTestProvider]'s.
 *
 * Run tasks include the configured module entry point and individual
 * runnable files. The default entry point is selected by [PythonMains].
 *
 * Modules with a requirements manifest also receive an Install task
 * for installing their project dependencies.
 */
internal class PythonRunTaskProvider(
    private val sdk: PythonSdk,
    private val installer: PythonPackageInstaller
) : RunTaskProvider {

    override fun tasksFor(module: Module): List<RunTaskSpec> {
        if (module.type.id != PythonModuleType.ID) return emptyList()

        val dir = moduleDir(module)
        val specs = mutableListOf<RunTaskSpec>()

        addInstallTask(module, dir, specs)
        addRunTasks(module, dir, specs)
        specs += RunTaskSpec(CONSOLE_PREFIX + module.name, "Python console for ${module.name}", "run")
        specs += RunTaskSpec(TYPES_PREFIX + module.name, "Check types in ${module.name}", "build")

        return specs
    }

    override fun actionFor(
        spec: RunTaskSpec,
        project: Project,
        module: Module,
        ctx: BuildContext
    ): RunAction? {
        if (module.type.id != PythonModuleType.ID) return null

        if (spec.id == INSTALL_PREFIX + module.name) {
            return installAction(module)
        }
        if (spec.id == CONSOLE_PREFIX + module.name) return consoleAction(module)
        if (spec.id == TYPES_PREFIX + module.name) return typesAction(module)

        val parsed = PythonRunIds.parse(spec.id)
            ?.takeIf { it.module == module.name }
            ?: return null

        val dir = moduleDir(module)

        val script = parsed.file?.let { dir.resolve(it) }
            ?: PythonMains.entry(
                dir,
                PythonRunSettings.entryPoint(module, dir)
            )
            ?: return null

        if (!Files.isRegularFile(script)) return null

        val title = parsed.file?.let {
            script.fileName.toString()
        } ?: module.name

        val console = RunConsole(module.name)

        val workDir = PythonRunSettings.workingDir(module, dir)
            ?.let { dir.resolve(it).normalize() }
            ?: dir

        val stdin = PythonRunSettings.stdinFile(module, dir)
            ?.let { dir.resolve(it).normalize() }

        val task = PythonRunTask(
            TaskName(
                ":${module.name}:runPython${parsed.file?.let { ":$it" } ?: ""}"
            ),
            workDir,
            listOf(script.toString()) +
                PythonRunSettings.arguments(module, dir),
            title,
            sdk,
            console,
            stdin,
            dir
        )

        return RunAction(
            "> Run $title",
            PythonTaskGraph(listOf(task))
        ).also {
            it.console = console
        }
    }

    /**
     * Adds the Install task when the module has a requirements manifest.
     */
    private fun addInstallTask(
        module: Module,
        dir: Path,
        specs: MutableList<RunTaskSpec>
    ) {
        if (!PythonPackages.hasManifest(dir)) return

        specs += RunTaskSpec(
            INSTALL_PREFIX + module.name,
            "Install requirements for ${module.name}",
            "run"
        )
    }

    /**
     * Adds the module entry point and individual runnable files.
     *
     * The configured entry point uses the module task. Other runnable
     * files receive independent tasks.
     */
    private fun addRunTasks(
        module: Module,
        dir: Path,
        specs: MutableList<RunTaskSpec>
    ) {
        // Test-only modules do not have a Run entry point.
        val entry = PythonMains.entry(
            dir,
            PythonRunSettings.entryPoint(module, dir)
        ) ?: return

        specs += RunTaskSpec(
            PythonRunIds.taskId(module.name),
            "Run ${module.name}",
            "run"
        )

        for (file in PythonMains.candidates(dir) + PythonMains.scripts(dir)) {
            if (file == entry) continue

            val relativePath = dir.relativize(file).toString()

            specs += RunTaskSpec(
                PythonRunIds.taskId(module.name, relativePath),
                "Run ${file.fileName}",
                "run"
            )
        }
    }

    /**
     * Creates the manual Install requirements action.
     */
    private fun installAction(module: Module): RunAction {
        val dir = moduleDir(module)
        val console = RunConsole(module.name)

        val task = PythonInstallTask(
            TaskName(":${module.name}:installPythonPackages"),
            dir,
            installer
        )

        return RunAction(
            "> Install requirements for ${module.name}",
            PythonTaskGraph(listOf(task))
        ).also {
            it.console = console
        }
    }

    /** An interactive interpreter in the module's folder, with its files and packages importable. */
    private fun consoleAction(module: Module): RunAction {
        val dir = moduleDir(module)
        val console = RunConsole("Python console")
        val task = PythonRunTask(
            TaskName(":${module.name}:pythonConsole"),
            PythonRunSettings.workingDir(module, dir)?.let { dir.resolve(it).normalize() } ?: dir,
            // -i because its input is a pipe, which would otherwise be read to the end as one script.
            listOf("-i", "-q"),
            "Python console",
            sdk,
            console,
            moduleDir = dir,
        )
        return RunAction("> Python console", PythonTaskGraph(listOf(task))).also { it.console = console }
    }

    private fun typesAction(module: Module): RunAction {
        val task = PythonCheckTypesTask(TaskName(":${module.name}:checkPythonTypes"), moduleDir(module), sdk)
        return RunAction("> Check types in ${module.name}", PythonTaskGraph(listOf(task)))
    }

    /** Returns the module's filesystem directory. */
    private fun moduleDir(module: Module): Path =
        Paths.get(module.dir.path)

    private companion object {
        const val INSTALL_PREFIX = "pythonInstall:"
        const val CONSOLE_PREFIX = "pythonConsole:"
        const val TYPES_PREFIX = "pythonTypes:"
    }
}
