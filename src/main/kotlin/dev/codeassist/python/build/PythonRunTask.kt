package dev.codeassist.python.build


import dev.codeassist.python.project.pip.PythonPackages
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.build.AlwaysRun
import dev.ide.build.ProgramIo
import dev.ide.build.RunConsole
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/**
 * Executes Python programs and connects their standard streams to the Run console.
 *
 * Uses the module's active package environment when available. Process output
 * is read as UTF-8, while console input is forwarded on a separate thread.
 *
 * Processes support cancellation and always release their package-generation
 * lease after execution.
 */
internal class PythonRunTask(
    override val name: TaskName,
    private val dir: Path,
    private val arguments: List<String>,
    private val title: String,
    private val sdk: PythonSdk,
    private val console: RunConsole,
    private val stdinFile: Path? = null,
    /** Module directory used to resolve the active package environment. */
    private val moduleDir: Path? = null
) : Task, AlwaysRun {

    override val inputs: TaskInputs
        get() = TaskInputsImpl()

    override val outputs: TaskOutputs
        get() = TaskOutputsImpl()

    override suspend fun execute(ctx: TaskContext): TaskResult {
        when (val status = sdk.prepare()) {
            is PythonSdk.Status.Unavailable ->
                return TaskResult.Failed(status.reason)

            is PythonSdk.Status.Ready ->
                ctx.logger()("Python ${status.version}")
        }

        val launcher = sdk.launcher
            ?: return TaskResult.Failed(
                "The Python interpreter is not packaged in this plugin."
            )

        if (!dir.toFile().isDirectory) {
            return TaskResult.Failed("Working directory not found: $dir")
        }

        if (stdinFile != null && !stdinFile.toFile().isFile) {
            return TaskResult.Failed(
                "Standard input file not found: $stdinFile"
            )
        }

        val io: ProgramIo? = console.io

        // Keep the active package generation alive until the process exits.
        // Concurrent installations and cleanup cannot remove a leased generation.
        val lease = moduleDir?.let {
            PythonPackages.acquire(sdk.home, it)
        }

        val exitCode = try {
            killableProcess { cancellation ->
                val process = ProcessBuilder(
                    listOf(launcher.toString()) + arguments
                )
                    .directory(dir.toFile())
                    .redirectErrorStream(true)
                    .apply {
                        // A configured input file replaces console input.
                        if (stdinFile != null) {
                            redirectInput(stdinFile.toFile())
                        }

                        environment().putAll(sdk.environment())
                        environment()["PYTHONUNBUFFERED"] = "1"

                        // Use the staged package copy so compiled extension modules
                        // can be imported from the active project environment.
                        if (lease != null) {
                            environment()["PYTHONPATH"] = lease.path.toString()
                        }
                    }
                    .start()

                cancellation.attach(process)
                io?.started()

                val stdin = if (stdinFile == null) io?.stdin else null

                val forwarder = if (stdin == null) {
                    runCatching { process.outputStream.close() }
                    null
                } else {
                    forwardInput(stdin, process.outputStream)
                }

                val reader = InputStreamReader(
                    process.inputStream,
                    StandardCharsets.UTF_8
                )

                val buffer = CharArray(OUTPUT_BUFFER_CHARS)

                try {
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break

                        if (count > 0) {
                            val output = String(buffer, 0, count)

                            if (io != null) {
                                io.stdout(output)
                            } else {
                                ctx.logger()(output)
                            }
                        }
                    }
                } catch (e: IOException) {
                    if (!cancellation.isCancelled) throw e
                }

                val code = process.waitFor()

                // Closing the console stream is expected to release a blocked read.
                // This behavior has not been verified against every host implementation.
                if (stdin != null) {
                    runCatching { stdin.close() }
                }

                forwarder?.join(FORWARDER_JOIN_MS)

                code
            }
        } finally {
            lease?.close()
        }

        io?.exited(exitCode)

        if (io == null) {
            ctx.logger()("Process finished with exit code $exitCode")
        }

        return if (exitCode == 0) {
            TaskResult.Success
        } else {
            TaskResult.Failed("$title exited with code $exitCode")
        }
    }

    /**
     * Forwards console input independently of output reading.
     *
     * Uses a daemon thread so blocked input reads cannot prevent
     * the process output stream from being consumed.
     */
    private fun forwardInput(
        from: InputStream,
        to: OutputStream
    ): Thread {
        return Thread({
            try {
                val buffer = ByteArray(INPUT_BUFFER_BYTES)

                while (true) {
                    val count = from.read(buffer)
                    if (count < 0) break

                    to.write(buffer, 0, count)
                    to.flush()
                }
            } catch (_: IOException) {
                // The process may have exited and closed its input stream.
            } finally {
                runCatching { to.close() }
            }
        }, "python-run-stdin").apply {
            isDaemon = true
            start()
        }
    }

    private companion object {
        const val OUTPUT_BUFFER_CHARS = 4096
        const val INPUT_BUFFER_BYTES = 4096
        const val FORWARDER_JOIN_MS = 1_000L
    }
}
