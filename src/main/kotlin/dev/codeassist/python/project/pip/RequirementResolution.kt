package dev.codeassist.python.project.pip

/** What pip's index lookup answered for one distribution name. */
internal sealed interface IndexLookup {

    /** The index has the distribution, under [name] as the index spells it, at its newest [version]. */
    data class Found(val name: String, val version: String) : IndexLookup

    /**
     * No match: the name is not on the index, has no wheel for this device, or the index could not be reached. pip reports both with the same
     * "No matching distribution found" error, so the two are not told apart here.
     */
    data object Missing : IndexLookup
}

/**
 * Reads `pip index versions <name>`.
 *
 * Limitation: pip answers for one distribution name and has no lookup by import name. A second distribution that
 * provides the same import is therefore never returned, so ambiguity between providers cannot be detected here. Only
 * the first matching line is used. A zero exit with a `Name (version)` line is a match. The first line that matches
 * is used, so a warning printed before the answer does not hide it. A name must start with a letter or digit and a
 * version with a digit, so a pip warning is never taken for a distribution.
 */
internal fun parseIndexResult(exitCode: Int, output: String): IndexLookup {
    if (exitCode != 0) return IndexLookup.Missing

    val match = output.lineSequence()
        .firstNotNullOfOrNull { INDEX_LINE.find(it) }
        ?: return IndexLookup.Missing

    return IndexLookup.Found(match.groupValues[1], match.groupValues[2])
}

private val INDEX_LINE = Regex("""^([A-Za-z0-9][A-Za-z0-9._-]*) \((\d[^)\s]*)\s*\)""")

/** What a requirement quick fix adds, or why it adds nothing. */
internal sealed interface Resolution {

    /** Add [line] to the manifest. [name] is the distribution the line names, as its own metadata gives it. */
    data class Add(val name: String, val line: String) : Resolution

    /** Add nothing. [reason] is what the user is told. */
    data class Reject(val reason: String) : Resolution
}

/**
 * The requirement a quick fix adds for [dist]. Every dependency addition goes through here, so none can skip the check.
 *
 * Without an index answer nothing is added: the name is not known to be installable. With an answer, [verify] must
 * confirm the release provides the import. Only a verified release is added, under the name its own metadata gives,
 * pinned to the verified version. [verify] is not called without an answer.
 */
internal suspend fun resolveRequirement(
    dist: String,
    lookup: IndexLookup?,
    verify: suspend (IndexLookup.Found) -> Verdict,
): Resolution = when (lookup) {
    is IndexLookup.Found -> when (val verdict = verify(lookup)) {
        is Verdict.Verified -> Resolution.Add(verdict.name, verifiedRequirement(verdict))
        is Verdict.Refused -> Resolution.Reject(verdict.reason)
    }

    IndexLookup.Missing, null -> Resolution.Reject(
        "'$dist' was not found on the package index, or pip could not reach the index. Nothing was added.",
    )
}

