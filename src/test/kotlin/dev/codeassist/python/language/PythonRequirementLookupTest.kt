package dev.codeassist.python.language

import dev.codeassist.python.project.pip.IndexLookup
import dev.codeassist.python.project.pip.Resolution
import dev.codeassist.python.project.pip.Verdict
import dev.codeassist.python.project.pip.parseIndexResult
import dev.codeassist.python.project.pip.resolveRequirement
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PythonRequirementLookupTest {

    private val found = IndexLookup.Found("python-dateutil", "2.9.0")

    @Test
    fun aSuccessfulAnswerGivesTheIndexNameAndNewestVersion() {
        val output = "python-dateutil (2.9.0)\nAvailable versions: 2.9.0, 2.8.2\n"
        assertEquals(found, parseIndexResult(0, output))
    }

    @Test
    fun anIndexNameKeepsItsSpellingAndTheVersionHasNoStrayWhitespace() {
        // Real output: the index keeps underscores, and a version line can have a space before its parenthesis.
        assertEquals(IndexLookup.Found("python_dateutil", "4.0.0"), parseIndexResult(0, "python_dateutil (4.0.0)\n"))
        assertEquals(IndexLookup.Found("skimage", "0.0"), parseIndexResult(0, "skimage (0.0 )\n"))
    }

    @Test
    fun aWarningBeforeTheAnswerDoesNotHideIt() {
        val output = "WARNING: Retrying (Retry(total=4, connect=None)) after connection broken\npython-dateutil (2.9.0)\n"
        assertEquals(found, parseIndexResult(0, output))
    }

    @Test
    fun aWarningIsNeverTakenForAMatch() {
        val output = "WARNING: Retrying (Retry(total=4, connect=None, read=None)) after connection broken\n"
        assertEquals(IndexLookup.Missing, parseIndexResult(0, output))
    }

    @Test
    fun aNonZeroExitIsMissingEvenWhenTheOutputLooksLikeAnAnswer() {
        assertEquals(IndexLookup.Missing, parseIndexResult(1, "pkg (1.0)\n"))
    }

    @Test
    fun theOfflineErrorIsMissing() {
        // What pip prints when the index cannot be reached: the same error as a name that is not on the index.
        val output = "ERROR: No matching distribution found for this-package-does-not-exist-zz9\n"
        assertEquals(IndexLookup.Missing, parseIndexResult(1, output))
    }

    @Test
    fun anEmptyAnswerIsMissing() {
        assertEquals(IndexLookup.Missing, parseIndexResult(0, ""))
    }

    @Test
    fun anUnknownDependencyNeedsAnIndexMatch_andUsesTheIndexName() = runBlocking {
        // "dateutil" is not the distribution name. The index's spelling is what is added, once verified.
        val resolution = resolveRequirement("dateutil", found) { index -> Verdict.Verified(index.name, index.version) }
        assertEquals(Resolution.Add("python-dateutil", "python-dateutil==2.9.0"), resolution)
    }

    @Test
    fun aNameTheIndexDoesNotHaveIsRejectedWithoutCallingVerify() = runBlocking {
        var verifyCalled = false
        val resolution = resolveRequirement("not_a_real_pkg", IndexLookup.Missing) {
            verifyCalled = true
            Verdict.Verified(it.name, it.version)
        }
        assertTrue(resolution is Resolution.Reject)
        assertTrue((resolution as Resolution.Reject).reason.contains("'not_a_real_pkg'"))
        // Doc comment on resolveRequirement: "[verify] is not called without an answer."
        assertTrue(!verifyCalled)
    }

    @Test
    fun noLookupAtAllIsRejected() = runBlocking {
        val resolution = resolveRequirement("x", null) { Verdict.Verified(it.name, it.version) }
        assertTrue(resolution is Resolution.Reject)
    }

    @Test
    fun aRejectedNameProducesNoRequirementLine() = runBlocking {
        // The quick fix returns no edit for a rejection, so no pyproject.toml line is ever written.
        val resolution = resolveRequirement("ghost", IndexLookup.Missing) { Verdict.Verified(it.name, it.version) }
        assertTrue(resolution !is Resolution.Add)
    }

    @Test
    fun aFoundDistributionIsPinnedToTheVerifiedVersion() = runBlocking {
        val resolution = resolveRequirement("Pillow", IndexLookup.Found("Pillow", "10.4.0")) { index ->
            Verdict.Verified(index.name, index.version)
        }
        assertEquals(Resolution.Add("Pillow", "Pillow==10.4.0"), resolution)
    }

    @Test
    fun aFoundDistributionThatFailsVerificationIsRejected() = runBlocking {
        // E.g. the release's wheel does not actually provide the import the quick fix was triggered for.
        val resolution = resolveRequirement("PyYAML", IndexLookup.Found("PyYAML", "6.0")) {
            Verdict.Refused("the release does not provide the 'yaml' import")
        }
        assertTrue(resolution is Resolution.Reject)
    }
}
