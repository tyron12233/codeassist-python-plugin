package dev.codeassist.python.build

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tracks a child process and terminates it when the host cancels the Run action.
 */
internal class ProcessCancellation {

    private var process: Process? = null
    private var cancelled = false
    private var finished = false

    val isCancelled: Boolean
        @Synchronized get() = cancelled

    @Synchronized
    fun attach(process: Process) {
        if (cancelled) {
            process.destroyForcibly()
        } else {
            this.process = process
        }
    }

    @Synchronized
    fun cancel() {
        if (finished) return

        cancelled = true
        process?.destroyForcibly()
    }

    @Synchronized
    fun finish() {
        finished = true
        process = null
    }
}

/**
 * Runs a blocking process operation on the IO dispatcher.
 *
 * Cancels the associated process when the calling coroutine is cancelled.
 */
internal suspend fun <T> killableProcess(
    block: (ProcessCancellation) -> T,
): T = coroutineScope {
    val cancellation = ProcessCancellation()

    val watcher = launch(
        Dispatchers.Default,
        start = CoroutineStart.UNDISPATCHED,
    ) {
        try {
            awaitCancellation()
        } finally {
            cancellation.cancel()
        }
    }

    try {
        withContext(Dispatchers.IO) {
            block(cancellation)
        }
    } finally {
        cancellation.finish()
        watcher.cancel()
    }
}
