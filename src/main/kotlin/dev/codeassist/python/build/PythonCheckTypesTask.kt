package dev.codeassist.python.build

import dev.codeassist.python.project.pip.PythonPackages
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.build.AlwaysRun
import dev.ide.build.BuildDiagnostic
import dev.ide.build.BuildSeverity
import dev.ide.build.DiagnosticKind
import dev.ide.build.DiagnosticLocation
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.concurrent.thread

/**
 * Checks the types of a module's files with mypy, through the bundled `codeassist_types`, and reports each problem
 * where it is. Runs on request only: mypy takes seconds and tens of megabytes, too much for every keystroke.
 */
internal class PythonCheckTypesTask(
    override val name: TaskName,
    private val dir: Path,
    private val sdk: PythonSdk,
) : Task, AlwaysRun {

    override val inputs: TaskInputs get() = TaskInputsImpl()
    override val outputs: TaskOutputs get() = TaskOutputsImpl()

    override suspend fun execute(ctx: TaskContext): TaskResult {
        val cache = sdk.home.resolve("mypy").resolve(PythonPackages.moduleKey(dir))
        // Installed packages carry types too. The lease keeps them in place until mypy is done.
        val lease = PythonPackages.acquire(sdk.home, dir)
        val errors = StringBuilder()
        var problems = 0

        val exitCode = try {
            killableProcess { cancellation ->
                Files.createDirectories(cache)
                // -P keeps the project's folder off the path of mypy itself, where its types.py would replace Python's.
                val process = sdk.python("-P", "-m", "codeassist_types", cache.toString())
                    .directory(dir.toFile())
                    .apply { lease?.let { environment()["PYTHONPATH"] = it.path.toString() } }
                    .start()
                cancellation.attach(process)
                process.outputStream.close()

                val drain = thread(isDaemon = true, name = "python-types-errors") {
                    runCatching { process.errorStream.bufferedReader().forEachLine { errors.appendLine(it) } }
                }
                try {
                    process.inputStream.bufferedReader().forEachLine { line ->
                        val problem = parse(line) ?: return@forEachLine
                        if (problem.severity == BuildSeverity.ERROR) problems++
                        ctx.diagnostics.report(problem)
                        ctx.logger()(describe(problem))
                    }
                } catch (e: IOException) {
                    if (!cancellation.isCancelled) throw e
                }
                process.waitFor().also { drain.join() }
            }
        } finally {
            lease?.close()
        }

        if (errors.isNotBlank()) ctx.logger()(errors.trim().toString())
        return when {
            problems > 0 -> TaskResult.Failed("$problems type ${if (problems == 1) "problem" else "problems"}")
            exitCode == 0 -> TaskResult.Success.also { ctx.logger()("No type problems found") }
            else -> TaskResult.Failed(errors.lineSequence().firstOrNull(String::isNotBlank) ?: "mypy stopped unexpectedly")
        }
    }

    private fun describe(problem: BuildDiagnostic): String {
        val at = problem.location ?: return problem.message
        val file = runCatching { dir.relativize(Paths.get(at.path)).toString() }.getOrDefault(at.path)
        return "$file:${at.line}: ${problem.message}"
    }

    companion object {
        /** A problem from one line of `codeassist_types`: severity, path, line, column, code and message. */
        fun parse(line: String): BuildDiagnostic? {
            val fields = line.split('\t', limit = 6)
            if (fields.size != 6) return null
            fun position(index: Int) = fields[index].toIntOrNull()?.takeIf { it > 0 } ?: -1
            return BuildDiagnostic(
                severity = when (fields[0]) {
                    "error" -> BuildSeverity.ERROR
                    "note" -> BuildSeverity.INFO
                    else -> BuildSeverity.WARNING
                },
                message = fields[5],
                kind = DiagnosticKind.LINT,
                source = "mypy",
                location = DiagnosticLocation(fields[1], position(2), position(3)),
                code = fields[4].ifEmpty { null },
            )
        }
    }
}
