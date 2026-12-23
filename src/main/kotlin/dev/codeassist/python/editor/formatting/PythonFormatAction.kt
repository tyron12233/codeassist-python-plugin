package dev.codeassist.python.editor.formatting

import dev.codeassist.python.build.ProcessCancellation
import dev.codeassist.python.build.killableProcess
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.platform.log.Logger
import dev.ide.platform.notify.UserMessages
import dev.ide.platform.notify.warn
import dev.ide.plugin.action.ActionEffect
import dev.ide.plugin.action.ActionPlaces
import dev.ide.plugin.action.ActionResult
import dev.ide.plugin.action.IdeAction
import dev.ide.plugin.action.SimpleAction
import dev.ide.plugin.action.TextEdit
import java.io.File
import java.io.IOException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Provides the editor action for formatting Python files with Black.
 *
 * Formatting failures are reported through [messages], while full stderr output
 * is written to [log].
 */
class PythonFormatAction(
    private val sdk: PythonSdk,
    private val log: Logger,
    private val messages: UserMessages?,
) : IdeAction by SimpleAction(
    id = "python.format",
    text = "Format with Black",
    places = setOf(ActionPlaces.EDITOR),
    visible = { ctx ->
        ctx.activeFilePath?.endsWith(".py") == true
    },
    onPerform = { ctx ->
        val text = ctx.documentText ?: return@SimpleAction ActionResult.NONE
        val launcher = sdk.launcher ?: return@SimpleAction ActionResult.NONE
        val lineLength = lineLengthFor(ctx.activeFilePath?.toString())

        val outcome = withTimeoutOrNull(FORMAT_TIMEOUT_MS) {
            killableProcess { cancellation ->
                runBlack(
                    sdk,
                    log,
                    launcher.toString(),
                    text,
                    lineLength,
                    cancellation,
                )
            }
        }

        when (outcome) {
            null -> {
                messages?.warn(
                    "Black did not finish within ${FORMAT_TIMEOUT_MS / 1000} seconds, " +
                        "so the file was not formatted."
                )
                ActionResult.NONE
            }

            is BlackOutcome.Failed -> {
                messages?.warn("Black could not format this file: ${outcome.reason}")
                ActionResult.NONE
            }

            is BlackOutcome.Formatted ->
                if (outcome.text == text) {
                    ActionResult.NONE
                } else {
                    ActionResult.effect(
                        ActionEffect.ApplyEdits(
                            TextEdit.replace(0, text.length, outcome.text)
                        )
                    )
                }
        }
    },
) {
    private companion object {
        const val FORMAT_TIMEOUT_MS = 15_000L
    }
}

private sealed interface BlackOutcome {

    class Formatted(val text: String) : BlackOutcome

    class Failed(val reason: String) : BlackOutcome
}

private const val DEFAULT_LINE_LENGTH = 88

/** Builds the Black command that reads source from stdin and writes formatted code to stdout. */
private fun blackCommand(lineLength: Int): String =
    "import black, sys; sys.stdout.write(black.format_str(sys.stdin.read(), mode=black.Mode(line_length=$lineLength)))"

/**
 * Finds the nearest `pyproject.toml` above [activeFile] and reads its Black line length.
 *
 * Returns Black's default when no configuration or valid setting is found.
 */
private fun lineLengthFor(activeFile: String?): Int {
    var dir: File? = activeFile?.let { File(it).parentFile }

    while (dir != null) {
        val pyproject = File(dir, "pyproject.toml")

        if (pyproject.isFile) {
            return runCatching {
                readLineLength(pyproject.readText())
            }.getOrNull() ?: DEFAULT_LINE_LENGTH
        }

        dir = dir.parentFile
    }

    return DEFAULT_LINE_LENGTH
}

/**
 * Reads the `line-length` setting from the `[tool.black]` TOML table.
 *
 * This is a focused reader for that setting, not a general TOML parser.
 */
private fun readLineLength(toml: String): Int? {
    val table = Regex("""(?ms)^\[tool\.black\]\s*$(.*?)(?=^\[|\z)""")
        .find(toml)
        ?.groupValues
        ?.get(1)
        ?: return null

    return Regex("""(?m)^\s*line-length\s*=\s*(\d+)""")
        .find(table)
        ?.groupValues
        ?.get(1)
        ?.toIntOrNull()
}

/**
 * Runs Black against [text] and returns either the formatted source or a failure reason.
 */
private fun runBlack(
    sdk: PythonSdk,
    log: Logger,
    launcher: String,
    text: String,
    lineLength: Int,
    cancellation: ProcessCancellation,
): BlackOutcome {
    val process = try {
        ProcessBuilder(launcher, "-c", blackCommand(lineLength))
            .apply { environment().putAll(sdk.environment()) }
            .start()
    } catch (e: IOException) {
        log.warn("black could not start: ${e.message}")
        return BlackOutcome.Failed("the Python interpreter could not start")
    }

    cancellation.attach(process)

    // Drain stderr separately so a full stderr pipe cannot block stdout reading.
    val errors = StringBuilder()
    val drain = Thread {
        try {
            errors.append(
                process.errorStream.bufferedReader(Charsets.UTF_8).readText()
            )
        } catch (e: IOException) {
            // Cancellation closes this stream. Preserve whatever was already read.
        }
    }

    drain.isDaemon = true
    drain.start()

    return try {
        process.outputStream.use {
            it.write(text.toByteArray(Charsets.UTF_8))
        }

        val out = process.inputStream.bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }

        val exitCode = process.waitFor()
        drain.join()

        if (exitCode != 0) {
            log.warn("black failed: $errors")
            BlackOutcome.Failed(lastLine(errors.toString()))
        } else {
            BlackOutcome.Formatted(out)
        }
    } catch (e: IOException) {
        if (cancellation.isCancelled) {
            BlackOutcome.Failed("the format was cancelled")
        } else {
            log.warn("black I/O failed: ${e.message}")
            BlackOutcome.Failed("the process stopped responding (${e.message})")
        }
    }
}

/** Returns the last non-blank line of Black's stderr, or a fallback error message. */
private fun lastLine(stderr: String): String =
    stderr.lines()
        .lastOrNull { it.isNotBlank() }
        ?.trim()
        ?: "black exited with an error"

