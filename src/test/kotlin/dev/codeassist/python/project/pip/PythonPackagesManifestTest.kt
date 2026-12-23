package dev.codeassist.python.project.pip

import dev.codeassist.python.sdk.PythonSdk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** Production code under test: pyproject.toml discovery, digest inputs and the requirements.txt fallback. */
class PythonPackagesManifestTest {

    /** A fresh folder for each test instance. Not @TempDir, so the test does not depend on the runner applying that extension. */
    private val root: Path by lazy { Files.createTempDirectory("manifest-test") }

    private fun module(): Path = Files.createDirectories(root.resolve("app-${System.nanoTime()}"))

    private fun write(file: Path, text: String) {
        Files.createDirectories(file.parent)
        Files.write(file, text.toByteArray())
    }

    @Test
    fun pyprojectAloneIsAManifestThatMayNeedInstall() {
        val module = module()
        write(PythonPackages.pyprojectFile(module), "[project]\ndependencies = []\n")

        assertTrue(PythonPackages.hasManifest(module))
        assertTrue(PythonPackages.hasRequirements(module))
        assertTrue(PythonPackages.isManifest("/x/pyproject.toml"))
        assertTrue(PythonPackages.isManifest("/x/requirements.txt"))
        assertFalse(PythonPackages.isManifest("/x/setup.py"))
    }

    @Test
    fun noManifestMeansNoInstall() {
        val module = module()

        assertFalse(PythonPackages.hasManifest(module))
        assertEquals(null, PythonPackages.digestOf(module))
    }

    @Test
    fun pyprojectIsListedOnlyWhenItExists() {
        val module = module()
        write(PythonPackages.manifestFile(module), "pkga\n")
        val without = PythonPackages.manifestInputs(module)

        write(PythonPackages.pyprojectFile(module), "[project]\n")
        val with = PythonPackages.manifestInputs(module)

        assertEquals(listOf(PythonPackages.manifestFile(module).toAbsolutePath().normalize()), without)
        assertEquals(PythonPackages.pyprojectFile(module).toAbsolutePath().normalize(), with.first())
    }

    @Test
    fun editingPyprojectChangesTheDigest() {
        val module = module()
        write(PythonPackages.pyprojectFile(module), "[project]\ndependencies = [\"pkga\"]\n")
        val before = PythonPackages.digestHex(PythonPackages.digestOf(module)!!)

        write(PythonPackages.pyprojectFile(module), "[project]\ndependencies = [\"pkga\", \"pkgb\"]\n")

        assertFalse(before == PythonPackages.digestHex(PythonPackages.digestOf(module)!!))
    }

    @Test
    fun aCommentEditToPyprojectChangesTheDigestByDesign() {
        // Documented trade-off: the digest hashes raw bytes, so a comment-only edit reinstalls.
        val module = module()
        write(PythonPackages.pyprojectFile(module), "[project]\ndependencies = [\"pkga\"]\n")
        val before = PythonPackages.digestHex(PythonPackages.digestOf(module)!!)

        write(PythonPackages.pyprojectFile(module), "# note\n[project]\ndependencies = [\"pkga\"]\n")

        assertFalse(before == PythonPackages.digestHex(PythonPackages.digestOf(module)!!))
    }

    @Test
    fun pyprojectLinesAreNotScannedForIncludes() {
        val module = module()
        write(PythonPackages.pyprojectFile(module), "-r secret.txt\n[project]\n")

        assertEquals(
            listOf(PythonPackages.pyprojectFile(module).toAbsolutePath().normalize(), PythonPackages.manifestFile(module).toAbsolutePath().normalize()),
            PythonPackages.manifestInputs(module),
        )
    }

    private fun home(): Path = root.resolve("home-${System.nanoTime()}")

    private fun builtDir(): Path =
        Files.createDirectories(root.resolve("built-${System.nanoTime()}")).also { write(it.resolve("pkg.txt"), "x") }

    private fun digestOfModule(module: Path): String = PythonPackages.digestHex(PythonPackages.digestOf(module)!!)

    @Test
    fun sameDependenciesWithNewBytesReseatTheDigestWithoutAnyRebuild() {
        val module = module()
        val home = home()
        write(PythonPackages.pyprojectFile(module), "[project]\ndependencies = [\"pkga\"]\n")
        val stamp = PythonPackages.depsStamp(listOf("pkga"))
        PythonPackages.activate(home, module, builtDir(), digestOfModule(module), stamp)

        write(PythonPackages.pyprojectFile(module), "# note\n[project]\ndependencies = [\"pkga\"]\n")

        assertFalse(PythonPackages.isInstalled(home, module))
        assertTrue(PythonPackages.resealIfSameDeps(home, module, digestOfModule(module), stamp))
        assertTrue(PythonPackages.isInstalled(home, module))
    }

    @Test
    fun aChangedDependencyListIsNotResealed() {
        val module = module()
        val home = home()
        write(PythonPackages.pyprojectFile(module), "[project]\ndependencies = [\"pkga\"]\n")
        PythonPackages.activate(home, module, builtDir(), digestOfModule(module), PythonPackages.depsStamp(listOf("pkga")))

        write(PythonPackages.pyprojectFile(module), "[project]\ndependencies = [\"pkga\", \"pkgb\"]\n")

        assertFalse(PythonPackages.resealIfSameDeps(home, module, digestOfModule(module), PythonPackages.depsStamp(listOf("pkga", "pkgb"))))
        assertFalse(PythonPackages.isInstalled(home, module))
    }

    @Test
    fun aGenerationWithoutRecordedDependenciesIsNotResealed() {
        val module = module()
        val home = home()
        write(PythonPackages.manifestFile(module), "pkga\n")
        PythonPackages.activate(home, module, builtDir(), digestOfModule(module))

        write(PythonPackages.manifestFile(module), "pkga\n# note\n")

        assertFalse(PythonPackages.resealIfSameDeps(home, module, digestOfModule(module), PythonPackages.depsStamp(emptyList())))
    }

    @Test
    fun depsStampIsSortedDistinctAndCarriesTheSdkVersion() {
        assertEquals(
            "sdk ${PythonSdk.VERSION}\na\nb\n",
            PythonPackages.depsStamp(listOf("b", "a", "b")),
        )
    }

    @Test
    fun aMirrorAfterTheProjectWasDeletedDoesNotRecreateIt() {
        val module = module()
        val home = home()
        write(PythonPackages.pyprojectFile(module), "[project]\ndependencies = [\"pkga\"]\n")
        PythonPackages.activate(home, module, builtDir(), digestOfModule(module), PythonPackages.depsStamp(listOf("pkga")))
        // The project is deleted while its install is still pending: the folder is gone, the generation is not.
        module.toFile().deleteRecursively()

        PythonPackages.mirrorProjectCopy(home, module)

        assertFalse(Files.exists(module), "the mirror recreated a deleted project folder")
    }
}
