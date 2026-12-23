package dev.codeassist.python.sdk

import dev.codeassist.python.language.imports.installedDistributions
import dev.codeassist.python.language.imports.metadataDistributionName
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reads the import-name-to-distribution-name mapping from staged `*.dist-info` directories.
 *
 * Uses the distribution name from `METADATA` and import names from `top_level.txt`.
 * Distributions without `top_level.txt` do not contribute any mappings.
 */
internal fun readInstalledDistributions(stagedDir: Path): Map<String, String> {
    if (!Files.isDirectory(stagedDir)) return emptyMap()

    val distributions = try {
        Files.list(stagedDir).use { entries ->
            entries.filter {
                it.fileName.toString().endsWith(".dist-info") && Files.isDirectory(it)
            }.iterator().asSequence().toList()
        }
    } catch (e: IOException) {
        return emptyMap()
    }

    val pairs = distributions.mapNotNull { info ->
        val topLevel = readText(info.resolve("top_level.txt")) ?: return@mapNotNull null
        val metadata = readText(info.resolve("METADATA")) ?: return@mapNotNull null
        val name = metadataDistributionName(metadata) ?: return@mapNotNull null

        name to topLevel
    }

    return installedDistributions(pairs)
}

// Files.readString requires a newer Android API than the plugin's minimum,
// so read the bytes directly instead.
private fun readText(file: Path): String? =
    runCatching { String(Files.readAllBytes(file), Charsets.UTF_8) }.getOrNull()

