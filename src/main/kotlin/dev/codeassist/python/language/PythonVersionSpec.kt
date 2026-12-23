package dev.codeassist.python.language

/**
 * A minimal, dependency-free check of PEP 621's `requires-python` (e.g. `">=3.9,<4.0"`) against the bundled
 * interpreter's release.
 *
 * Supports `==`, `!=`, `<=`, `>=`, `<`, `>`, and `~=` on dotted release segments (`1.2.3`) — the operators
 * used by the overwhelming majority of real `requires-python` values. This is deliberately NOT a full PEP 440
 * implementation: pre-releases, post-releases, local versions, and wildcard segments (`3.9.*`) are not
 * understood. An unparseable clause, or any part of a spec this doesn't recognize, is treated as satisfied
 * rather than guessed at. This only ever warns on a confirmed mismatch, never a misunderstood one.
 */
internal object PythonVersionSpec {

    private val OPERATORS = listOf("~=", "==", "!=", "<=", ">=", "<", ">")

    /**
     * Returns true when [version] (e.g. `"3.14.10"`) satisfies every comma-separated clause of [spec]
     * (e.g. `">=3.9,<4.0"`). An unparseable spec or version is treated as satisfied; see the class KDoc.
     */
    fun satisfies(spec: String, version: String): Boolean {
        val release = parseRelease(version) ?: return true
        return spec.split(',').all { clause -> satisfiesClause(clause.trim(), release) }
    }

    private fun satisfiesClause(clause: String, release: List<Int>): Boolean {
        if (clause.isEmpty()) return true

        val op = OPERATORS.firstOrNull { clause.startsWith(it) } ?: return true
        val target = parseRelease(clause.removePrefix(op).trim()) ?: return true
        val cmp = compareReleases(release, target)

        return when (op) {
            "==" -> cmp == 0
            "!=" -> cmp != 0
            "<=" -> cmp <= 0
            ">=" -> cmp >= 0
            "<" -> cmp < 0
            ">" -> cmp > 0

            // "Compatible release": >= target, == target with its last segment free.
            // ~=3.9 allows 3.9, 3.10, ... but not 4.0.
            // ~=3.9.1 allows 3.9.1, 3.9.2, ... but not 3.10.
            // Requires at least two segments.
            "~=" -> target.size >= 2 &&
                cmp >= 0 &&
                compareReleases(release, upperBoundExclusive(target)) < 0

            else -> true
        }
    }

    private fun upperBoundExclusive(target: List<Int>): List<Int> =
        target.dropLast(1).toMutableList().also { it[it.size - 1] = it.last() + 1 }

    private fun compareReleases(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val cmp = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
            if (cmp != 0) return cmp
        }
        return 0
    }

    /**
     * Extracts the leading dotted-digit prefix only:
     * `"3.14.10-17"` becomes `[3, 14, 10]`, and `"3.9"` becomes `[3, 9]`.
     * Returns null when [text] doesn't start with a digit.
     */
    private fun parseRelease(text: String): List<Int>? {
        val prefix = text.takeWhile { it.isDigit() || it == '.' }.trimEnd('.')
        if (prefix.isEmpty() || !prefix[0].isDigit()) return null

        return prefix.split('.')
            .mapNotNull { it.toIntOrNull() }
            .takeIf { it.isNotEmpty() }
    }
}

