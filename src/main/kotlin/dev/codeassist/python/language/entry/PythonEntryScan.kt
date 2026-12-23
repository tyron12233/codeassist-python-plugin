package dev.codeassist.python.language.entry

/**
 * Finds a module-level entry point in a `.py` file's source: an `if __name__ == "__main__":` guard, or a
 * top-level `asyncio.run(...)` call - the equivalent idiom for an `async def main()` script, which has no
 * reason to ever appear behind a guard (the guard exists to protect code from running on import; a module
 * that is only ever meant to run its coroutine already gets that from `asyncio.run` being the thing that
 * drives it).
 *
 * Line-based, not token-based, unlike the C# plugin's `CsMainScan` (which masks comments/strings before
 * scanning C#'s richer `Main`-method signature). Both idioms are required at zero indentation, so one nested
 * inside a class or function body - which would be the wrong thing to run as the module's entry point
 * anyway - is not matched. One spelled out inside a `#` comment or a triple-quoted string/docstring is NOT
 * distinguished from a real one and would be (harmlessly) reported too: the idiom essentially never appears
 * that way in practice, so this stops short of a real tokenizer.  Flagging rather than hiding this limitation. `
 * asyncio.run(...)` split across lines, or called through an aliased import (`import asyncio as aio`), is not matched either - same line-based trade-off.
 */
internal object PythonEntryScan {

    private val GUARD = Regex("""^if\s+__name__\s*==\s*(['"])__main__\1\s*:""")
    private val ASYNCIO_RUN = Regex("""^asyncio\.run\(.*""")

    private val CALL = Regex("""^([A-Za-z_]\w*)(\.\w+)*\s*\(""")
    private val KEYWORDS = setOf(
        "assert", "async", "await", "class", "def", "del", "elif", "except", "for", "from", "if", "import", "match",
        "not", "raise", "return", "try", "while", "with", "yield",
    )
    private val TRIPLE_QUOTE = Regex("\"\"\"|'''")

    private fun isEntryLine(line: String): Boolean =
        GUARD.containsMatchIn(line) || ASYNCIO_RUN.containsMatchIn(line)

    /**
     * Document offsets of each module-level entry line, in order. Usually zero or one per file.
     *
     * Split by hand rather than [String.lineSequence]: that method splits on "\r\n", "\n" or "\r" alike but
     * doesn't say which terminator it consumed, so a caller tracking offsets by adding a fixed `+ 1` per line
     * (as this used to) undercounts every line after a "\r\n" by one - offsets drift off the true position in
     * [text] on any CRLF file, which [PythonRunGutter] passes straight to
     * [lineOf] for the gutter mark's line number.
     */
    fun hits(text: String): List<Int> {
        val offsets = mutableListOf<Int>()
        var pos = 0

        while (pos <= text.length) {
            var end = pos
            while (end < text.length && text[end] != '\n' && text[end] != '\r') {
                end++
            }

            if (isEntryLine(text.substring(pos, end))) {
                offsets += pos
            }

            if (end >= text.length) break

            pos = if (text[end] == '\r' && end + 1 < text.length && text[end + 1] == '\n') {
                end + 2
            } else {
                end + 1
            }
        }

        return offsets
    }

    /** Whether [text] has at least one module-level entry line. Cheaper than `hits(text).isNotEmpty()`. */
    fun hasEntry(text: String): Boolean =
        text.lineSequence().any { isEntryLine(it) }

    /**
     * Offset of the first top-level call statement (`print("hi")`, `main()`), or null when there is none. Such a file
     * does something when run even without a guard. Text inside a triple-quoted string does not count.
     */
    fun scriptLine(text: String): Int? {
        var pos = 0
        var quote: String? = null

        for (line in text.split('\n')) {
            if (quote == null && CALL.find(line)?.let { it.groupValues[1] !in KEYWORDS } == true) return pos

            var at = 0
            while (true) {
                val next = quote?.let { line.indexOf(it, at) } ?: TRIPLE_QUOTE.find(line, at)?.range?.first ?: -1
                if (next < 0) break
                quote = if (quote != null) null else line.substring(next, next + 3)
                at = next + 3
            }
            pos += line.length + 1
        }

        return null
    }

    /** Zero-based document line containing [offset]. */
    fun lineOf(text: String, offset: Int): Int {
        var line = 0
        var i = 0
        val end = offset.coerceAtMost(text.length)

        while (i < end) {
            if (text[i] == '\n') line++
            i++
        }

        return line
    }
}

