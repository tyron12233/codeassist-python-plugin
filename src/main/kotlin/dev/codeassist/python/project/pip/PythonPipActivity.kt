package dev.codeassist.python.project.pip

/**
 * Records what a successful `pip install` did with each wheel, based on pip's output.
 *
 * A package is downloaded when pip fetched its wheel from the index, 
 * and cached when pip used a wheel  already in its cache. Entries use the format "name version".
 */
internal data class PipActivity(
    val downloaded: List<String>,
    val cached: List<String>,
) {
    companion object {
        val NONE = PipActivity(emptyList(), emptyList())
    }
}

/** Result of a completed `pip install`: problems (empty on success) and package activity. */
internal data class PipRun(
    val problems: List<String>,
    val activity: PipActivity,
)

/** Matches a wheel filename and extracts its distribution name and version. */
private val WHEEL_FILE =
    Regex("""^([A-Za-z0-9][A-Za-z0-9._-]*?)-(\d[^-]*)(?:-[^-]+)?-[^-]+-[^-]+-[^-]+\.whl$""")

/**
 * Parses wheel activity from pip's output.
 *
 * Only actual wheel lines count:
 * - `Downloading <url> (size)`
 * - `Using cached <file>.whl (size)`
 *
 * Metadata lines such as `Using cached <file>.whl.metadata` are ignored because they do not represent  installed packages. 
 * If a package appears in both groups, it is reported as downloaded.
 */
internal fun parsePipActivity(output: String): PipActivity {
    val downloaded = LinkedHashSet<String>()
    val cached = LinkedHashSet<String>()

    for (raw in output.lineSequence()) {
        val line = raw.trim()

        when {
            line.startsWith("Downloading ") -> {
                val url = line.removePrefix("Downloading ").substringBefore(' ')
                val filename = url.substringBefore('?').substringAfterLast('/')
                wheelLabel(filename)?.let { downloaded += it }
            }

            line.startsWith("Using cached ") -> {
                val filename = line.removePrefix("Using cached ").substringBefore(' ')
                wheelLabel(filename)?.let { cached += it }
            }
        }
    }

    cached.removeAll(downloaded)
    return PipActivity(downloaded.toList(), cached.toList())
}

/** Converts a wheel filename into its distribution name and version. */
private fun wheelLabel(file: String): String? {
    val match = WHEEL_FILE.find(file) ?: return null
    return "${match.groupValues[1]} ${match.groupValues[2]}"
}

private const val LIST_LIMIT = 10

private fun listed(items: List<String>): String {
    val shown = items.take(LIST_LIMIT).joinToString(", ")
    return if (items.size > LIST_LIMIT) {
        "$shown and ${items.size - LIST_LIMIT} more"
    } else {
        shown
    }
}

/**
 * Builds a notice describing what pip installed.
 *
 * Returns null when pip's output contains no wheel filenames, avoiding claims about downloads or cache usage
 * that the output cannot support.
 */
internal fun activityNotice(name: String, activity: PipActivity): String? {
    val downloaded = activity.downloaded
    val cached = activity.cached

    return when {
        downloaded.isEmpty() && cached.isEmpty() -> null
        cached.isEmpty() -> "Downloaded and installed ${listed(downloaded)} for $name."
        downloaded.isEmpty() ->
            "Installed ${listed(cached)} for $name from the cache. Nothing was downloaded."
        else ->
            "Downloaded ${listed(downloaded)}. Used the cache for ${listed(cached)}. Installed for $name."
    }
}

/**
 * Builds the `pip install` command for [manifest] into [target].
 *
 * `--only-binary=:all:` prevents pip from falling back to source distributions. A package without a
 * compatible wheel therefore fails instead of starting a source build.
 */
internal fun pipInstallCommand(
    launcher: String,
    manifest: String,
    target: String,
): List<String> = listOf(
    launcher,
    "-m", "pip", "install",
    "--disable-pip-version-check",
    "--no-input",
    "--only-binary=:all:",
    "-r", manifest,
    "--target", target,
)

private val UNREACHABLE = Regex(
    """NameResolutionError|Failed to resolve|Max retries exceeded|Retrying \(|Connection (broken|refused|reset)|Temporary failure""",
    RegexOption.IGNORE_CASE,
)

private val NO_WHEEL_FOR =
    Regex("""(?:requirement |found for )([A-Za-z0-9][^\s(,]*)""")

/** Returns true when pip's output indicates that the package index could not be reached. */
internal fun pipReportsUnreachableIndex(output: String): Boolean =
    UNREACHABLE.containsMatchIn(output)

/** Returns true when pip reports that no matching distribution is available. */
internal fun pipReportsNoFileForRelease(output: String): Boolean =
    output.contains("from versions: none") ||
        output.contains("No matching distribution")

/** Extracts the requirement named in pip's output, or null when no requirement is identified. */
internal fun requirementNamedByPip(output: String): String? =
    NO_WHEEL_FOR.find(output)?.groupValues?.get(1)

/**
 * Produces a concise message for a failed installation.
 *
 * pip's full output belongs in the log. An unreachable index is checked first because pip can also
 * report packages as missing when the index cannot be reached.
 */
internal fun installFailureMessage(output: String, exitCode: Int): String {
    val requirement = requirementNamedByPip(output)

    return when {
        pipReportsUnreachableIndex(output) ->
            "Could not reach the package index. Check the network connection and try again. Nothing was installed."

        pipReportsNoFileForRelease(output) ->
            "No compatible wheel is available for ${requirement ?: "this package"} in the current Android environment. " +
                "Source-only releases are not built here, so nothing was installed."

        else ->
            "pip could not install the packages (exit $exitCode). Nothing was installed."
    }
}
