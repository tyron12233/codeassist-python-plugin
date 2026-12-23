package dev.codeassist.python.language

import dev.codeassist.python.language.diagnostics.ManifestBackup
import dev.codeassist.python.language.diagnostics.restoreFixes
import dev.codeassist.python.project.pip.PythonPackageManifest
import dev.codeassist.python.project.pip.PythonPackageManifest.PYPROJECT
import dev.codeassist.python.project.pip.PythonPackages
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.plugin.PluginRegistration
import java.lang.reflect.Proxy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** Production code under test: [ManifestBackup] and the restore fixes built from it. */
class ManifestBackupTest {

    /** A fresh folder for each test instance. Not @TempDir, so the test does not depend on the runner applying that extension. */
    private val root: Path by lazy { Files.createTempDirectory("manifest-backup-test") }

    private fun write(file: Path, text: String) {
        Files.createDirectories(file.parent)
        Files.write(file, text.toByteArray())
    }

    private fun sdk(): PythonSdk {
        val home = Files.createDirectories(root.resolve("sdk-${System.nanoTime()}"))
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

    private fun module(): Path = Files.createDirectories(root.resolve("app-${System.nanoTime()}"))

    @Test
    fun saveKeepsACopyOfEachManifest() {
        val sdk = sdk()
        val module = module()
        write(PythonPackages.pyprojectFile(module), "[project]\ndependencies = [\"a\"]\n")
        write(PythonPackages.manifestFile(module), "b\n")

        ManifestBackup.save(sdk, module)

        assertEquals("[project]\ndependencies = [\"a\"]\n", ManifestBackup.read(sdk, module, PythonPackageManifest.PYPROJECT))
        assertEquals("b\n", ManifestBackup.read(sdk, module, "requirements.txt"))
    }

    @Test
    fun aMissingManifestKeepsItsPreviousBackup() {
        val sdk = sdk()
        val module = module()
        write(PythonPackages.pyprojectFile(module), "[project]\n")
        ManifestBackup.save(sdk, module)

        Files.delete(PythonPackages.pyprojectFile(module))
        ManifestBackup.save(sdk, module)

        assertEquals("[project]\n", ManifestBackup.read(sdk, module, PythonPackageManifest.PYPROJECT))
    }

    @Test
    fun aDeletedPyprojectIsOfferedForRestoreWhenItHasABackup() {
        val sdk = sdk()
        val module = module()
        write(PythonPackages.pyprojectFile(module), "[project]\n")
        ManifestBackup.save(sdk, module)
        Files.delete(PythonPackages.pyprojectFile(module))

        assertEquals(listOf("Restore pyproject.toml from the last install"), restoreFixes(sdk, module).map { it.title })
    }

    @Test
    fun noBackupMeansNoRestoreFix() {
        val sdk = sdk()
        val module = module()
        write(PythonPackages.manifestFile(module), "b\n")

        assertNull(ManifestBackup.read(sdk, module, PythonPackageManifest.PYPROJECT))
        assertEquals(emptyList<String>(), restoreFixes(sdk, module).map { it.title })
    }
}
