package dev.codeassist.python.sdk


import android.util.Log
import dev.ide.plugin.PluginRegistration
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Manages the bundled CPython runtime and its standard library.
 *
 * The interpreter is packaged as `libpythonlaunch.so` and executed from the
 * plugin's native library directory. The standard library and bundled packages
 * are stored in `assets/python-sdk.zip` and extracted into the plugin's private
 * directory on first use.
 *
 * The runtime requires `LD_LIBRARY_PATH` to reference its native libraries and
 * `PYTHONHOME` to reference the extracted Python installation.
 */
class PythonSdk(private val reg: PluginRegistration) {

    sealed interface Status {
        data class Ready(val version: String) : Status
        data class Unavailable(val reason: String) : Status
    }

    /**
     * Plugin-private storage, falling back to the plugin data directory
     * on hosts that predate SPI 3.4.0.
     */
    val home: Path by lazy {
        try {
            reg.privateDataDir
        } catch (e: LinkageError) {
            reg.dataDir
        }
    }

    /** Root of the extracted Python installation. */
    val root: Path
        get() = home.resolve("python")

    /**
     * Site packages belonging to the bundled interpreter.
     *
     * Used by ensurepip and the standard-library name index.
     * Project dependencies are installed separately through
     * [dev.codeassist.python.project.pip.PythonPackages].
     */
    val sitePackages: Path
        get() = root.resolve("lib/python3.14/site-packages")

    /** Native interpreter launcher, or null when it is not packaged. */
    val launcher: Path?
        get() = reg.nativeLibrary("pythonlaunch")
            ?.takeIf(Files::isRegularFile)

    @Volatile
    private var ready: Status.Ready? = null

    /**
     * Prepares the runtime installation.
     *
     * Extracts the bundled SDK when necessary and creates the runtime's
     * home and temporary directories.
     */
    @Synchronized
    fun prepare(): Status {
        ready?.let { return it }

        if (launcher == null) {
            return Status.Unavailable(
                "The Python interpreter is not packaged in this plugin."
            )
        }

        return try {
            Files.createDirectories(home)
            unpackIfNeeded()

            listOf("home", "tmp").forEach { directory ->
                Files.createDirectories(home.resolve(directory))
            }

            Status.Ready(VERSION).also { ready = it }
        } catch (e: Exception) {
            Log.d(TAG, "could not prepare the Python tree", e)

            Status.Unavailable(
                "The Python tree could not be prepared: ${e.message}"
            )
        }
    }

    /**
     * Returns the environment required by Python processes.
     *
     * Configures the interpreter, native library lookup, UTF-8 I/O,
     * and private home and temporary directories.
     */
    fun environment(): Map<String, String> {
        val nativeDir = launcher?.parent?.toString()

        return mapOf(
            "PYTHONHOME" to root.toString(),
            "PYTHONNOUSERSITE" to "1",
            "PYTHONUTF8" to "1",
            "PYTHONIOENCODING" to "utf-8",
            "LD_LIBRARY_PATH" to listOfNotNull(
                nativeDir,
                System.getenv("LD_LIBRARY_PATH")
                    ?.takeIf(String::isNotEmpty)
            ).joinToString(":"),
            "HOME" to home.resolve("home").toString(),
            "TMPDIR" to home.resolve("tmp").toString(),
            "TERM" to "dumb"
        )
    }

    /**
     * Extracts the SDK when its version or asset digest has changed.
     */
    private fun unpackIfNeeded() {
        val stamp = root.resolve(".unpacked")
        val expected = "$VERSION ${assetDigest()}"

        val unpacked = runCatching {
            String(Files.readAllBytes(stamp)).trim()
        }.getOrNull()

        if (unpacked == expected) return

        val stream = javaClass.classLoader?.getResourceAsStream(ASSET)
            ?: throw IllegalStateException("$ASSET is not packaged in this plugin")

        // Remove incomplete or outdated installations before extraction.
        if (Files.exists(root)) {
            root.toFile().deleteRecursively()
        }

        Files.createDirectories(root)

        var files = 0

        ZipInputStream(stream.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = root.resolve(entry.name).normalize()

                require(target.startsWith(root)) {
                    "entry escapes the Python directory: ${entry.name}"
                }

                if (entry.isDirectory) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.copy(
                        zip,
                        target,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    files++
                }

                zip.closeEntry()
            }
        }

        Files.write(stamp, expected.toByteArray())
        Log.d(TAG, "unpacked $files Python files")
    }

    /** Calculates the SHA-256 digest of the bundled SDK archive. */
    private fun assetDigest(): String {
        val stream = javaClass.classLoader?.getResourceAsStream(ASSET)
            ?: throw IllegalStateException("$ASSET is not packaged in this plugin")

        val digest = MessageDigest.getInstance("SHA-256")

        stream.use { input ->
            val buffer = ByteArray(DIGEST_BUFFER_BYTES)

            while (true) {
                val count = input.read(buffer)
                if (count < 0) break

                digest.update(buffer, 0, count)
            }
        }

        return digest.digest().joinToString("") {
            "%02x".format(it)
        }
    }

    companion object {
        const val ASSET = "assets/python-sdk.zip"

        /** Incremented whenever the bundled Python SDK is updated. */
        const val VERSION = "3.14.10-21"

        const val TAG = "CsPython"
        const val DIGEST_BUFFER_BYTES = 64 * 1024
    }
}
