package dev.codeassist.python.build

import dev.codeassist.python.language.entry.PythonMains
import dev.codeassist.python.language.entry.PythonTestScan
import dev.codeassist.python.project.PythonModuleType
import dev.codeassist.python.project.pip.PythonPackages
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.build.AlwaysRun
import dev.ide.build.BuildContext
import dev.ide.build.RunAction
import dev.ide.build.RunConsole
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import dev.ide.build.TestDeclaration
import dev.ide.build.TestProvider
import dev.ide.build.TestReport
import dev.ide.lang.LanguageId
import dev.ide.model.Module
import dev.ide.model.Project
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Python tests in the gutter, the Run picker and the Run screen's Tests tab.
 *
 * pytest runs them when the project has it installed, `unittest` otherwise; either way through the bundled
 * `codeassist_test` module, whose events become [TestReport] records.
 *
 * A suite is a test file's dotted path in the module (`tests.test_api`); a target is a suite, or `suite#name`
 * for a function, a `Class` or a `Class.method` in it, which is also what a re-run sends back.
 */
internal class PythonTestProvider(private val sdk: PythonSdk) : TestProvider {

    override val id = ID
    override val displayName = "Python tests"
    override val languages = setOf(LanguageId("python"))

    override fun appliesTo(module: Module): Boolean =
        module.type.id == PythonModuleType.ID && dirOf(module).let { PythonMains.testFiles(it, hasPytest(sdk, it)) }.isNotEmpty()

    override fun tests(module: Module, path: String, text: String): List<TestDeclaration> {
        if (module.type.id != PythonModuleType.ID) return emptyList()
        val dir = dirOf(module)
        val file = Paths.get(path)
        val pytest = hasPytest(sdk, dir)
        if (!file.startsWith(dir) || !PythonMains.isTestFile(file, pytest)) return emptyList()

        val suite = suiteOf(dir, file)
        val declared = PythonTestScan.targets(text, dir, pytest = pytest).map {
            TestDeclaration(it.name, it.offset, "$suite#${it.name}", group = it.isClass)
        }
        // The file itself, on its first line; the IDE's "Run tests in this file" runs this one.
        val firstLineIsFree = declared.isNotEmpty() && '\n' in text.take(declared.first().offset)
        return if (firstLineIsFree) listOf(TestDeclaration(suite, 0, suite, group = true)) + declared else declared
    }

    override fun run(module: Module, targets: List<String>, project: Project, ctx: BuildContext): RunAction {
        val console = RunConsole("Python tests · ${module.name}")
        val task = RunPythonTests(TaskName(":${module.name}:$ID"), dirOf(module), targets, sdk, console)
        return RunAction("> Python tests ${module.name}", PythonTaskGraph(listOf(task))).also { it.console = console }
    }

    companion object {
        const val ID = "pythonTest"

        fun suiteOf(dir: Path, file: Path): String =
            dir.relativize(file).joinToString(".") { it.toString() }.removeSuffix(".py")

        fun hasPytest(sdk: PythonSdk, dir: Path): Boolean =
            Files.isDirectory(PythonPackages.stagedDir(sdk.home, dir).resolve("pytest"))

        private fun dirOf(module: Module): Path = Paths.get(module.dir.path)
    }
}

private class RunPythonTests(
    override val name: TaskName,
    private val dir: Path,
    private val targets: List<String>,
    private val sdk: PythonSdk,
    private val console: RunConsole,
) : Task, AlwaysRun {
    override val inputs: TaskInputs get() = TaskInputsImpl()
    override val outputs: TaskOutputs get() = TaskOutputsImpl()

    override suspend fun execute(ctx: TaskContext): TaskResult {
        val io = console.io
        val out: (String) -> Unit = io?.let { it::stdout } ?: { text -> ctx.logger()(text.trimEnd()) }
        io?.started()
        out(TestReport.run(PythonTestProvider.ID))
        val code = try {
            runTests(out)
        } catch (e: IOException) {
            out(TestReport.suiteFailed("", e.message ?: "Python could not be started"))
            out(TestReport.finished())
            1
        }
        io?.exited(code)
        return if (code == 0) TaskResult.Success else TaskResult.Failed("Python tests failed")
    }

    private suspend fun runTests(out: (String) -> Unit): Int {
        val pytest = PythonTestProvider.hasPytest(sdk, dir)
        val wanted = targets.ifEmpty { PythonMains.testFiles(dir, pytest).map { PythonTestProvider.suiteOf(dir, it) } }
        if (wanted.isEmpty()) {
            out(TestReport.finished(noTests = true))
            return 0
        }

        val runner = if (pytest) "pytest" else "unittest"
        val events = PythonTestEvents(out)
        // Held until the run ends, so an install meanwhile does not delete the packages under it.
        val lease = PythonPackages.acquire(sdk.home, dir)
        val exit = try {
            killableProcess { cancellation ->
                val process = sdk.python(listOf("-m", "codeassist_test", runner) + wanted)
                    .directory(dir.toFile())
                    .redirectErrorStream(true)
                    .apply {
                        environment()["PYTHONUNBUFFERED"] = "1"
                        lease?.let { environment()["PYTHONPATH"] = it.path.toString() }
                    }
                    .start()
                cancellation.attach(process)
                runCatching { process.outputStream.close() }
                try {
                    process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine(events::line)
                } catch (e: IOException) {
                    if (!cancellation.isCancelled) throw e
                }
                process.waitFor()
            }
        } finally {
            lease?.close()
        }

        if (!events.finished) {
            // A test that ends the process (os._exit, a native crash) takes the runner with it.
            out(TestReport.suiteFailed("", "The test process ended early with exit code $exit"))
            out(TestReport.finished())
            return if (exit == 0) 1 else exit
        }
        return exit
    }
}
