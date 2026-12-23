package dev.codeassist.python.language.diagnostics

import dev.codeassist.python.sdk.PythonSdk
import dev.ide.platform.log.Logger
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Manages a long-lived `codeassist_check --serve` process for Python source checks.
 *
 * Requests run sequentially through a single worker. If a request exceeds its timeout,
 * the worker is stopped and restarted for the next request.
 *
 * The worker also shuts down after [IDLE_SHUTDOWN_MS] of inactivity to release memory.
 *
 * Protocol:
 * - Request: `<id> <byte length>\n`, followed by the UTF-8 source.
 * - Response: `<id> <status> <byte length>\n`, followed by the UTF-8 findings.
 * - Status `0` indicates that the check completed successfully.
 *
 * Startup:
 * `codeassist_check --serve` writes `READY` before accepting requests.
 * [start] waits for this handshake before sending the first request.
 */
internal class PythonCheckWorker(
    private val sdk: PythonSdk,
    private val log: Logger,
) {

    private class Worker(
        val process: Process,
        val input: InputStream,
        val output: OutputStream,
    )

    private val mutex = Mutex()
    private var nextId = 1L

    @Volatile
    private var worker: Worker? = null

    // Isolates worker-related jobs so an individual job failure does not cancel the others.
    // The entire scope is cancelled when the plugin is disposed.
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var idleJob: Job? = null

    /** Returns tab-separated findings, or null if the check could not complete. */
    suspend fun check(
        launcher: String,
        source: String,
        timeoutMs: Long,
    ): String? = request(launcher, source, timeoutMs, operation = null)

    /**
     * Returns the import statements in [source] as tab-separated lines:
     * `line TAB column TAB level TAB top-level name`.
     *
     * Returns null if the request could not complete.
     */
    suspend fun imports(
        launcher: String,
        source: String,
        timeoutMs: Long,
    ): String? = request(launcher, source, timeoutMs, operation = "imports")

    private suspend fun request(
        launcher: String,
        source: String,
        timeoutMs: Long,
        operation: String?,
    ): String? = mutex.withLock {
        idleJob?.cancel()

        val result: String?
        val elapsed = measureTimeMillis {
            result = coroutineScope {
                // Stop the worker if the request exceeds its timeout.
                // The blocked read then fails, causing the request to return null.
                val killer = launch(Dispatchers.Default) {
                    delay(timeoutMs)
                    log.warn("pyflakes worker did not answer within $timeoutMs ms; stopping it")
                    stop()
                }

                try {
                    withContext(Dispatchers.IO) {
                        exchange(launcher, source, operation)
                    }
                } finally {
                    killer.cancel()
                }
            }
        }

        log.debug(
            "pyflakes check: ${elapsed}ms, ${source.length} chars, " +
                "${if (result == null) "failed" else "ok"}"
        )

        scheduleIdleShutdown()
        result
    }

    /** Schedules worker shutdown after [IDLE_SHUTDOWN_MS] without another request. */
    private fun scheduleIdleShutdown() {
        idleJob = workerScope.launch {
            delay(IDLE_SHUTDOWN_MS)

            mutex.withLock {
                if (worker != null) {
                    log.debug("pyflakes worker idle for ${IDLE_SHUTDOWN_MS}ms; stopping it")
                    stop()
                }
            }
        }
    }

    /** Stops the worker and its idle timer when the plugin unloads. */
    fun dispose() {
        idleJob?.cancel()
        workerScope.cancel()
        stop()
    }

    /** Sends one request to the worker and reads its response. Runs on the IO dispatcher. */
    private fun exchange(
        launcher: String,
        source: String,
        operation: String?,
    ): String? {
        val current = try {
            worker?.takeIf { it.process.isAlive } ?: start(launcher).also { worker = it }
        } catch (e: IOException) {
            log.warn("could not start the pyflakes worker: ${e.message}")
            return null
        }

        val bytes = source.toByteArray(Charsets.UTF_8)
        val id = nextId++

        try {
            // Keep the default check request in its original two-field format.
            val requestHeader = if (operation == null) {
                "$id ${bytes.size}\n"
            } else {
                "$id ${bytes.size} $operation\n"
            }

            current.output.write(requestHeader.toByteArray(Charsets.US_ASCII))
            current.output.write(bytes)
            current.output.flush()

            val header = readLine(current.input).split(' ')
            if (header.size != 3 || header[0] != id.toString()) {
                log.warn("pyflakes worker answered out of order: $header")
                stop()
                return null
            }

            val status = header[1].toInt()
            val text = String(
                readFully(current.input, header[2].toInt()),
                Charsets.UTF_8,
            )

            if (status != 0) {
                log.warn("pyflakes worker check failed: $text")
                return null
            }

            return text
        } catch (e: IOException) {
            log.warn("pyflakes worker I/O failed: ${e.message}")
            stop()
            return null
        } catch (e: NumberFormatException) {
            log.warn("pyflakes worker sent a malformed header")
            stop()
            return null
        }
    }

    /** Starts the worker process and waits for its READY handshake. */
    private fun start(launcher: String): Worker {
        val process = ProcessBuilder(launcher, "-m", CHECK_MODULE, "--serve")
            .apply { environment().putAll(sdk.environment()) }
            .start()

        // Log stderr separately; it is not part of the worker protocol.
        val errors = Thread {
            try {
                process.errorStream.bufferedReader(Charsets.UTF_8).forEachLine {
                    log.warn("pyflakes worker: $it")
                }
            } catch (e: IOException) {
                // Stopping the worker closes this stream.
            }
        }

        errors.isDaemon = true
        errors.start()

        val started = Worker(
            process,
            process.inputStream.buffered(),
            process.outputStream,
        )

        // Register the process before waiting so the timeout handler can stop it.
        worker = started

        // Wait for the server loop to become ready before sending a request.
        // This uses the caller's request timeout rather than a separate startup timeout.
        val ready = readLine(started.input)
        if (ready != "READY") {
            stop()
            throw IOException("pyflakes worker did not send READY (got: $ready)")
        }

        return started
    }

    private fun stop() {
        worker?.process?.destroyForcibly()
        worker = null
    }

    private companion object {
        const val CHECK_MODULE = "codeassist_check"
        const val IDLE_SHUTDOWN_MS = 5 * 60 * 1000L
    }
}

/** Reads an ASCII protocol header line, excluding the trailing newline. */
private fun readLine(input: InputStream): String {
    val line = ByteArrayOutputStream()

    while (true) {
        val b = input.read()
        if (b < 0) throw IOException("the worker closed its output")
        if (b == '\n'.code) break

        line.write(b)
    }

    return String(line.toByteArray(), Charsets.US_ASCII)
}

/** Reads exactly [length] bytes from the worker stream. */
private fun readFully(input: InputStream, length: Int): ByteArray {
    val buffer = ByteArray(length)
    var done = 0

    while (done < length) {
        val n = input.read(buffer, done, length - done)
        if (n < 0) throw IOException("the worker closed its output")

        done += n
    }

    return buffer
}

