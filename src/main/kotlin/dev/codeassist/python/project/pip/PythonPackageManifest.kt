package dev.codeassist.python.project.pip

import dev.codeassist.python.sdk.PythonSdk
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest

/**
 * Reads the files that determine a module's Python dependencies and calculates their digest.
 *
 * pyproject.toml is the primary manifest. Its TOML is read by the bundled interpreter, never by Kotlin.
 * requirements.txt is the fallback. Requirements files may recursively include other local files with
 * -r/--requirement and -c/--constraint.
 *
 * The digest includes the SDK version and the raw bytes of every manifest input. This detects changes
 * even when modification times are preserved.
 */
internal object PythonPackageManifest {

    private const val REQUIREMENTS = "requirements.txt"
    const val PYPROJECT = "pyproject.toml"

    /** -r file, -rfile, --requirement=file, -c file and --constraint file. */
    private val INCLUDE =
        Regex("""^\s*(?:-r|--requirement|-c|--constraint)(?:\s+|=)?(\S+)""")

    fun requirementsFile(moduleDir: Path): Path = moduleDir.resolve(REQUIREMENTS)

    fun pyprojectFile(moduleDir: Path): Path = moduleDir.resolve(PYPROJECT)

    fun isManifest(path: String): Boolean {
        val name = Paths.get(path).fileName?.toString()
        return name == REQUIREMENTS || name == PYPROJECT
    }

    fun isRequirementsFile(path: String): Boolean =
        Paths.get(path).fileName?.toString() == REQUIREMENTS

    fun isPyprojectFile(path: String): Boolean =
        Paths.get(path).fileName?.toString() == PYPROJECT

    fun primaryManifestName(moduleDir: Path): String =
        if (Files.isRegularFile(pyprojectFile(moduleDir))) PYPROJECT else REQUIREMENTS

    fun hasManifest(moduleDir: Path): Boolean =
        Files.isRegularFile(pyprojectFile(moduleDir)) ||
            Files.isRegularFile(requirementsFile(moduleDir))

    /**
     * A pyproject.toml always counts as having requirements. Its dependency list is read by the interpreter.
     * For requirements.txt, blank lines and comments alone do not require installation.
     */
    fun hasRequirements(moduleDir: Path): Boolean {
        if (Files.isRegularFile(pyprojectFile(moduleDir))) return true

        val lines = runCatching {
            Files.readAllLines(requirementsFile(moduleDir))
        }.getOrNull() ?: return false

        return lines.any { line ->
            val trimmed = line.trim()
            trimmed.isNotEmpty() && !trimmed.startsWith("#")
        }
    }

    /**
     * Returns the manifest inputs in discovery order. requirements.txt is included even when missing,
     * so creating it changes the digest.
     */
    fun inputs(moduleDir: Path): List<Path> {
        val found = LinkedHashSet<Path>()
        val pending = ArrayDeque<Path>()

        if (Files.isRegularFile(pyprojectFile(moduleDir))) {
            pending.add(pyprojectFile(moduleDir).toAbsolutePath().normalize())
        }

        pending.add(requirementsFile(moduleDir).toAbsolutePath().normalize())

        while (pending.isNotEmpty()) {
            val file = pending.removeFirst()
            if (!found.add(file)) continue

            // Only requirements files support -r/-c includes. pyproject.toml is not scanned.
            if (file.fileName.toString() == PYPROJECT) continue

            val lines = runCatching { Files.readAllLines(file) }.getOrNull() ?: continue

            for (line in lines) {
                val target = includedFile(line) ?: continue
                pending.add(file.parent.resolve(target).normalize())
            }
        }

        return found.toList()
    }

    /** Returns null when the module has no manifest. */
    fun digestOf(moduleDir: Path): ByteArray? {
        if (!hasManifest(moduleDir)) return null

        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("sdk ${PythonSdk.VERSION}\n".toByteArray(Charsets.UTF_8))

        for (file in inputs(moduleDir)) {
            val content = runCatching { Files.readAllBytes(file) }.getOrNull()
            val label = runCatching {
                moduleDir.relativize(file).toString()
            }.getOrDefault(file.toString())

            digest.update("$label ${content?.size ?: -1}\n".toByteArray(Charsets.UTF_8))
            if (content != null) digest.update(content)
        }

        return digest.digest()
    }

    fun digestHex(digest: ByteArray): String =
        digest.joinToString("") { "%02x".format(it) }

    /**
     * Stores the SDK version and sorted, distinct dependency requirements.
     * Equal stamps mean pip would install the same dependency list.
     */
    fun depsStamp(dependencies: List<String>): String =
        "sdk ${PythonSdk.VERSION}\n" +
            dependencies.sorted().distinct().joinToString("") { "$it\n" }

    /**
     * Refuses manifest inputs whose final path component is a symbolic link.
     *
     * Parent folders between an input and the module are checked too. Folders above the module
     * are deliberately excluded because shared Android storage commonly contains symbolic links.
     */
    fun unsupportedLink(moduleDir: Path): String? {
        val module = moduleDir.toAbsolutePath().normalize()

        fun refuse(link: Path) =
            "$link is a symbolic link. Replace it with a regular folder or file: edits made through a link are not detected."

        if (Files.isSymbolicLink(module)) return refuse(module)

        for (input in inputs(moduleDir)) {
            var path: Path? = input

            while (path != null && !module.startsWith(path)) {
                if (Files.isSymbolicLink(path)) return refuse(path)
                path = path.parent
            }
        }

        return null
    }

    private fun includedFile(line: String): String? {
        val text = line.substringBefore(" #").trim()
        val target = INCLUDE.find(text)?.groupValues?.get(1) ?: return null
        return target.takeIf { !it.contains("://") }
    }
}
