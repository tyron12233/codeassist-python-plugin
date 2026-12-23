package dev.codeassist.python.language.diagnostics

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tells a diagnostics pass whether a newer one has started for the same file. Counted per file: one provider
 * serves every open file, and a pass over one must not discard another's findings.
 */
internal class LatestRequests {
    private val counter = AtomicLong(0)
    private val latest = ConcurrentHashMap<Any, Long>()

    fun next(file: Any): Long = counter.incrementAndGet().also { latest.merge(file, it, ::maxOf) }

    fun isLatest(file: Any, request: Long): Boolean = latest[file] == request
}
