package dev.codeassist.python.build

import dev.codeassist.python.project.pip.PythonPackageInstaller
import dev.ide.build.AlwaysRun
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import java.nio.file.Path

/**
 * Installs the module's requirements when manually triggered from the Run picker.
 *
 * Forces reinstallation and reports any installation problems to the task's console.
 */
internal class PythonInstallTask(
    override val name: TaskName,
    private val dir: Path,
    private val installer: PythonPackageInstaller,
) : Task, AlwaysRun {

    override val inputs: TaskInputs
        get() = TaskInputsImpl()

    override val outputs: TaskOutputs
        get() = TaskOutputsImpl()

    override suspend fun execute(ctx: TaskContext): TaskResult {
        val problems = installer.install(dir, force = true, notify = false)

        return if (problems.isEmpty()) {
            TaskResult.Success
        } else {
            problems.forEach { ctx.logger()(it) }
            TaskResult.Failed(problems.first())
        }
    }
}
