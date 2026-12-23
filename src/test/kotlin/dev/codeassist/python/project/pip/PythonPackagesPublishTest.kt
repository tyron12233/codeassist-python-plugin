package dev.codeassist.python.project.pip

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

/**
 * Production code under test: [PythonPackages]. Requires the JUnit 5 and Kotlin toolchain of the plugin build; the
 * pip run itself is covered by sdk-tests/test_pip_rebuild.py. The swap ordering is tested here, not by a Python model.
 */
class PythonPackagesPublishTest {

    /** A fresh folder for each test instance. Not @TempDir, so the test does not depend on the runner applying that extension. */
    private val root: Path by lazy { Files.createTempDirectory("pip-packages-test") }

    private fun module(): Path = Files.createDirectories(root.resolve("app"))

    private fun sdkHome(): Path = Files.createDirectories(root.resolve("sdk"))

    private fun write(file: Path, text: String) {
        Files.createDirectories(file.parent)
        Files.write(file, text.toByteArray())
    }

    private fun setManifest(module: Path, text: String) = write(module.resolve("requirements.txt"), text)

    private fun digest(module: Path): String = PythonPackages.digestHex(PythonPackages.digestOf(module)!!)

    private fun currentGeneration(sdk: Path, module: Path): Int =
    PythonPackages.stagedDir(sdk, module).fileName.toString().removePrefix("gen-").toInt()

    /** A built package set: each name becomes a package folder with one file in it. */
    private fun built(vararg packages: String): Path {
        val dir = Files.createDirectories(root.resolve("built-${System.nanoTime()}"))
        for (name in packages) write(dir.resolve(name).resolve("__init__.py"), "")
        return dir
    }

    /** Activates [packages] for the manifest as it is now. */
    private fun activate(sdk: Path, module: Path, vararg packages: String) {
        PythonPackages.activate(sdk, module, built(*packages), digest(module))
    }

    private fun packageNames(dir: Path): Set<String> =
        if (!Files.isDirectory(dir)) emptySet()
        else Files.list(dir).use { entries ->
            entries.filter { Files.isDirectory(it) && !it.fileName.toString().endsWith(".dist-info") }
            .map { it.fileName.toString() }
            .iterator().asSequence().toList()
            .toSet()
        }

    @Test
    fun blankAndCommentOnlyManifestNeedsNoPip() {
        val module = module()
        setManifest(module, "# nothing yet\n\n   \n")
        assertFalse(PythonPackages.hasRequirements(module))

        setManifest(module, "pkga\n")
        assertTrue(PythonPackages.hasRequirements(module))
    }

    @Test
    fun droppedPackagesLeaveTheActiveEnvironmentAndTheProjectCopy() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\npkgb\nshared\n")
        activate(sdk, module, "pkga", "pkgb", "shared")

        setManifest(module, "pkga\nshared\n")
        val second = built("pkga", "shared")
        write(second.resolve("codeassist_index.txt"), "")
        PythonPackages.activate(sdk, module, second, digest(module))
        PythonPackages.mirrorProjectCopy(sdk, module)

        assertTrue(PythonPackages.isInstalled(sdk, module))
        assertEquals(setOf("pkga", "shared"), packageNames(PythonPackages.stagedDir(sdk, module)))
        assertEquals(setOf("pkga", "shared"), packageNames(PythonPackages.packagesDir(module)))
        assertFalse(Files.exists(PythonPackages.packagesDir(module).resolve("codeassist_index.txt")))
        assertFalse(Files.exists(PythonPackages.packagesDir(module).resolve("install-digest.txt")))
    }

    @Test
    fun emptyManifestActivatesAnEmptyEnvironment() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "# all removed\n")
        PythonPackages.activate(sdk, module, null, digest(module))
        PythonPackages.mirrorProjectCopy(sdk, module)

        assertTrue(PythonPackages.isInstalled(sdk, module))
        assertEquals(emptySet<String>(), packageNames(PythonPackages.stagedDir(sdk, module)))
        assertEquals(emptySet<String>(), packageNames(PythonPackages.packagesDir(module)))
    }

    // ---- Manifest inputs and digest ----

    @Test
    fun manifestEditedAfterTheDigestWasReadStaysPending() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        val digestBeforePip = digest(module)
        setManifest(module, "pkga\npkgb\n")

        PythonPackages.activate(sdk, module, built("pkga"), digestBeforePip)

        assertFalse(PythonPackages.isInstalled(sdk, module))
    }

    @Test
    fun changedIncludedRequirementsFileChangesTheDigest() {
        val module = module()
        write(module.resolve("base.txt"), "pkga\n")
        setManifest(module, "-r base.txt\n")
        val before = digest(module)

        write(module.resolve("base.txt"), "pkga\npkgb\n")

        assertNotEquals(before, digest(module))
    }

    @Test
    fun changedConstraintsFileChangesTheDigest() {
        val module = module()
        write(module.resolve("constraints.txt"), "pkga==1.0\n")
        setManifest(module, "--constraint=constraints.txt\npkga\n")
        val before = digest(module)

        write(module.resolve("constraints.txt"), "pkga==2.0\n")

        assertNotEquals(before, digest(module))
    }

    @Test
    fun includedFileThatAppearsLaterChangesTheDigest() {
        val module = module()
        setManifest(module, "-r base.txt\n")
        val before = digest(module)

        write(module.resolve("base.txt"), "pkga\n")

        assertNotEquals(before, digest(module))
    }

    @Test
    fun editedIncludedFileMakesTheActiveEnvironmentPending() {
        val module = module()
        val sdk = sdkHome()
        write(module.resolve("base.txt"), "pkga\n")
        setManifest(module, "-r base.txt\n")
        activate(sdk, module, "pkga")
        assertTrue(PythonPackages.isInstalled(sdk, module))

        write(module.resolve("base.txt"), "pkga\npkgb\n")

        assertFalse(PythonPackages.isInstalled(sdk, module))
    }

    @Test
    fun urlsAreNotListedAsFiles() {
        val module = module()
        setManifest(module, "-r https://example.com/requirements.txt\npkga\n")

        assertEquals(listOf(module.resolve("requirements.txt").toAbsolutePath().normalize()),
            PythonPackages.manifestInputs(module))
    }

    @Test
    fun cyclicIncludesTerminate() {
        val module = module()
        write(module.resolve("a.txt"), "-r b.txt\n")
        write(module.resolve("b.txt"), "-r a.txt\n")
        setManifest(module, "-r a.txt\n")

        assertEquals(3, PythonPackages.manifestInputs(module).size)
    }

    // ---- Leases ----

    @Test
    fun leasedGenerationSurvivesLaterActivationsUntilClosed() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        val lease = PythonPackages.acquire(sdk, module)!!
        val held = lease.path

        setManifest(module, "pkgb\n")
        activate(sdk, module, "pkgb")
        setManifest(module, "pkgc\n")
        activate(sdk, module, "pkgc")
        setManifest(module, "pkgd\n")
        activate(sdk, module, "pkgd")

        assertEquals(setOf("pkga"), packageNames(held))
        lease.close()
        setManifest(module, "pkge\n")
        activate(sdk, module, "pkge")
        assertFalse(Files.exists(held))
    }

    @Test
    fun moreThanThreeGenerationsStayWhileTheyHaveReaders() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        val first = PythonPackages.acquire(sdk, module)!!
        setManifest(module, "pkgb\n")
        activate(sdk, module, "pkgb")
        val second = PythonPackages.acquire(sdk, module)!!
        for (name in listOf("pkgc", "pkgd", "pkge", "pkgf")) {
            setManifest(module, "$name\n")
            activate(sdk, module, name)
        }

        assertTrue(Files.isDirectory(first.path))
        assertTrue(Files.isDirectory(second.path))

        first.close()
        second.close()
        setManifest(module, "pkgg\n")
        activate(sdk, module, "pkgg")
        assertFalse(Files.exists(first.path))
        assertFalse(Files.exists(second.path))
    }

    @Test
    fun closingALeaseTwiceDoesNotReleaseAnotherReader() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        val one = PythonPackages.acquire(sdk, module)!!
        val two = PythonPackages.acquire(sdk, module)!!
        one.close()
        one.close()
        setManifest(module, "pkgb\n")
        activate(sdk, module, "pkgb")
        setManifest(module, "pkgc\n")
        activate(sdk, module, "pkgc")

        assertTrue(Files.isDirectory(two.path))
        two.close()
    }

    @Test
    fun concurrentAcquireAndActivationNeverReturnADeletedGeneration() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        val errors = ConcurrentLinkedQueue<String>()
        val pool = Executors.newFixedThreadPool(2)

        val reader = pool.submit(Runnable {
                repeat(500) {
                    val lease = PythonPackages.acquire(sdk, module)
                    if (lease == null) errors.add("no active generation")
                    else try {
                        if (!Files.isDirectory(lease.path)) errors.add("leased generation was deleted: ${lease.path}")
                    } finally {
                        lease.close()
                    }
                }
        })
        val writer = pool.submit(Runnable {
                repeat(50) { i ->
                    setManifest(module, "pkg$i\n")
                    activate(sdk, module, "pkg$i")
                }
        })
        reader.get()
        writer.get()
        pool.shutdown()

        assertEquals(emptyList<String>(), errors.toList())
    }

    @Test
    fun aProgramHoldingAnOldGenerationKeepsItAcrossInstallations() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        val lease = PythonPackages.acquire(sdk, module)!!
        val held = lease.path

        for (i in 0 until 3) {
            setManifest(module, "pkg$i\n")
            activate(sdk, module, "pkg$i")
        }
        assertEquals(setOf("pkga"), packageNames(held))

        lease.close()
        setManifest(module, "pkgz\n")
        activate(sdk, module, "pkgz")
        assertFalse(Files.exists(held))
    }

    // ---- Cleanup and startup recovery ----

    @Test
    fun interruptedBeforeCommitKeepsThePreviousEnvironment() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        val rootDir = PythonPackages.stagedDir(sdk, module).parent

        // What an interrupted activation leaves: a moved build that never became current, and a temporary file.
        write(rootDir.resolve("gen-2").resolve("pkgz").resolve("__init__.py"), "")
        write(rootDir.resolve("current.tmp"), "2\n1\nbroken\n")

        PythonPackages.sweepStaged(sdk)
        assertFalse(Files.exists(rootDir.resolve("gen-2")))
        assertFalse(Files.exists(rootDir.resolve("current.tmp")))
        assertEquals(setOf("pkga"), packageNames(PythonPackages.stagedDir(sdk, module)))
    }

    @Test
    fun orphanedEnvironmentIsRemovedWhenTheManifestIsGone() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")

        Files.delete(module.resolve("requirements.txt"))
        PythonPackages.sweepStaged(sdk)

        assertFalse(Files.exists(PythonPackages.stagedDir(sdk, module).parent))
    }

    @Test
    fun repeatedRecoveryAfterTerminationGivesTheSameResult() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        PythonPackages.mirrorProjectCopy(sdk, module)
        val rootDir = PythonPackages.stagedDir(sdk, module).parent
        write(rootDir.resolve("gen-9").resolve("junk.py"), "")
        write(rootDir.resolve("current.tmp"), "9\n")

        PythonPackages.sweepStaged(sdk)
        val afterFirst = Pair(packageNames(PythonPackages.stagedDir(sdk, module)), packageNames(PythonPackages.packagesDir(module)))
        PythonPackages.sweepStaged(sdk)
        PythonPackages.sweepStaged(sdk)

        assertEquals(afterFirst, Pair(packageNames(PythonPackages.stagedDir(sdk, module)), packageNames(PythonPackages.packagesDir(module))))
        assertEquals(setOf("pkga"), afterFirst.first)
        assertFalse(Files.exists(rootDir.resolve("gen-9")))
    }

    // ---- Project copy ----

    @Test
    fun projectCopyInterruptedBetweenRenamesIsPromoted() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        PythonPackages.mirrorProjectCopy(sdk, module)

        // Crash after the old copy moved aside and the new copy was marked ready, before the new one was renamed in.
        Files.move(PythonPackages.packagesDir(module), module.resolve(PythonPackages.DIR_OLD))
        write(module.resolve(PythonPackages.DIR_NEW).resolve("pkgb").resolve("__init__.py"), "")
        write(PythonPackages.stagedDir(sdk, module).parent.resolve("mirror-ready"),
        "${currentGeneration(sdk, module)} ${digest(module)}\n")

        PythonPackages.sweepStaged(sdk)

        assertEquals(setOf("pkgb"), packageNames(PythonPackages.packagesDir(module)))
        assertFalse(Files.exists(module.resolve(PythonPackages.DIR_OLD)))
        assertFalse(Files.exists(module.resolve(PythonPackages.DIR_NEW)))
    }

    @Test
    fun projectCopyWithAMarkerThatIsNotCompleteIsNotPromoted() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        PythonPackages.mirrorProjectCopy(sdk, module)

        // Crash while the marker itself was being written: the digest is cut short.
        Files.move(PythonPackages.packagesDir(module), module.resolve(PythonPackages.DIR_OLD))
        write(module.resolve(PythonPackages.DIR_NEW).resolve("pkgb").resolve("__init__.py"), "")
        write(PythonPackages.stagedDir(sdk, module).parent.resolve("mirror-ready"),
        "${currentGeneration(sdk, module)} abc12")

        PythonPackages.sweepStaged(sdk)

        assertEquals(setOf("pkga"), packageNames(PythonPackages.packagesDir(module)))
        assertFalse(Files.exists(module.resolve(PythonPackages.DIR_NEW)))
    }

    @Test
    fun projectCopyInterruptedDuringCopyIsDiscarded() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        PythonPackages.mirrorProjectCopy(sdk, module)

        // Crash while copying: the new copy is partial and no marker was written.
        write(module.resolve(PythonPackages.DIR_NEW).resolve("pkgz").resolve("partial.py"), "")

        PythonPackages.sweepStaged(sdk)

        assertEquals(setOf("pkga"), packageNames(PythonPackages.packagesDir(module)))
        assertFalse(Files.exists(module.resolve(PythonPackages.DIR_NEW)))
    }

    @Test
    fun discardBuildsRemovesLeftoversFromAnInterruptedRun() {
        val sdk = sdkHome()
        write(sdk.resolve("build").resolve("app-123").resolve("pkga").resolve("__init__.py"), "")

        PythonPackages.discardBuilds(sdk)

        assertFalse(Files.exists(sdk.resolve("build")))
    }

    // ---- Damaged pointer ----

    @Test
    fun malformedTruncatedAndMissingPointersAreRepairedFromTheMatchingGeneration() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        setManifest(module, "pkgb\n")
        activate(sdk, module, "pkgb")
        val root = PythonPackages.stagedDir(sdk, module).parent
        val damages = listOf("", "garbage\n", "2\n1\n", "2\n1\nabc\n", "2\n1\n${"f".repeat(64)}\nextra\n", "0\n0\n${"f".repeat(64)}\n")

        for (damage in damages) {
            write(root.resolve("current"), damage)
            PythonPackages.sweepStaged(sdk)
            assertTrue(PythonPackages.isInstalled(sdk, module), "damage: ${damage.replace("\n", "|")}")
            assertEquals(setOf("pkgb"), packageNames(PythonPackages.stagedDir(sdk, module)))
        }

        Files.delete(root.resolve("current"))
        PythonPackages.sweepStaged(sdk)
        assertTrue(PythonPackages.isInstalled(sdk, module))
        assertEquals(setOf("pkgb"), packageNames(PythonPackages.stagedDir(sdk, module)))
    }

    @Test
    fun damagedPointerWithNoMatchingGenerationKeepsTheTwoNewest() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        setManifest(module, "pkgb\n")
        activate(sdk, module, "pkgb")
        val root = PythonPackages.stagedDir(sdk, module).parent
        setManifest(module, "pkgc\n")
        write(root.resolve("current"), "damaged\n")

        PythonPackages.sweepStaged(sdk)

        assertFalse(PythonPackages.isInstalled(sdk, module))
        assertTrue(Files.isDirectory(root.resolve("gen-1")))
        assertTrue(Files.isDirectory(root.resolve("gen-2")))
    }

    @Test
    fun activationWithDamagedPointerKeepsOldGenerationsUntilTheNewOneIsCommitted() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        setManifest(module, "pkgb\n")
        activate(sdk, module, "pkgb")
        val root = PythonPackages.stagedDir(sdk, module).parent
        write(root.resolve("current"), "damaged\n")

        setManifest(module, "pkgc\n")
        activate(sdk, module, "pkgc")

        assertEquals(setOf("pkgc"), packageNames(PythonPackages.stagedDir(sdk, module)))
        assertTrue(Files.isDirectory(root.resolve("gen-1")))
        assertTrue(Files.isDirectory(root.resolve("gen-2")))
    }

    // ---- Generation integrity ----

    @Test
    fun metadataRecordsTheGenerationNumberAndDigest() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")

        val recorded = String(Files.readAllBytes(PythonPackages.stagedDir(sdk, module).resolve("install-digest.txt")), Charsets.UTF_8).trim()
        assertEquals("${currentGeneration(sdk, module)} ${digest(module)}", recorded)
    }

    @Test
    fun generationWithoutItsIndexCannotBeSelected() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        Files.delete(PythonPackages.stagedDir(sdk, module).resolve("codeassist_index.txt"))

        assertFalse(PythonPackages.isInstalled(sdk, module))
    }

    @Test
    fun damagedPointerRepairSkipsAPartialNewerGeneration() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        val root = PythonPackages.stagedDir(sdk, module).parent
        // gen-2 is a partial folder: a package, with no index and no metadata, as an interrupted build leaves it.
        write(root.resolve("gen-2").resolve("pkgb").resolve("__init__.py"), "")
        write(root.resolve("current"), "garbage\n")

        PythonPackages.sweepStaged(sdk)

        assertTrue(PythonPackages.isInstalled(sdk, module))
        assertEquals(1, currentGeneration(sdk, module))
        assertEquals(setOf("pkga"), packageNames(PythonPackages.stagedDir(sdk, module)))
    }

    @Test
    fun damagedPointerRepairChoosesTheNewestMatchingGeneration() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        activate(sdk, module, "pkga") // gen-2, built from the same manifest
        val root = PythonPackages.stagedDir(sdk, module).parent
        write(root.resolve("current"), "garbage\n")

        PythonPackages.sweepStaged(sdk)

        assertEquals(2, currentGeneration(sdk, module))
        assertTrue(PythonPackages.isInstalled(sdk, module))
    }

    @Test
    fun orphanedGenerationWithAnOpenLeaseSurvivesTheSweep() {
        val module = module()
        val sdk = sdkHome()
        setManifest(module, "pkga\n")
        activate(sdk, module, "pkga")
        val lease = PythonPackages.acquire(sdk, module)!!
        Files.delete(module.resolve("requirements.txt"))

        PythonPackages.sweepStaged(sdk)
        assertEquals(setOf("pkga"), packageNames(lease.path))

        lease.close()
        PythonPackages.sweepStaged(sdk)
        assertFalse(Files.exists(lease.path.parent))
    }

    @Test
    fun symbolicLinkedManifestInputIsReported() {
        val module = module()
        write(root.resolve("shared").resolve("base.txt"), "pkga\n")
        Files.createSymbolicLink(module.resolve("base.txt"), root.resolve("shared").resolve("base.txt"))
        setManifest(module, "-r base.txt\n")

        assertNotNull(PythonPackages.unsupportedLink(module))
    }

    @Test
    fun regularIncludedFileIsNotReportedAsALink() {
        val module = module()
        write(module.resolve("base.txt"), "pkga\n")
        setManifest(module, "-r base.txt\n")

        assertNull(PythonPackages.unsupportedLink(module))
    }

    @Test
    fun symbolicLinkedFolderInsideTheModuleIsReported() {
        val module = module()
        write(root.resolve("shared").resolve("base.txt"), "pkga\n")
        Files.createSymbolicLink(module.resolve("inc"), root.resolve("shared"))
        setManifest(module, "-r inc/base.txt\n")

        assertNotNull(PythonPackages.unsupportedLink(module))
    }

    @Test
    fun symbolicLinkedModuleFolderIsReported() {
        val real = Files.createDirectories(root.resolve("real"))
        write(real.resolve("requirements.txt"), "pkga\n")
        val link = root.resolve("linked")
        Files.createSymbolicLink(link, real)

        assertNotNull(PythonPackages.unsupportedLink(link))
    }

    @Test
    fun moduleReachedThroughASymbolicLinkedAncestorIsNotRefused() {
        // Android's /sdcard is a link. Refusing it would refuse every project stored there.
        val realParent = Files.createDirectories(root.resolve("realparent"))
        Files.createDirectories(realParent.resolve("app"))
        Files.createSymbolicLink(root.resolve("alias"), realParent)
        val module = root.resolve("alias").resolve("app")
        write(module.resolve("requirements.txt"), "pkga\n")

        assertNull(PythonPackages.unsupportedLink(module))
    }
}
