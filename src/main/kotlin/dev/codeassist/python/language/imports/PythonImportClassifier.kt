package dev.codeassist.python.language.imports

/**
 * Represents an import found by the parser.
 *
 * @property top Top-level import name.
 * @property line 1-based source line.
 * @property column 0-based character column.
 * @property level Number of leading dots: zero for absolute imports, positive for relative imports.
 */
internal data class ImportRef(
    val top: String,
    val line: Int,
    val column: Int,
    val level: Int,
)

/**
 * Parses the worker's import findings.
 *
 * Each line contains `line TAB column TAB level TAB top-level name`.
 * Malformed lines are skipped.
 */
internal fun parseImportLines(findings: String): List<ImportRef> =
    findings.lineSequence()
        .mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 4) return@mapNotNull null

            val lineNo = parts[0].toIntOrNull() ?: return@mapNotNull null
            val column = parts[1].toIntOrNull() ?: return@mapNotNull null
            val level = parts[2].toIntOrNull() ?: return@mapNotNull null

            ImportRef(parts[3], lineNo, column, level)
        }
        .toList()

/** Classification of a third-party import that needs a finding. */
internal enum class ImportKind {

    /** Its distribution is known, but the project does not declare it. */
    MISSING_REQUIREMENT,

    /** No evidence identifies its distribution. Reported without a fix. */
    UNIDENTIFIED,
}

/**
 * Represents a third-party import that needs a finding.
 *
 * [distribution] is set only for [ImportKind.MISSING_REQUIREMENT].
 */
internal data class ImportFinding(
    val top: String,
    val line: Int,
    val column: Int,
    val kind: ImportKind,
    val distribution: String?,
)

/**
 * Classifies imports, producing at most one finding per top-level name.
 *
 * Relative imports and imports already satisfied are excluded.
 *
 * Evidence is evaluated in this order:
 * 1. Standard-library names and local project modules ([isLocal]) are satisfied.
 * 2. Names declared by the project are satisfied, even if the package is not installed yet.
 * 3. Installed distribution metadata ([installed]) identifies the requirement.
 * 4. [knownDistributions] provides a known import-to-distribution mapping.
 * 5. Otherwise, the import is unidentified. No distribution is guessed from its import name.
 *
 * [declared] contains normalized names; see [normalize].
 */
internal fun classifyImports(
    refs: List<ImportRef>,
    stdlib: Set<String>,
    isLocal: (String) -> Boolean,
    installed: Map<String, String>,
    declared: Set<String>,
    knownDistributions: Map<String, String>,
): List<ImportFinding> {
    val seen = HashSet<String>()
    val findings = ArrayList<ImportFinding>()

    for (ref in refs) {
        if (ref.level > 0 || ref.top.isEmpty()) continue
        if (!seen.add(ref.top)) continue
        if (ref.top in stdlib || isLocal(ref.top)) continue
        if (normalize(ref.top) in declared) continue

        val distribution = installed[ref.top] ?: knownDistributions[ref.top]

        if (distribution == null) {
            findings += ImportFinding(
                ref.top,
                ref.line,
                ref.column,
                ImportKind.UNIDENTIFIED,
                null,
            )
        } else if (normalize(distribution) !in declared) {
            findings += ImportFinding(
                ref.top,
                ref.line,
                ref.column,
                ImportKind.MISSING_REQUIREMENT,
                distribution,
            )
        }
    }

    return findings
}

/**
 * Returns the text offset for a source position.
 *
 * [line] is 1-based and [column] is 0-based. The resulting offset is clamped
 * to the bounds of [text].
 */
internal fun importOffset(text: String, line: Int, column: Int): Int {
    var start = 0
    var current = 1

    while (current < line) {
        val next = text.indexOf('\n', start)
        if (next < 0) break

        start = next + 1
        current++
    }

    return (start + column).coerceIn(0, text.length)
}

/** Reads non-empty import names from a distribution's `top_level.txt` file. */
internal fun installedImportNames(topLevel: String): List<String> =
    topLevel.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()

/**
 * Builds an import-name-to-distribution-name map from installed distributions.
 *
 * Each pair contains a distribution name and its `top_level.txt` contents.
 */
internal fun installedDistributions(
    distributions: List<Pair<String, String>>,
): Map<String, String> = buildMap {
    for ((distribution, topLevel) in distributions) {
        for (name in installedImportNames(topLevel)) {
            putIfAbsent(name, distribution)
        }
    }
}

/**
 * Reads the distribution name from a `Name:` header in a `METADATA` file.
 *
 * Preserves the original case and separators.
 */
internal fun metadataDistributionName(metadata: String): String? =
    metadata.lineSequence()
        .firstOrNull { it.startsWith("Name:") }
        ?.substringAfter(':')
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

/**
 * Maps common import names to their distribution names when the names differ.
 *
 * Names not listed here are never guessed.
 */
internal val DISTRIBUTIONS: Map<String, String> = mapOf(
    "yaml" to "PyYAML",
    "PIL" to "Pillow",
    "cv2" to "opencv-python",
    "bs4" to "beautifulsoup4",
    "dateutil" to "python-dateutil",
    "dotenv" to "python-dotenv",
    "jwt" to "PyJWT",
    "sklearn" to "scikit-learn",
    "Crypto" to "pycryptodome",
    "serial" to "pyserial",
    "attr" to "attrs",
    "magic" to "python-magic",
)

/** Normalizes a distribution name using pip's lowercase and separator rules. */
internal fun normalize(name: String): String =
    name.lowercase().replace(SEPARATORS, "-")

private val SEPARATORS = Regex("""[-_.]+""")

