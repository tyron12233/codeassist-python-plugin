package dev.codeassist.python.language

import dev.codeassist.python.language.imports.PythonNameIndex
import dev.codeassist.python.project.pip.PythonPackages
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.platform.log.Logger
import dev.ide.plugin.PluginRegistration
import java.lang.reflect.Proxy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** Production code under test: [PythonNameIndex.candidates] and its package-index cache. */
class PythonNameIndexTest {

    /** A fresh folder for each test instance. Not @TempDir, so the test does not depend on the runner applying that extension. */
    private val root: Path by lazy { Files.createTempDirectory("name-index-test") }

    private fun write(file: Path, text: String) {
        Files.createDirectories(file.parent)
        Files.write(file, text.toByteArray())
    }

    /**
     * A real [PythonSdk] over a registration that gives a private folder and no native library. Without a launcher the
     * SDK reports itself unavailable, so the stdlib index is empty; these tests only read the package index.
     */
    private fun sdk(): PythonSdk {
        val home = Files.createDirectories(root.resolve("sdk"))
        val registration = Proxy.newProxyInstance(
            PluginRegistration::class.java.classLoader,
            arrayOf(PluginRegistration::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getPrivateDataDir", "getDataDir" -> home
                else -> null
            }
        } as PluginRegistration
        return PythonSdk(registration)
    }

    private fun module(): Path = Files.createDirectories(root.resolve("app"))

    /**
     * A no-op [Logger]. Built the same signature-agnostic way as [sdk]'s [PluginRegistration] fake above (a
     * dynamic proxy answering every method) rather than a hand-written `object : Logger`, since this test
     * module has no source for Logger's exact member list to implement against directly.
     */
    private fun logger(): Logger = Proxy.newProxyInstance(
        Logger::class.java.classLoader,
        arrayOf(Logger::class.java),
    ) { _, _, _ -> null } as Logger

    /** Activates a generation whose package index says [name] is imported from [source]. */
    private fun activate(sdk: PythonSdk, module: Path, name: String, source: String) {
        write(module.resolve("requirements.txt"), "pkg\n")
        val built = Files.createDirectories(root.resolve("built-${System.nanoTime()}"))
        write(built.resolve("codeassist_index.txt"), "$name\tfrom:$source\n")
        PythonPackages.activate(sdk.home, module, built, PythonPackages.digestHex(PythonPackages.digestOf(module)!!))
    }

    private fun sources(index: PythonNameIndex, name: String, module: Path): List<String> =
        index.candidates(name, module).filter { !it.isModule }.map { it.module }

    @Suppress("UNCHECKED_CAST")
    private fun leaseCount(): Int {
        val field = PythonPackages::class.java.getDeclaredField("readers")
        field.isAccessible = true
        return (field.get(PythonPackages) as Map<*, *>).size
    }

    @Test
    fun candidatesReadTheActiveGeneration() {
        val sdk = sdk()
        val module = module()
        activate(sdk, module, "tabulate", "tabulate")

        assertEquals(listOf("tabulate"), sources(PythonNameIndex(sdk, logger()), "tabulate", module))
    }

    @Test
    fun aCallReleasesItsLease() {
        val sdk = sdk()
        val module = module()
        activate(sdk, module, "tabulate", "tabulate")

        sources(PythonNameIndex(sdk, logger()), "tabulate", module)

        assertEquals(0, leaseCount())
    }

    @Test
    fun readsFollowTheActiveGenerationAfterReactivation() {
        val sdk = sdk()
        val module = module()
        val index = PythonNameIndex(sdk, logger())
        activate(sdk, module, "old", "oldpkg")
        assertEquals(listOf("oldpkg"), sources(index, "old", module))

        activate(sdk, module, "new", "newpkg")

        assertEquals(listOf("newpkg"), sources(index, "new", module))
        assertEquals(emptyList<String>(), sources(index, "old", module))
    }

    @Test
    fun cacheHoldsOnlyGenerationsThatStillExist() {
        val sdk = sdk()
        val module = module()
        val index = PythonNameIndex(sdk, logger())
        for (name in listOf("a", "b", "c", "d", "e")) {
            activate(sdk, module, name, "${name}pkg")
            sources(index, name, module)
        }

        val field = PythonNameIndex::class.java.getDeclaredField("packages")
        field.isAccessible = true
        val keys = (field.get(index) as Map<*, *>).keys.map { it as Path }
        assertTrue(keys.all { Files.isRegularFile(it) }, "cache holds deleted generations: $keys")
        assertTrue(keys.size <= 2, "cache holds ${keys.size} entries")
    }
}
