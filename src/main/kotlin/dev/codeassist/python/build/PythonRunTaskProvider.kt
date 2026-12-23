package dev.codeassist.python.build

import dev.codeassist.python.language.entry.PythonMains
import dev.codeassist.python.language.entry.PythonTestScan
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
 * Provides Run, Test, and Install tasks for Python modules.
 *
 * Run tasks include the configured module entry point and individual
 * runnable files. The default entry point is selected by [PythonMains].
 *
 * Test tasks cover the entire module, individual test files, and
 * individual test classes or methods discovered by [PythonTestScan].
 * All test tasks use the standard-library `unittest` framework.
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
        addTestTasks(module, dir, specs)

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

        PythonTestIds.parse(spec.id)
            ?.takeIf { it.module == module.name }
            ?.let { return testAction(module, it) }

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

        for (file in PythonMains.candidates(dir)) {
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
     * Adds module, file, class, and method test tasks.
     */
    private fun addTestTasks(
        module: Module,
        dir: Path,
        specs: MutableList<RunTaskSpec>
    ) {
        val testFiles = PythonMains.testFiles(dir)
        if (testFiles.isEmpty()) return

        specs += RunTaskSpec(
            PythonTestIds.taskId(module.name),
            "Test ${module.name}",
            "run"
        )

        for (file in testFiles) {
            val relativePath = dir.relativize(file).toString()

            specs += RunTaskSpec(
                PythonTestIds.taskId(module.name, relativePath),
                "Test ${file.fileName}",
                "run"
            )

            val targets = PythonTestScan.targets(readText(file), dir)

            for (target in targets) {
                specs += RunTaskSpec(
                    PythonTestIds.taskId(
                        module.name,
                        relativePath,
                        target.name
                    ),
                    "Test ${target.name}",
                    "run"
                )
            }
        }
    }

    /**
     * Creates a Test action for a module, file, class, or method.
     *
     * Module tests use `unittest discover`. File and target tests use
     * their dotted module names from the module working directory.
     */
    private fun testAction(
        module: Module,
        parsed: PythonTestIds.Parsed
    ): RunAction? {
        val dir = moduleDir(module)
        val file = parsed.file
        val target = parsed.target

        val arguments: List<String>
        val title: String

        if (file == null) {
            arguments = listOf("-m", "unittest", "discover")
            title = "tests of ${module.name}"
        } else {
            if (!Files.isRegularFile(dir.resolve(file))) return null

            val dotted = file.removeSuffix(".py").replace('/', '.')

            arguments = listOf(
                "-m",
                "unittest",
                if (target == null) dotted else "$dotted.$target"
            )

            title = target ?: file.substringAfterLast('/')
        }

        val console = RunConsole(module.name)

        val task = PythonRunTask(
            TaskName(
                ":${module.name}:runPythonTest" +
                    "${file?.let { ":$it" } ?: ""}" +
                    "${target?.let { "#$it" } ?: ""}"
            ),
            dir,
            arguments,
            title,
            sdk,
            console,
            moduleDir = dir
        )

        return RunAction(
            "> Test $title",
            PythonTaskGraph(listOf(task))
        ).also {
            it.console = console
        }
    }

    /**
     * Creates the manual Install requirements action.
     *
     * The language server does not see newly installed packages until
     * it restarts.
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

    /** Reads a file as UTF-8, returning an empty string on failure. */
    private fun readText(file: Path): String =
        runCatching {
            String(Files.readAllBytes(file), Charsets.UTF_8)
        }.getOrDefault("")

    /** Returns the module's filesystem directory. */
    private fun moduleDir(module: Module): Path =
        Paths.get(module.dir.path)

    private companion object {
        const val INSTALL_PREFIX = "pythonInstall:"
    }
}
