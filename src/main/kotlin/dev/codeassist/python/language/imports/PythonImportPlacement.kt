package dev.codeassist.python.language.imports

/**
 * Determines where a new import statement should be inserted.
 *
 * Places imports after the module docstring, if present, and after the last
 * top-level import. If neither exists, inserts at the beginning of the file.
 */
internal object PythonImportPlacement {

    private val TOP_IMPORT = Regex("""(?:import|from)\s+\S.*""")
    private val DOCSTRING_OPEN = Regex("\\A\\s*(\"\"\"|''')")

    /** Returns the insertion offset and the exact text to insert. */
    fun placement(source: String, statement: String): Pair<Int, String> {
        val lines = source.split("\n")
        val starts = IntArray(lines.size)

        var offset = 0
        for (i in lines.indices) {
            starts[i] = offset
            offset += lines[i].length + 1
        }

        // Find the last line of the module header: docstring followed by imports.
        var last = -1

        DOCSTRING_OPEN.find(source)?.let { match ->
            val quote = match.groupValues[1]
            val opening = source.indexOf(quote, match.range.first)
            val closing = source.indexOf(quote, opening + quote.length)

            if (closing >= 0) {
                last = source.substring(0, closing).count { it == '\n' }
            }
        }

        var i = 0
        while (i < lines.size) {
            // Remove CR from CRLF lines before matching the complete import line.
            if (TOP_IMPORT.matches(lines[i].removeSuffix("\r"))) {
                // Include the entire parenthesized import statement.
                var end = i

                if (lines[i].contains('(') && !lines[i].contains(')')) {
                    while (end < lines.lastIndex && !lines[end].contains(')')) {
                        end++
                    }
                }

                last = maxOf(last, end)
                i = end
            }

            i++
        }

        if (last < 0) {
            return 0 to "$statement\n"
        }

        val lineEnd = starts[last] + lines[last].length

        // Add a line break before the new import when the file has no trailing newline.
        return if (lineEnd < source.length) {
            (lineEnd + 1) to "$statement\n"
        } else {
            source.length to "\n$statement\n"
        }
    }
}

