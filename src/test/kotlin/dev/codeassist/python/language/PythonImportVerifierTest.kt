package dev.codeassist.python.language

import dev.codeassist.python.project.pip.IndexLookup
import dev.codeassist.python.project.pip.MAX_METADATA_BYTES
import dev.codeassist.python.project.pip.MAX_REASON_CHARS
import dev.codeassist.python.project.pip.MalformedWheel
import dev.codeassist.python.project.pip.Verdict
import dev.codeassist.python.project.pip.WheelInspection
import dev.codeassist.python.project.pip.checkEntryNames
import dev.codeassist.python.project.pip.classifyPipFailure
import dev.codeassist.python.project.pip.inspectWheel
import dev.codeassist.python.project.pip.judge
import dev.codeassist.python.project.pip.parseIndexResult
import dev.codeassist.python.project.pip.pipDownloadCommand
import dev.codeassist.python.project.pip.providedTopLevelNames
import dev.codeassist.python.project.pip.readBounded
import dev.codeassist.python.project.pip.sweepStale
import dev.codeassist.python.project.pip.verifiedMessage
import dev.codeassist.python.project.pip.verifiedRequirement
import dev.codeassist.python.project.pip.verifyDistribution
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Production code under test: [PythonImportVerifier.kt]. Offline. The download step is replaced by local commands
 * (`cp`, `sh`, `sleep`), so no index or network is used. Wheels are real zip archives built here.
 */
class PythonImportVerifierTest {

    private fun tempRoot(): Path = Files.createTempDirectory("verifier-test")

    private fun wheel(dir: Path, vararg entries: Pair<String, String>): Path {
        val file = dir.resolve("pkg-1.0-py3-none-any.whl")
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            for ((name, body) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    private fun metadata(name: String) = "Metadata-Version: 2.1\nName: $name\nVersion: 0.25.0\n"

    /** A download command that copies [source] into the folder it is given. */
    private fun copyFrom(source: Path): (Path) -> List<String> = { dest ->
        listOf("sh", "-c", "cp \"\$0\" \"\$1\"", source.toString(), dest.toString())
    }

    private fun index(name: String = "scikit-image") = IndexLookup.Found(name, "0.25.0")

    private fun leftovers(root: Path): Int = Files.list(root).use { it.count().toInt() }

    private fun isAlive(pid: String): Boolean =
    ProcessBuilder("kill", "-0", pid).redirectErrorStream(true).start().waitFor() == 0

    private fun awaitFile(path: Path, timeoutMs: Long = 5000L): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!Files.exists(path)) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(20L)
        }
        return true
    }

    /** A command that records its own pid, then becomes `sleep`, so the recorded pid is the process to stop. */
    private fun recordingSleep(pidFile: Path): (Path) -> List<String> = { _ ->
        listOf("sh", "-c", "echo \$\$ > \"\$0\"; exec sleep 30", pidFile.toString())
    }

    // ---- archive reading: names and the provided set ----

    @Test
    fun aPackageWithInitAndAModuleAreProvided() {
        val names = providedTopLevelNames(listOf("skimage/__init__.py", "skimage/io.py", "six.py", "readme.txt"))
        assertEquals(setOf("skimage", "six"), names)
    }

    @Test
    fun distInfoAndDataFoldersAndPycacheNeverCount() {
        val names = providedTopLevelNames(
            listOf("pkg-1.0.dist-info/top_level.txt", "pkg-1.0.data/scripts/tool.py", "__pycache__/x.cpython-312.pyc", "pkg/__pycache__/y.pyc"),
        )
        assertTrue(names.isEmpty(), "got $names")
    }

    @Test
    fun compiledExtensionsAndSourcelessBytecodeCountUnderTheirModuleName() {
        assertEquals(setOf("fastmod", "legacy"), providedTopLevelNames(listOf("fastmod.cpython-312-x86_64-linux-gnu.so", "legacy.pyc")))
    }

    @Test
    fun stubOnlyWheelProvidesNoRuntimeModule() {
        // The bug this guards: a types-* wheel verified the runtime import it only annotates.
        val names = providedTopLevelNames(listOf("requests-stubs/__init__.pyi", "requests.pyi", "requests-stubs/api.pyi"))
        assertTrue(names.isEmpty(), "got $names")
    }

    @Test
    fun namespaceFoldersWithoutADirectModuleAreNotTopLevelModules() {
        val names = providedTopLevelNames(listOf("ns/sub/__init__.py", "ns/sub/mod.py", "data_only/readme.txt"))
        assertTrue(names.isEmpty(), "got $names")
    }

    @Test
    fun aNamespaceFolderWithADirectModuleIsProvided() {
        assertEquals(setOf("ns"), providedTopLevelNames(listOf("ns/x.py")))
    }

    @Test
    fun nestedNamespaceImportIsAKnownFalseNegative() {
        // google-cloud-storage provides google.cloud.storage. The top-level import "google" cannot be proven from the
        // wheel, so it is refused. Verification never claims a nested import exists without its top-level evidence.
        val entries = listOf("google/cloud/storage/__init__.py")
        assertTrue(providedTopLevelNames(entries).isEmpty())
        val verdict = judge("google", index("google-cloud-storage"), WheelInspection("google-cloud-storage", providedTopLevelNames(entries), null))
        assertTrue(verdict is Verdict.Refused, "got $verdict")
    }

    @Test
    fun unsafeEntryNamesRefuseTheWheel() {
        for (bad in listOf("../x.py", "/abs.py", "a\\b.py", "a//b.py", "a/./b.py", "a\u0000.py")) {
            val thrown = runCatching { checkEntryNames(listOf(bad)) }.exceptionOrNull()
            assertTrue(thrown is MalformedWheel, "expected refusal for '$bad', got $thrown")
        }
    }

    // ---- judging a wheel ----

    @Test
    fun aValidWheelProvidingTheImportVerifiesUnderItsMetadataName() {
        val dir = tempRoot()
        val inspection = inspectWheel(wheel(dir, "skimage/__init__.py" to "", "scikit_image-0.25.0.dist-info/METADATA" to metadata("scikit-image")))
        val verdict = judge("skimage", index(), inspection)
        assertEquals(Verdict.Verified("scikit-image", "0.25.0"), verdict)
        assertEquals("scikit-image==0.25.0", verifiedRequirement(verdict as Verdict.Verified))
    }

    @Test
    fun aWheelProvidingADifferentModuleIsRefused() {
        val dir = tempRoot()
        val inspection = inspectWheel(wheel(dir, "other/__init__.py" to "", "x.dist-info/METADATA" to metadata("placeholder")))
        val verdict = judge("skimage", index("placeholder"), inspection)
        assertTrue(verdict is Verdict.Refused, "got $verdict")
        val reason = (verdict as Verdict.Refused).reason
        assertTrue(reason.contains("does not provide the top-level import \"skimage\""), reason)
        assertTrue(reason.contains("Nothing was added."), reason)
    }

    @Test
    fun aMisleadingTopLevelTxtDoesNotDecide() {
        val dir = tempRoot()
        val inspection = inspectWheel(
            wheel(
                dir, "other/__init__.py" to "", "x.dist-info/METADATA" to metadata("placeholder"),
                "x.dist-info/top_level.txt" to "skimage\n",
            ),
        )
        assertTrue(judge("skimage", index("placeholder"), inspection) is Verdict.Refused)
    }

    @Test
    fun anIncompleteTopLevelTxtDoesNotBlockAVerifiedModule() {
        val dir = tempRoot()
        val inspection = inspectWheel(
            wheel(
                dir, "skimage/__init__.py" to "", "scikit_image.dist-info/METADATA" to metadata("scikit-image"),
                "scikit_image.dist-info/top_level.txt" to "",
            ),
        )
        assertTrue(judge("skimage", index(), inspection) is Verdict.Verified)
    }

    @Test
    fun aWheelWithoutMetadataNameIsRefused() {
        val verdict = judge("skimage", index(), WheelInspection(null, setOf("skimage"), null))
        assertTrue(verdict is Verdict.Refused, "got $verdict")
    }

    @Test
    fun invalidMetadataDistributionNamesAreRefusedBeforeAnyRequirementIsBuilt() {
        for (bad in listOf("evil\"]", "bad name", "-leading", "trailing-", "a/b")) {
            val verdict = judge("skimage", index(), WheelInspection(bad, setOf("skimage"), null))
            assertTrue(verdict is Verdict.Refused, "expected refusal for '$bad', got $verdict")
        }
    }

    @Test
    fun aMetadataNameWithQuotesNeverReachesTheRequirementLine() {
        val dir = tempRoot()
        val inspection = inspectWheel(wheel(dir, "skimage/__init__.py" to "", "a.dist-info/METADATA" to "Name: evil\"]\n"))
        assertTrue(judge("skimage", index(), inspection) is Verdict.Refused)
    }

    @Test
    fun aMalformedMetadataWithNulIsRefusedThroughTheFullCheck() {
        val dir = tempRoot()
        val source = wheel(dir, "skimage/__init__.py" to "", "a.dist-info/METADATA" to "Name: scikit-image\u0000junk\n")
        val verdict = verifyDistribution("skimage", index(), tempRoot(), emptyMap(), copyFrom(source))
        assertTrue(verdict is Verdict.Refused, "got $verdict")
    }

    @Test
    fun invalidVersionIsRefusedBeforeAnyDownload() {
        var ran = false
        val verdict = verifyDistribution(
            "skimage", IndexLookup.Found("scikit-image", "1.0\"]"), tempRoot(), emptyMap(),
            { _ -> ran = true; listOf("true") },
        )
        assertTrue(verdict is Verdict.Refused, "got $verdict")
        assertFalse(ran, "no download may run for an invalid version")
    }

    // ---- archive limits and malformed input ----

    @Test
    fun anInvalidZipIsRefusedWithoutCrashing() {
        val root = tempRoot()
        val junk = tempRoot().resolve("junk.whl")
        Files.write(junk, "this is not a zip".toByteArray())
        assertTrue(runCatching { inspectWheel(junk) }.exceptionOrNull() is MalformedWheel)
        val verdict = verifyDistribution("skimage", index(), root, emptyMap(), copyFrom(junk))
        assertTrue(verdict is Verdict.Refused, "got $verdict")
        assertEquals(0, leftovers(root))
    }

    @Test
    fun aWheelWithNoOrTwoDistInfoFoldersIsRefused() {
        val none = tempRoot()
        assertTrue(runCatching { inspectWheel(wheel(none, "skimage/__init__.py" to "")) }.exceptionOrNull() is MalformedWheel)
        val two = tempRoot()
        val both = runCatching {
            inspectWheel(wheel(two, "skimage/__init__.py" to "", "a.dist-info/METADATA" to metadata("a"), "b.dist-info/METADATA" to metadata("b")))
        }.exceptionOrNull()
        assertTrue(both is MalformedWheel, "got $both")
    }

    @Test
    fun anOversizedMetadataIsRefusedBeforeItIsRead() {
        val root = tempRoot()
        val big = "Name: scikit-image\n" + "x".repeat(2 * 1024 * 1024)
        val source = wheel(tempRoot(), "skimage/__init__.py" to "", "a.dist-info/METADATA" to big)
        val verdict = verifyDistribution("skimage", index(), root, emptyMap(), copyFrom(source))
        assertTrue(verdict is Verdict.Refused, "got $verdict")
        assertTrue((verdict as Verdict.Refused).reason.contains("larger than 1 MB"), verdict.reason)
        assertEquals(0, leftovers(root))
    }

    @Test
    fun aStreamLongerThanTheLimitIsRefusedWhateverItsDeclaredSize() {
        assertTrue(runCatching { readBounded(ByteArrayInputStream(ByteArray(MAX_METADATA_BYTES + 1)), "METADATA") }.exceptionOrNull() is MalformedWheel)
        assertEquals(MAX_METADATA_BYTES, readBounded(ByteArrayInputStream(ByteArray(MAX_METADATA_BYTES)), "METADATA").size)
    }

    @Test
    fun twoWheelsForOneReleaseAreRefused() {
        val root = tempRoot()
        val command: (Path) -> List<String> = { dest ->
            listOf("sh", "-c", "touch \"\$0/a-1.whl\" \"\$0/b-1.whl\"", dest.toString())
        }
        val verdict = verifyDistribution("skimage", index(), root, emptyMap(), command)
        assertTrue(verdict is Verdict.Refused, "got $verdict")
        assertEquals(0, leftovers(root))
    }

    // ---- pip failures and bounded text ----

    @Test
    fun aSourceOnlyReleaseIsNamedAsSourceOnly() {
        val reason = classifyPipFailure(listOf("ERROR: Could not find a version", "Skipping skimage-0.1.tar.gz"), 1)
        assertTrue(reason.contains("source archive"), reason)
    }

    @Test
    fun wheelsForOtherPlatformsAreNamedAsSuch() {
        val reason = classifyPipFailure(listOf("ERROR: x.whl is not a supported wheel on this platform."), 1)
        assertTrue(reason.contains("not supported on this platform"), reason)
    }

    @Test
    fun otherPipFailuresUseItsFirstErrorLineBoundedOrAGenericReason() {
        val long = "ERROR: " + "z".repeat(1000)
        val reason = classifyPipFailure(listOf("noise", long), 1)
        assertTrue(reason.length <= MAX_REASON_CHARS + 3, "length ${reason.length}")
        assertTrue(classifyPipFailure(emptyList(), 2).contains("exit 2"))
    }

    @Test
    fun refusalMessagesNamingArchiveContentsStayBounded() {
        val many = (1..100).map { "pkg$it/__init__.py" }
        val inspection = WheelInspection("scikit-image", providedTopLevelNames(many), null)
        val reason = (judge("skimage", index(), inspection) as Verdict.Refused).reason
        assertTrue(reason.length <= MAX_REASON_CHARS + 3, "length ${reason.length}")
        assertTrue(Regex("pkg\\d+").findAll(reason).count() <= 5, reason)
        val longName = "n".repeat(1000) + "\""
        val bad = (judge("skimage", index(), WheelInspection(longName, setOf("skimage"), null)) as Verdict.Refused).reason
        assertTrue(bad.length <= MAX_REASON_CHARS + 3, "length ${bad.length}")
    }

    // ---- full verification: download, read, clean up ----

    @Test
    fun aValidWheelIsVerifiedAndTheWorkFolderIsRemoved() {
        val root = tempRoot()
        val source = wheel(tempRoot(), "skimage/__init__.py" to "", "scikit_image.dist-info/METADATA" to metadata("scikit-image"))
        val verdict = verifyDistribution("skimage", index(), root, emptyMap(), copyFrom(source))
        assertEquals(Verdict.Verified("scikit-image", "0.25.0"), verdict)
        assertEquals(0, leftovers(root), "the verify folder must be removed on success")
    }

    @Test
    fun anSdistOnlyReleaseIsRefusedWithoutBuilding() {
        val root = tempRoot()
        val command: (Path) -> List<String> = { dest -> listOf("sh", "-c", "echo x > \"\$0/skimage-0.25.0.tar.gz\"", dest.toString()) }
        val verdict = verifyDistribution("skimage", index(), root, emptyMap(), command)
        assertTrue(verdict is Verdict.Refused, "got $verdict")
        assertEquals(0, leftovers(root))
    }

    @Test
    fun aFailedDownloadIsRefusedWithPipsOwnError() {
        val root = tempRoot()
        val command: (Path) -> List<String> = { _ -> listOf("sh", "-c", "echo 'ERROR: boom' ; exit 1") }
        val verdict = verifyDistribution("skimage", index(), root, emptyMap(), command)
        assertEquals(Verdict.Refused("ERROR: boom"), verdict)
        assertEquals(0, leftovers(root))
    }

    @Test
    fun aTimeoutStopsTheProcessItself() {
        val root = tempRoot()
        val pidFile = tempRoot().resolve("pid")
        val started = System.nanoTime()
        val verdict = verifyDistribution("skimage", index(), root, emptyMap(), recordingSleep(pidFile), timeoutMs = 1500L)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(verdict is Verdict.Refused, "got $verdict")
        assertTrue(elapsedMs < 10_000L, "stopped after ${elapsedMs}ms")
        val pid = String(Files.readAllBytes(pidFile)).trim()
        assertFalse(isAlive(pid), "the pip process $pid is still running after the timeout")
        assertEquals(0, leftovers(root))
    }

    @Test
    fun aDownloadOverTheSizeLimitIsStoppedAndRemoved() {
        val root = tempRoot()
        val command: (Path) -> List<String> = { dest ->
            listOf("sh", "-c", "head -c 2000 /dev/zero > \"\$0/big.whl\"; sleep 30", dest.toString())
        }
        val started = System.nanoTime()
        val verdict = verifyDistribution("skimage", index(), root, emptyMap(), command, timeoutMs = 60_000L, maxBytes = 1000L)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(verdict is Verdict.Refused, "got $verdict")
        assertTrue((verdict as Verdict.Refused).reason.contains("larger than"), verdict.reason)
        assertTrue(elapsedMs < 20_000L, "stopped after ${elapsedMs}ms")
        assertEquals(0, leftovers(root))
    }

    @Test
    fun cancellationStopsTheProcessItselfAndRemovesTheFolder() {
        val root = tempRoot()
        val pidFile = tempRoot().resolve("pid")
        var outcome: Throwable? = null
        val worker = Thread {
            try {
                verifyDistribution("skimage", index(), root, emptyMap(), recordingSleep(pidFile), timeoutMs = 60_000L)
            } catch (e: Throwable) {
                outcome = e
            }
        }
        worker.start()
        assertTrue(awaitFile(pidFile), "the download process never started")
        worker.interrupt()
        worker.join(10_000L)
        assertFalse(worker.isAlive, "the verifier must return after interruption")
        assertTrue(outcome is InterruptedException, "got $outcome")
        val pid = String(Files.readAllBytes(pidFile)).trim()
        assertFalse(isAlive(pid), "the pip process $pid is still running after cancellation")
        assertEquals(0, leftovers(root), "the verify folder must be removed on cancellation")
    }

    @Test
    fun invalidNamesAreRefusedBeforeAnyDownload() {
        val root = tempRoot()
        var ran = false
        val command: (Path) -> List<String> = { _ -> ran = true; listOf("true") }
        assertTrue(verifyDistribution("1abc", index(), root, emptyMap(), command) is Verdict.Refused)
        assertTrue(verifyDistribution("skimage", IndexLookup.Found("bad name/../x", "1.0"), root, emptyMap(), command) is Verdict.Refused)
        assertFalse(ran, "no download may run for an invalid name")
    }

    @Test
    fun theDownloadCommandIsWheelsOnlyWithoutDependencies() {
        val command = pipDownloadCommand("python", Paths.get("/tmp/x"), "scikit-image", "0.25.0")
        assertTrue("--only-binary=:all:" in command)
        assertTrue("--no-deps" in command)
        assertTrue("scikit-image==0.25.0" in command)
    }

    // ---- messages: say what was verified, no more ----

    @Test
    fun theSuccessMessageStatesOnlyTheArchiveEvidence() {
        val message = verifiedMessage("PIL", "Pillow")
        assertEquals(
            "Verified that the downloaded wheel provides the top-level import \"PIL\". Added \"Pillow\" to the project dependencies.",
            message,
        )
        for (overclaim in listOf("installed", "imported successfully", "executed", "loads", "dependencies are available")) {
            assertFalse(message.contains(overclaim), "must not claim '$overclaim': $message")
        }
    }

    @Test
    fun aSuccessMessageNamesNothingBeyondItsInputsAndIsBounded() {
        val message = verifiedMessage("x".repeat(1000), "y".repeat(1000))
        assertTrue(message.length < 400, "length ${message.length}")
    }

    @Test
    fun aSourceOnlyReleaseIsNotDescribedAsAPlatformOrCertainFact() {
        val reason = classifyPipFailure(listOf("ERROR: no wheel", "Saved skimage-0.1.tar.gz"), 1)
        assertTrue(reason.contains("source archive"), reason)
        assertTrue(reason.contains("not built or run"), reason)
        assertFalse(reason.contains("other platforms"), reason)
    }

    @Test
    fun aPlatformRefusalQuotesWhatPipReported() {
        val reason = classifyPipFailure(listOf("ERROR: x.whl is not a supported wheel on this platform."), 1)
        assertTrue(reason.contains("not supported on this platform"), reason)
    }

    // ---- ambiguity: the index answers one name, so alternatives are not detectable ----

    @Test
    fun theIndexAnswerIsTheFirstCandidateOnlyDocumentingTheAmbiguityLimit() {
        // pip index versions prints one distribution for one name. If a second line ever appears, only the first is
        // used. Nothing here can detect another distribution that provides the same import.
        val output = "scikit-image (0.25.0)\nAvailable versions: 0.25.0\nskimage (0.0)\n"
        assertEquals(IndexLookup.Found("scikit-image", "0.25.0"), parseIndexResult(0, output))
    }

    // ---- stale folders and concurrent runs ----

    @Test
    fun anAbandonedFolderIsSweptAndAPreparingOneIsKept() {
        val root = tempRoot()
        val abandoned = Files.createDirectory(root.resolve("verifyold"))
        Files.createFile(abandoned.resolve(".ready"))
        Files.createFile(abandoned.resolve(".lock"))
        Files.createDirectories(abandoned.resolve("download"))
        Files.write(abandoned.resolve("download/x.whl"), ByteArray(10))
        val preparing = Files.createDirectory(root.resolve("verifynew"))
        sweepStale(root)
        assertFalse(Files.exists(abandoned), "an abandoned folder must be removed")
        assertTrue(Files.exists(preparing), "a folder whose owner has not marked it ready must be kept")
    }

    @Test
    fun aFolderHeldByALiveRunIsNotSwept() {
        val root = tempRoot()
        val live = Files.createDirectory(root.resolve("verifyheld"))
        Files.createFile(live.resolve(".ready"))
        FileChannel.open(live.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock = channel.lock()
            sweepStale(root)
            assertTrue(Files.exists(live), "a locked folder belongs to a live verification and must be kept")
            lock.release()
        }
        sweepStale(root)
        assertFalse(Files.exists(live), "once released, the folder is abandoned and is swept")
    }

    @Test
    fun aStaleFolderLeftByAKilledRunIsSweptBeforeTheNextVerification() {
        val root = tempRoot()
        val stale = Files.createDirectory(root.resolve("verifyold"))
        Files.createFile(stale.resolve(".ready"))
        Files.createFile(stale.resolve(".lock"))
        val source = wheel(tempRoot(), "skimage/__init__.py" to "", "scikit_image.dist-info/METADATA" to metadata("scikit-image"))
        verifyDistribution("skimage", index(), root, emptyMap(), copyFrom(source))
        assertFalse(Files.exists(stale), "verification must sweep stale folders before starting")
        assertEquals(0, leftovers(root))
    }

    @Test
    fun aConcurrentVerificationsFolderSurvivesAnotherRunsSweep() {
        val root = tempRoot()
        val pidFile = tempRoot().resolve("pid")
        var outcome: Throwable? = null
        val worker = Thread {
            try {
                verifyDistribution("skimage", index(), root, emptyMap(), recordingSleep(pidFile), timeoutMs = 60_000L)
            } catch (e: Throwable) {
                outcome = e
            }
        }
        worker.start()
        assertTrue(awaitFile(pidFile), "the download process never started")
        sweepStale(root)
        val liveFolders = Files.list(root).use { it.count().toInt() }
        assertEquals(1, liveFolders, "the running verification's folder must survive another run's sweep")
        worker.interrupt()
        worker.join(10_000L)
        assertTrue(outcome is InterruptedException, "got $outcome")
        assertEquals(0, leftovers(root))
    }
}
