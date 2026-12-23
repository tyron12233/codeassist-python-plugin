package dev.codeassist.python.language.imports

import dev.codeassist.python.language.diagnostics.PythonCheckWorker
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Reads import statements from a buffer through the check worker's "imports" operation.
 *
 * Keeps the result for the last text so callers using the same text share one request.
 * Failed requests are not cached, allowing the next call to retry.
 */
internal class PythonImportScan(private val worker: PythonCheckWorker) {

    private val lock = Mutex()

    private class Cached(
        val text: String,
        val refs: List<ImportRef>
    )

    @Volatile
    private var cache: Cached? = null

    /** Returns the imports in [text], or null if the worker cannot provide a result. */
    suspend fun refs(launcher: String, text: String): List<ImportRef>? = lock.withLock {
        cache?.let {
            if (it.text == text) return it.refs
        }

        val refs = worker.imports(launcher, text, TIMEOUT_MS)?.let(::parseImportLines) ?: return null
        cache = Cached(text, refs)
        refs
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}