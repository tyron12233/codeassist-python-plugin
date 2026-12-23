package dev.codeassist.python.project.pip

import dev.codeassist.python.language.imports.metadataDistributionName
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** The largest download the verifier accepts. A candidate above it is stopped while it downloads. */
internal const val MAX_DOWNLOAD_BYTES = 200L * 1024 * 1024

/** How long one candidate's download may take, in total. */
internal const val DOWNLOAD_TIMEOUT_MS = 120_000L

/** The largest METADATA or top_level.txt entry read. A larger entry refuses the wheel. */
internal const val MAX_METADATA_BYTES = 1024 * 1024

/** The longest archive-derived text in a message. Longer text is cut. */
internal const val MAX_MESSAGE_TEXT = 120

/** The longest refusal shown to the user. */
internal const val MAX_REASON_CHARS = 300

private const val WORK_PREFIX = "verify"
private const val LOCK_NAME = ".lock"
private const val READY_NAME = ".ready"
private const val PIP_LOG = "pip.log"
private const val PIP_LOG_LINES = 2000
private const val REAP_SECONDS = 5L

private val VALID_DISTRIBUTION = Regex("""^[A-Za-z0-9]([A-Za-z0-9._-]*[A-Za-z0-9])?$""")
private val VALID_IMPORT = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
private val VALID_VERSION = Regex("""^[0-9][A-Za-z0-9.!+_-]*$""")
private val PACKAGE_INITS = setOf("__init__.py", "__init__.pyc")
private val SOURCE_ARCHIVE = Regex("""\.(tar\.gz|tar\.bz2|tar\.xz|zip)\b""")
private val OTHER_PLATFORM = Regex("""(?i)not a supported wheel on this platform""")

/** The outcome of checking one candidate. [Verified] carries the distribution's own name, from its METADATA. */
internal sealed interface Verdict {
    data class Verified(val name: String, val version: String) : Verdict
    data class Refused(val reason: String) : Verdict
}

/**
 * What a wheel says about itself: the name from its METADATA, the top-level names its files provide,
 * and its top_level.txt if it has one.
 */
internal class WheelInspection(
    val distributionName: String?,
    val provided: Set<String>,
    val topLevelTxt: String?,
)

/** A wheel that cannot be read safely. Its [message] is a fixed, user-facing reason that never contains archive text. */
internal class MalformedWheel(message: String) : Exception(message)

/** The `pip download` command for one exact release, without dependencies, wheels only, and without a cache. */
internal fun pipDownloadCommand(
    launcher: String,
    dest: Path,
    name: String,
    version: String,
): List<String> = listOf(
    launcher,
    "-m",
    "pip",
    "download",
    "--no-deps",
    "--only-binary=:all:",
    "--no-cache-dir",
    "--disable-pip-version-check",
    "--dest",
    dest.toString(),
    "$name==$version",
)

/**
 * Rejects an archive whose entry names could escape a folder or are not plain relative paths.
 * The archive is never extracted, so this is a refusal rule, not a path-safety measure for writing files.
 */
internal fun checkEntryNames(entries: List<String>) {
    for (entry in entries) {
        if (
            entry.isEmpty() ||
            entry.startsWith("/") ||
            entry.contains('\\') ||
            entry.contains('\u0000')
        ) {
            throw MalformedWheel("the wheel has an unsafe file name, so nothing was added")
        }

        if (entry.removeSuffix("/").split('/').any { it.isEmpty() || it == "." || it == ".." }) {
            throw MalformedWheel("the wheel has an unsafe file name, so nothing was added")
        }
    }
}

/**
 * The top-level importable names of a wheel, from its entry names alone. Conservative rules:
 *
 * - A module is a `.py`, `.pyc`, `.so` or `.pyd` file directly at the top.
 * - A package is a folder with an `__init__.py` (or `.pyc`) directly inside it.
 * - A namespace folder (no `__init__`) counts only when it directly holds a runtime module, such as `ns/x.py`.
 *   Deeper folders, such as `google/cloud/storage/__init__.py`, never make `google` provided. That is a known false
 *   negative: the top-level import cannot be proven from the wheel, so the candidate is refused.
 * - `.pyi` stubs never count. A stub-only wheel does not provide a runtime module.
 * - `.dist-info`, `.data` and `__pycache__` folders never count.
 */
internal fun providedTopLevelNames(entries: List<String>): Set<String> {
    val names = HashSet<String>()

    for (entry in entries) {
        if (entry.endsWith("/")) continue

        val parts = entry.split('/')
        val top = parts[0]

        if (
            top.endsWith(".dist-info") ||
            top.endsWith(".data") ||
            top == "__pycache__" ||
            top in PACKAGE_INITS
        ) {
            continue
        }

        when (parts.size) {
            1 -> moduleName(top)?.let { names += it }
            2 -> {
                if (parts[1] in PACKAGE_INITS) names += top
                else if (moduleName(parts[1]) != null) names += top
            }
        }
    }

    return names.filter { VALID_IMPORT.matches(it) }.toSet()
}

/** The importable name a runtime file gives, or null when the file is not a runtime module or the name is not an identifier. */
private fun moduleName(file: String): String? {
    val name = when {
        file.endsWith(".py") -> file.removeSuffix(".py")
        file.endsWith(".pyc") || file.endsWith(".so") || file.endsWith(".pyd") -> file.substringBefore('.')
        else -> return null
    }

    return name.takeIf { VALID_IMPORT.matches(it) }
}

/**
 * Reads a wheel as an archive: its entry names, its METADATA name and its top_level.txt.
 * Nothing is extracted or run.
 *
 * Throws [MalformedWheel] for an unreadable archive, unsafe entry names, a missing or duplicated dist-info folder,
 * or an oversized metadata entry.
 */
internal fun inspectWheel(wheel: Path): WheelInspection {
    val archive = try {
        ZipFile(wheel.toFile())
    } catch (e: IOException) {
        throw MalformedWheel("the download is not a readable wheel, so nothing was added")
    }

    archive.use { zip ->
        val entries = Collections.list(zip.entries()).map { it.name }
        checkEntryNames(entries)

        val distInfo = entries
            .filter { it.contains('/') }
            .map { it.substringBefore('/') }
            .filter { it.endsWith(".dist-info") }
            .toSet()

        val folder = distInfo.singleOrNull()
            ?: throw MalformedWheel(
                "the wheel does not have exactly one .dist-info folder, so nothing was added"
            )

        val metadataEntries = entries.count { it == "$folder/METADATA" }
        if (metadataEntries != 1) {
            throw MalformedWheel("the wheel does not have exactly one METADATA file, so nothing was added")
        }

        val metadata = readEntry(zip, "$folder/METADATA", "METADATA")
        if (metadata.contains('\u0000')) {
            throw MalformedWheel("the wheel's METADATA is malformed, so nothing was added")
        }

        val topLevel = if (entries.contains("$folder/top_level.txt")) {
            readEntry(zip, "$folder/top_level.txt", "top_level.txt")
        } else {
            null
        }

        return WheelInspection(
            distributionName = metadataDistributionName(metadata),
            provided = providedTopLevelNames(entries),
            topLevelTxt = topLevel,
        )
    }
}

/** Reads one entry, refusing it before reading when its declared size is over the limit, and while reading when it is over. */
private fun readEntry(zip: ZipFile, name: String, label: String): String {
    val entry = zip.getEntry(name)
        ?: throw MalformedWheel("the wheel's $label is missing, so nothing was added")

    if (entry.size > MAX_METADATA_BYTES) {
        throw MalformedWheel("the wheel's $label is larger than 1 MB, so nothing was added")
    }

    zip.getInputStream(entry).use { stream ->
        return String(readBounded(stream, label), Charsets.UTF_8)
    }
}

/** Reads a stream up to [MAX_METADATA_BYTES]. A stream that is longer than that is refused, whatever its declared size. */
internal fun readBounded(input: InputStream, label: String): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)

    while (true) {
        val count = input.read(buffer)
        if (count < 0) break

        if (out.size() + count > MAX_METADATA_BYTES) {
            throw MalformedWheel("the wheel's $label is larger than 1 MB, so nothing was added")
        }

        out.write(buffer, 0, count)
    }

    return out.toByteArray()
}

/**
 * Decides from a wheel's archive whether it provides [importName].
 * The archive is authoritative. `top_level.txt` is not consulted, because it can be missing or wrong,
 * and a missing or wrong file must not decide the outcome.
 *
 * The METADATA name must pass the same rules as a requirement name, so it can never produce an invalid dependency line.
 */
internal fun judge(
    importName: String,
    index: IndexLookup.Found,
    inspection: WheelInspection,
): Verdict {
    val name = inspection.distributionName
        ?: return refuse(
            "'${boundedText(index.name)}' ${boundedText(index.version)} has no distribution name in its metadata, " +
                "so nothing was added"
        )

    if (!VALID_DISTRIBUTION.matches(name)) {
        return refuse(
            "the wheel's metadata names '${boundedText(name)}', which is not a valid distribution name, " +
                "so nothing was added"
        )
    }

    if (importName !in inspection.provided) {
        val provides = inspection.provided
            .sorted()
            .take(5)
            .joinToString(", ") { boundedText(it, 40) }
            .ifEmpty { "no importable module" }

        return refuse(
            "the downloaded wheel for '${boundedText(index.name)}' ${boundedText(index.version)} " +
                "does not provide the top-level import \"${boundedText(importName)}\". " +
                "Its archive's top-level modules are: $provides. Nothing was added."
        )
    }

    return Verdict.Verified(name, index.version)
}

/** The outcome of one download attempt. */
internal sealed interface DownloadOutcome {
    data class Downloaded(val file: Path) : DownloadOutcome
    data class Failed(val reason: String) : DownloadOutcome
}

/**
 * Runs [command] into [dest], under the size and time limits.
 * The output goes to a log in [workDir], outside [dest], so the log does not count as a wheel.
 *
 * On a limit, on interruption and on normal exit the process is stopped and reaped before this returns.
 */
internal fun runDownload(
    command: List<String>,
    env: Map<String, String>,
    workDir: Path,
    dest: Path,
    timeoutMs: Long,
    maxBytes: Long,
): DownloadOutcome {
    val log = workDir.resolve(PIP_LOG).toFile()
    val process = ProcessBuilder(command)
        .redirectErrorStream(true)
        .redirectOutput(log)
        .apply { environment().putAll(env) }
        .start()

    try {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L

        while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
            if (bytesUnder(workDir) > maxBytes) {
                return DownloadOutcome.Failed(tooLarge(maxBytes))
            }

            if (System.nanoTime() > deadline) {
                return DownloadOutcome.Failed(
                    "The download did not finish within ${timeoutMs / 1000} seconds, so nothing was added"
                )
            }
        }
    } finally {
        stopProcess(process)
    }

    if (bytesUnder(workDir) > maxBytes) {
        return DownloadOutcome.Failed(tooLarge(maxBytes))
    }

    val lines = readLogLines(log)
    if (process.exitValue() != 0) {
        return DownloadOutcome.Failed(classifyPipFailure(lines, process.exitValue()))
    }

    val wheels = Files.list(dest).use { files ->
        files.filter { it.fileName.toString().endsWith(".whl") }
            .toArray()
            .map { it as Path }
    }

    return when (wheels.size) {
        1 -> DownloadOutcome.Downloaded(wheels[0])
        0 -> DownloadOutcome.Failed(classifyPipFailure(lines, 0))
        else -> DownloadOutcome.Failed("pip downloaded more than one file for one release, so nothing was added")
    }
}

/** Ends the process and waits for it, so no child is left running after a timeout, a limit or a cancellation. */
private fun stopProcess(process: Process) {
    if (process.isAlive) process.destroyForcibly()

    try {
        process.waitFor(REAP_SECONDS, TimeUnit.SECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}

/**
 * Explains a failed download from pip's own output.
 *
 * A source archive named in the output means only a source release exists.
 * A "not a supported wheel" message means the wheels are for other platforms.
 * Anything else is reported with pip's first error line, bounded.
 * The source is never built to find out more.
 */
internal fun classifyPipFailure(lines: List<String>, exitCode: Int): String {
    val text = lines.joinToString("\n")

    return when {
        SOURCE_ARCHIVE.containsMatchIn(text) ->
            "pip's output names a source archive for this version, and no wheel was downloaded. " +
                "Source distributions are not built or run, so nothing was added"

        OTHER_PLATFORM.containsMatchIn(text) ->
            "pip reports that the wheels for this version are not supported on this platform. Nothing was added"

        // Checked before "no file": a dropped connection also makes pip report the release as missing.
        pipReportsUnreachableIndex(text) ->
            "Could not reach the package index while checking the release. Nothing was added"

        pipReportsNoFileForRelease(text) ->
            "No compatible wheel is available for ${requirementNamedByPip(text) ?: "this release"} " +
                "in the current Android environment. Source-only releases are not built here, so nothing was added"

        else -> lines.firstOrNull { it.startsWith("ERROR") }
            ?.let { boundedText(it, MAX_REASON_CHARS) }
            ?: "pip did not download an installable wheel for this version (exit $exitCode), so nothing was added"
    }
}

/** The first [PIP_LOG_LINES] lines of pip's log. The log is bounded, so this never reads an unbounded file. */
private fun readLogLines(log: java.io.File): List<String> = runCatching {
    log.bufferedReader().useLines { it.take(PIP_LOG_LINES).toList() }
}.getOrDefault(emptyList())

private fun tooLarge(maxBytes: Long) =
    "The download is larger than ${maxBytes / (1024 * 1024)} MB, so nothing was added"

/**
 * Checks that the release [index] names provides [importName], by downloading it without installing it or its
 * dependencies, and reading its archive.
 *
 * What this establishes: the wheel's archive contains the top-level module or package [importName]. It does not
 * establish that the import runs. Transitive dependencies are not checked, and native extensions (.so/.pyd) are not
 * inspected for ABI or shared-library compatibility. Wheel selection is pip's (--only-binary and the interpreter's
 * platform tags), and that filtering does not guarantee a successful load at runtime.
 *
 * Ambiguity: the index is asked for one distribution name, and `pip index versions` has no import-name lookup.
 * So another distribution that provides the same import is not detected. This is a known limitation, not a solved case.
 * The index's answer is verified, not chosen among alternatives.
 *
 * Blocking: run it on an IO thread, under an interruptible wrapper, so that cancellation stops the download.
 *
 * Abandoned folders from earlier interrupted runs are swept first. Each live run holds a lock on its own folder,
 * so a concurrent run's folder is never removed. The working folder is removed on every exit path.
 *
 * Never throws for a malformed download. Only interruption propagates.
 */
internal fun verifyDistribution(
    importName: String,
    index: IndexLookup.Found,
    workRoot: Path,
    env: Map<String, String>,
    command: (Path) -> List<String>,
    timeoutMs: Long = DOWNLOAD_TIMEOUT_MS,
    maxBytes: Long = MAX_DOWNLOAD_BYTES,
): Verdict {
    if (!VALID_IMPORT.matches(importName)) {
        return refuse("'${boundedText(importName)}' is not a valid Python import name")
    }

    if (!VALID_DISTRIBUTION.matches(index.name)) {
        return refuse("'${boundedText(index.name)}' is not a valid distribution name")
    }

    if (!VALID_VERSION.matches(index.version)) {
        return refuse("'${boundedText(index.version)}' is not a valid version")
    }

    try {
        Files.createDirectories(workRoot)
        sweepStale(workRoot)

        val work = Files.createTempDirectory(workRoot, WORK_PREFIX)

        try {
            FileChannel.open(
                work.resolve(LOCK_NAME),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            ).use { channel ->
                val lock = channel.lock()

                try {
                    Files.createFile(work.resolve(READY_NAME))
                    return runVerification(importName, index, work, env, command, timeoutMs, maxBytes)
                } finally {
                    lock.release()
                }
            }
        } finally {
            deleteTree(work)
        }
    } catch (e: IOException) {
        return refuse("the check could not run in its working folder, so nothing was added")
    }
}

private fun runVerification(
    importName: String,
    index: IndexLookup.Found,
    work: Path,
    env: Map<String, String>,
    command: (Path) -> List<String>,
    timeoutMs: Long,
    maxBytes: Long,
): Verdict {
    val dest = Files.createDirectories(work.resolve("download"))

    return when (val outcome = runDownload(command(dest), env, work, dest, timeoutMs, maxBytes)) {
        is DownloadOutcome.Failed -> refuse(outcome.reason)

        is DownloadOutcome.Downloaded -> try {
            judge(importName, index, inspectWheel(outcome.file))
        } catch (e: MalformedWheel) {
            refuse(e.message ?: "the wheel is malformed, so nothing was added")
        } catch (e: IOException) {
            refuse("the downloaded wheel could not be read, so nothing was added")
        } catch (e: RuntimeException) {
            refuse("the downloaded wheel could not be checked, so nothing was added")
        }
    }
}

/**
 * Removes working folders left by runs that were interrupted or killed.
 *
 * A folder is removed only when its owner has finished preparing it (the ready marker exists)
 * and nobody holds its lock. A folder held by a live run, in this process or another, is skipped.
 */
internal fun sweepStale(root: Path) {
    if (!Files.isDirectory(root)) return

    val candidates = Files.list(root).use { stream ->
        stream.iterator().asSequence()
            .filter { Files.isDirectory(it) && it.fileName.toString().startsWith(WORK_PREFIX) }
            .toList()
    }

    for (dir in candidates) {
        if (!Files.exists(dir.resolve(READY_NAME))) continue

        try {
            FileChannel.open(dir.resolve(LOCK_NAME), StandardOpenOption.WRITE).use { channel ->
                val lock = try {
                    channel.tryLock()
                } catch (e: OverlappingFileLockException) {
                    null
                } ?: return@use

                try {
                    deleteTree(dir)
                } finally {
                    lock.release()
                }
            }
        } catch (e: IOException) {
            // Vanished or unreadable: nothing to sweep here.
        }
    }
}

/** Trims archive-derived or pip-derived text to [max] characters, with control characters replaced. */
internal fun boundedText(text: String, max: Int = MAX_MESSAGE_TEXT): String {
    val clean = text.map { if (it < ' ' || it == '\u007f') '?' else it }.joinToString("")
    return if (clean.length <= max) clean else clean.take(max) + "..."
}

private fun refuse(reason: String): Verdict.Refused {
    val bounded = if (reason.length <= MAX_REASON_CHARS) {
        reason
    } else {
        reason.take(MAX_REASON_CHARS) + "..."
    }

    return Verdict.Refused(bounded)
}

/** Bytes of the regular files under [root], or 0 when it cannot be read. */
private fun bytesUnder(root: Path): Long = runCatching {
    Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) }
            .mapToLong { Files.size(it) }
            .sum()
    }
}.getOrDefault(0L)

/** Removes [root] and everything under it. Errors on single files are ignored, so cleanup always finishes. */
internal fun deleteTree(root: Path) {
    if (!Files.exists(root)) return

    Files.walk(root).use { paths ->
        paths.sorted(Comparator.reverseOrder())
            .forEach { runCatching { Files.deleteIfExists(it) } }
    }
}

/**
 * The success message. It states only what verification established: the downloaded wheel's archive contains the
 * top-level import. It does not say the package was installed, the import ran, dependencies or native code load.
 */
internal fun verifiedMessage(importName: String, requirementName: String): String =
    "Verified that the downloaded wheel provides the top-level import \"${boundedText(importName)}\". " +
        "Added \"${boundedText(requirementName)}\" to the project dependencies."

/** The requirement line for a verified release, under the name its own metadata gives. */
internal fun verifiedRequirement(verified: Verdict.Verified): String =
    "${verified.name}==${verified.version}"

