package dev.codeassist.python.language.diagnostics

import dev.codeassist.python.project.pip.PythonPackageInstaller
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.analysis.AnalysisTarget
import dev.ide.analysis.AnalyzerId
import dev.ide.analysis.Codes
import dev.ide.analysis.Diagnostic
import dev.ide.analysis.DiagnosticProvider
import dev.ide.analysis.DiagnosticSource
import dev.ide.analysis.DiagnosticTag
import dev.ide.lang.LanguageId
import dev.ide.lang.dom.Severity
import dev.ide.lang.dom.TextRange
import dev.ide.platform.log.Logger
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay

/**
 * pyflakes findings for the open buffer, run by the bundled interpreter.
 *
 * The IDE merges these with the language server's syntax errors, so a file can show a syntax error and
 * several pyflakes warnings at once. A file that does not parse yields nothing from here.
 *
 * Also the lazy trigger for installing a module's `requirements.txt`: the first diagnostics pass over a
 * module with an out-of-date manifest starts a background install, mirroring the C# plugin's
 * `CsDiagnosticProvider` calling its restorer's `pending()`/`restoreInBackground()`. [PythonPackageWatcher]
 * is the other trigger, for a save that happens with no file open to analyze.
 */
internal class PythonPyflakesProvider(
    private val sdk: PythonSdk,
    private val log: Logger,
    private val installer: PythonPackageInstaller,
    /** Shared with the missing-requirement provider, so both use one interpreter process. */
    private val worker: PythonCheckWorker,
) : DiagnosticProvider {

    override val id = "python.pyflakes"
    override val languages = setOf(LanguageId("python"))

    private val analyzer = AnalyzerId("pyflakes")
    private val latestRequest = AtomicLong(0)

    // Single-slot cache keyed by exact buffer text: an edit that changes nothing semantically (caret move,
    // undo back to the same text) re-triggers analysis but shouldn't re-spawn/re-ask the worker for an
    // identical source. One slot, not one per file: this provider instance is shared across every open
    // file, so the cache only helps the most recently analyzed one - the common case is a single active
    // editor. Text+result held in one object so a concurrent diagnose() for another file can never observe
    // one updated without the other (two separate @Volatile fields could race between the two writes).
    private class Cached(val text: String, val result: List<Diagnostic>)

    @Volatile
    private var cache: Cached? = null

    /** Stops the pyflakes worker process. Call when the plugin unloads. */
    fun dispose() = worker.dispose()

    // Tier: per-file. The check reads only this buffer, so it needs neither the resolver nor the index.
    // Checks go to one persistent worker process, and an edit that arrives during the debounce wait supersedes this one.
    override suspend fun diagnose(target: AnalysisTarget): List<Diagnostic> {
        val launcher = sdk.launcher ?: return emptyList()
        val text = target.parsed.text().toString()
        target.checkCanceled()

        val moduleDir = Paths.get(target.module.dir.path)
        if (installer.pending(moduleDir)) installer.installInBackground(moduleDir)

        // Any request, cached or not, supersedes one still waiting in its debounce, so a stale request cannot
        // publish results for text that is no longer current.
        val request = latestRequest.incrementAndGet()

        cache?.let { if (it.text == text) return it.result }

        // Debounce: wait, then drop this request if a newer one arrived during the wait.
        // ⚠️ UNVERIFIED: that the host accepts an empty result from a superseded request without clearing newer diagnostics.
        delay(DEBOUNCE_MS)
        if (request != latestRequest.get()) return emptyList()
        target.checkCanceled()

        val findings = worker.check(launcher.toString(), text, TIMEOUT_MS) ?: return emptyList()
        target.checkCanceled()

        // A newer request arrived while this check ran: its answer is the one to publish, not this one.
        if (request != latestRequest.get()) return emptyList()

        val starts = lineStarts(text)
        val diagnostics = findings.lineSequence().mapNotNull { line ->
            val parts = line.split('\t', limit = 4)
            if (parts.size < 4) return@mapNotNull null

            val lineNo = parts[0].toIntOrNull() ?: return@mapNotNull null
            val column = parts[1].toIntOrNull() ?: 0
            val kind = parts[2]
            val message = parts[3]
            val start = offsetOf(starts, text, lineNo, column)

            // The statement start is what pyflakes reports for an import. Underline the imported name in it.
            val range = (
                if (kind == "UnusedImport") {
                    importedName(message)?.let { boundNameRange(text, start, it) }
                } else {
                    null
                }
            ) ?: TextRange(start, identifierEnd(text, start))

            Diagnostic(
                range = range,
                severity = if (kind == "SyntaxError") Severity.ERROR else Severity.WARNING,
                message = message,
                source = DiagnosticSource.Analyzer(analyzer),
                code = codeFor(kind),
                tags = if (kind == "UnusedImport" || kind == "UnusedVariable") {
                    setOf(DiagnosticTag.UNUSED)
                } else {
                    emptySet()
                },
            )
        }.toList()

        cache = Cached(text, diagnostics)
        return diagnostics
    }

    /** Offset of the first character of each line. */
    private fun lineStarts(text: String): IntArray {
        val starts = mutableListOf(0)
        text.forEachIndexed { i, c ->
            if (c == '\n') starts.add(i + 1)
        }
        return starts.toIntArray()
    }

    private fun offsetOf(starts: IntArray, text: String, line: Int, column: Int): Int {
        val index = (line - 1).coerceIn(0, starts.lastIndex)
        return (starts[index] + column).coerceIn(0, text.length)
    }

    /** The name an unused-import message refers to: `'os' imported but unused` gives `os`. */
    private fun importedName(message: String): String? {
        val quoted = Regex("'([^']+)'").find(message)?.groupValues?.get(1) ?: return null
        val bound = if (" as " in quoted) quoted.substringAfter(" as ") else quoted.substringAfterLast('.')
        return bound.takeIf { it.isNotEmpty() }
    }

    /** Range of [name] as a whole word on the line that starts at [from], or null when it is not on that line. */
    private fun boundNameRange(text: String, from: Int, name: String): TextRange? {
        val lineEnd = text.indexOf('\n', from).let { if (it < 0) text.length else it }
        val match = Regex("\\b${Regex.escape(name)}\\b").find(text.substring(from, lineEnd)) ?: return null
        val start = from + match.range.first
        return TextRange(start, start + name.length)
    }

    /** End of the identifier at [start], so the underline covers the name rather than the whole line. */
    private fun identifierEnd(text: String, start: Int): Int {
        var end = start
        while (end < text.length && (text[end].isLetterOrDigit() || text[end] == '_')) {
            end++
        }
        return if (end == start) minOf(start + 1, text.length) else end
    }

    /** The shared code for a pyflakes kind, so code-keyed fixes from other sources can match it. Other kinds keep theirs. */
    private fun codeFor(kind: String): String = when (kind) {
        "UnusedImport" -> Codes.UNUSED_IMPORT
        "UndefinedName" -> Codes.UNRESOLVED_REFERENCE
        "UnusedVariable" -> Codes.UNUSED_LOCAL
        else -> kind
    }

    companion object {
        private const val TIMEOUT_MS = 10_000L
        private const val DEBOUNCE_MS = 300L
    }
}

