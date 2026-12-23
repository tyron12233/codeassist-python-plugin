package dev.codeassist.python.language.entry

/**
 * Finds what makes a `.py` file runnable: an entry point ([hits]), which is an `if __name__ == "__main__":` guard or a
 * top-level `asyncio.run(...)` call, or else any top-level call ([scriptLine]).
 *
 * It reads lines, not tokens. Only unindented lines count, so nothing inside a function or class matches. An entry
 * point written inside a triple-quoted string is reported too, and `asyncio` imported under another name is not.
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
     * Split by hand because [String.lineSequence] does not say whether a line ended in one character or two, and
     * the offsets have to be exact in a file with Windows line endings.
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

