package dev.codeassist.python.sdk

import android.os.Build
import dev.ide.platform.log.Logger
import dev.ide.plugin.PluginRegistration
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * The bundled CPython: where it is, how it is unpacked and how it is started.
 *
 * The interpreter is `libpythonlaunch.so`, run from the plugin's native library directory because Android only
 * executes files it extracted there itself. The standard library and the bundled tools are assets, unpacked into
 * the plugin's private directory on first use: one archive every device shares, and one with the extension
 * modules of the device's ABI.
 */
class PythonSdk(private val reg: PluginRegistration, private val log: Logger? = null) {

    sealed interface Status {
        data class Ready(val version: String) : Status
        data class Unavailable(val reason: String) : Status
    }

    /** Plugin-private storage. Internal, so extension modules in it can be loaded. */
    val home: Path get() = reg.privateDataDir

    /** Root of the unpacked Python installation. */
    val root: Path get() = home.resolve("python")

    /** The bundled tools' packages. A project's own packages live elsewhere, in PythonPackages. */
    val sitePackages: Path get() = root.resolve("$LIB/site-packages")

    /** The interpreter, or null when this APK carries none for the device. */
    val launcher: Path? get() = reg.nativeLibrary("pythonlaunch")?.takeIf(Files::isRegularFile)

    @Volatile
    private var ready: Status.Ready? = null

    /** Unpacks the runtime if this version of it is not there yet. Blocks: call it off the UI thread. */
    @Synchronized
    fun prepare(): Status {
        ready?.let { return it }
        if (launcher == null) return Status.Unavailable(NO_PYTHON)

        return try {
            unpackIfNeeded()
            for (directory in listOf("home", "tmp")) Files.createDirectories(home.resolve(directory))
            Status.Ready(VERSION).also { ready = it }
        } catch (e: Exception) {
            log?.warn("could not unpack Python: $e")
            Status.Unavailable("Python could not be unpacked: ${e.message}")
        }
    }

    /**
     * A process running the interpreter with [arguments], ready to start. Every interpreter launch goes through
     * here, so none can run against a runtime that is missing or half unpacked.
     *
     * @throws IOException when there is no usable runtime; the message says why.
     */
    fun python(arguments: List<String>): ProcessBuilder {
        val status = prepare()
        if (status is Status.Unavailable) throw IOException(status.reason)
        val executable = launcher ?: throw IOException(NO_PYTHON)
        return ProcessBuilder(listOf(executable.toString()) + arguments)
            .apply { environment().putAll(this@PythonSdk.environment()) }
    }

    fun python(vararg arguments: String): ProcessBuilder = python(arguments.asList())

    /** The environment of every Python process, the user's programs included. */
    fun environment(): Map<String, String> = mapOf(
        "PYTHONHOME" to root.toString(),
        "PYTHONNOUSERSITE" to "1",
        "PYTHONUTF8" to "1",
        "PYTHONIOENCODING" to "utf-8",
        "LD_LIBRARY_PATH" to listOfNotNull(
            launcher?.parent?.toString(),
            System.getenv("LD_LIBRARY_PATH")?.takeIf(String::isNotEmpty),
        ).joinToString(":"),
        // Android has no certificate bundle OpenSSL can read, so HTTPS would fail in every program.
        "SSL_CERT_FILE" to sitePackages.resolve("pip/_vendor/certifi/cacert.pem").toString(),
        "HOME" to home.resolve("home").toString(),
        "TMPDIR" to home.resolve("tmp").toString(),
        "PIP_DISABLE_PIP_VERSION_CHECK" to "1",
        "PIP_EXTRA_INDEX_URL" to WHEEL_INDEX,
        "TERM" to "dumb",
    )

    private fun unpackIfNeeded() {
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in ABIS } ?: throw IOException(NO_PYTHON)
        val assets = listOf("assets/python-common.zip", "assets/python-$abi.zip")

        // Written last, so an interrupted unpack is done again.
        val stamp = root.resolve(".unpacked")
        val expected = "$VERSION ${digestOf(assets)}"
        if (runCatching { String(Files.readAllBytes(stamp)) }.getOrNull() == expected) return

        root.toFile().deleteRecursively()
        Files.createDirectories(root)
        for (asset in assets) unpack(asset)
        Files.write(stamp, expected.toByteArray())
    }

    private fun unpack(asset: String) {
        ZipInputStream(open(asset).buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = root.resolve(entry.name).normalize()
                require(target.startsWith(root)) { "entry escapes the Python directory: ${entry.name}" }
                if (entry.isDirectory) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private fun digestOf(assets: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        for (asset in assets) {
            open(asset).use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun open(asset: String): InputStream =
        javaClass.classLoader?.getResourceAsStream(asset) ?: throw IOException(NO_PYTHON)

    companion object {
        const val VERSION = "3.14.11"

        /** Wheels this project builds for packages that publish none for Android; see tools/python-wheels. */
        const val WHEEL_INDEX = "https://tyron12233.github.io/codeassist-python-plugin/simple/"
        const val NO_PYTHON = "This plugin APK has no Python for this device."
        private const val LIB = "lib/python3.14"
        private val ABIS = setOf("arm64-v8a", "x86_64")
    }
}
