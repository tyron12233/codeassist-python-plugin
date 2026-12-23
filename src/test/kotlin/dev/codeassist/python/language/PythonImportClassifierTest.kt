package dev.codeassist.python.language

import dev.codeassist.python.language.diagnostics.isLocalModule
import dev.codeassist.python.language.imports.DISTRIBUTIONS
import dev.codeassist.python.language.imports.ImportFinding
import dev.codeassist.python.language.imports.ImportKind
import dev.codeassist.python.language.imports.ImportRef
import dev.codeassist.python.language.imports.classifyImports
import dev.codeassist.python.language.imports.importOffset
import dev.codeassist.python.language.imports.installedDistributions
import dev.codeassist.python.language.imports.metadataDistributionName
import dev.codeassist.python.language.imports.normalize
import dev.codeassist.python.language.imports.parseImportLines
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** Production code under test: [parseImportLines], [classifyImports], [importOffset], [installedDistributions], [metadataDistributionName], [normalize]. */
class PythonImportClassifierTest {

    private val stdlib = setOf("os", "sys", "collections")
    private val projectModules = setOf("app", "utils")

    private fun refs(vararg lines: String): List<ImportRef> = parseImportLines(lines.joinToString("\n") { it })

    private fun classify(
        refs: List<ImportRef>,
        installed: Map<String, String> = emptyMap(),
        declared: Set<String> = emptySet(),
        isLocal: (String) -> Boolean = { it in projectModules },
    ) = classifyImports(
        refs = refs,
        stdlib = stdlib,
        isLocal = isLocal,
        installed = installed,
        declared = declared,
        knownDistributions = DISTRIBUTIONS,
    )

    @Test
    fun parsesWorkerLinesAndSkipsMalformedOnes() {
        assertEquals(
            listOf(ImportRef("requests", 3, 7, 0), ImportRef("utils", 4, 6, 1)),
            parseImportLines("3\t7\t0\trequests\n4\t6\t1\tutils\nnot a line\n5\tx\t0\tbad\n"),
        )
    }

    @Test
    fun stdlibAndProjectModulesAreNeverFindings() {
        assertEquals(emptyList<ImportFinding>(), classify(refs("1\t7\t0\tos", "2\t7\t0\tapp")))
    }

    @Test
    fun relativeImportsAreNeverFindings_atAnyDepth() {
        assertEquals(emptyList<ImportFinding>(), classify(refs("1\t6\t1\tutils", "2\t7\t2\tmodels", "3\t7\t1\t")))
    }

    @Test
    fun aDeclaredDependencyIsNotReported_evenWhenNotInstalledYet() {
        assertEquals(emptyList<ImportFinding>(), classify(refs("1\t7\t0\trequests"), declared = setOf("requests")))
    }

    @Test
    fun aDeclaredDistributionIsRecognizedThroughItsMappedImportName() {
        assertEquals(emptyList<ImportFinding>(), classify(refs("1\t7\t0\tyaml"), declared = setOf("pyyaml")))
    }

    @Test
    fun aMissingDependencyUsesTheDistributionNameNotTheImportName() {
        val findings = classify(refs("4\t7\t0\tPIL"))
        assertEquals(listOf(ImportFinding("PIL", 4, 7, ImportKind.MISSING_REQUIREMENT, "Pillow")), findings)
    }

    @Test
    fun aMissingDependencyWithDifferentNamesFromThe_mapping() {
        assertEquals("python-dateutil", classify(refs("1\t7\t0\tdateutil")).single().distribution)
        assertEquals("PyYAML", classify(refs("1\t7\t0\tyaml")).single().distribution)
    }

    @Test
    fun installedMetadataWinsOverTheTable_andGivesTheRealDistributionName() {
        val installed = mapOf("PIL" to "Pillow-fork")
        assertEquals("Pillow-fork", classify(refs("1\t7\t0\tPIL"), installed = installed).single().distribution)
    }

    @Test
    fun aNameWithNoEvidenceIsUnidentifiedAndNamesNoDistribution() {
        assertEquals(
            listOf(ImportFinding("mystery_pkg", 1, 7, ImportKind.UNIDENTIFIED, null)),
            classify(refs("1\t7\t0\tmystery_pkg")),
        )
    }

    @Test
    fun anUnmappedNameIsNotGuessedFromItsImportName() {
        // requests is a real package, but nothing here has evidence for it: it is unidentified, not guessed.
        assertEquals(ImportKind.UNIDENTIFIED, classify(refs("1\t7\t0\trequests")).single().kind)
    }

    @Test
    fun repeatedImportsOfOnePackageGiveOneFinding_theFirst() {
        val findings = classify(refs("2\t7\t0\tPIL", "5\t5\t0\tPIL"))
        assertEquals(listOf(2), findings.map { it.line })
    }

    @Test
    fun importNamesAreCaseSensitive_soPilAndPILAreSeparateFindings() {
        // Python module names are case-sensitive, so "pil" is not "PIL".
        assertEquals(listOf(2, 9), classify(refs("2\t7\t0\tPIL", "9\t7\t0\tpil")).map { it.line })
    }

    @Test
    fun theSameTopLevelNameFromDifferentStatementsIsDeduplicated() {
        // The worker sends top-level names only, so "import mystery" and "from mystery.sub import x" both arrive as "mystery".
        assertEquals(1, classify(refs("1\t7\t0\tmystery", "2\t5\t0\tmystery")).size)
    }

    @Test
    fun declaredByNormalizedName() {
        // A declared "Foo_Bar" satisfies an import "foo_bar" with no mapping and no installed metadata.
        assertEquals(emptyList<ImportFinding>(), classify(refs("1\t7\t0\tfoo_bar"), declared = setOf(normalize("Foo_Bar"))))
    }

    @Test
    fun importOffsetFindsTheCharacterOnTheLine() {
        val text = "import os\nfrom requests import get\n"
        assertEquals(10 + 5, importOffset(text, 2, 5))
    }

    @Test
    fun importOffsetClampsOutOfRangeLocations() {
        assertEquals(3, importOffset("abc", 9, 9))
    }

    @Test
    fun installedNamesComeFromTopLevelTxt() {
        assertEquals(
            mapOf("PIL" to "Pillow", "dateutil" to "python-dateutil"),
            installedDistributions(listOf("Pillow" to "PIL\n", "python-dateutil" to "dateutil\n\n")),
        )
    }

    @Test
    fun aDistributionWithoutTopLevelGivesNothing() {
        assertEquals(emptyMap<String, String>(), installedDistributions(listOf("Quiet" to "  \n")))
    }

    @Test
    fun metadataNameIsTheHeaderAsWritten() {
        assertEquals("Pillow", metadataDistributionName("Metadata-Version: 2.1\nName: Pillow\nVersion: 10.0\n"))
        assertNull(metadataDistributionName("Version: 1.0\n"))
    }

    @Test
    fun normalizeFollowsPip() {
        assertEquals("python-dateutil", normalize("Python_DateUtil"))
        assertEquals("a-b-c", normalize("a..b__c"))
    }

    private fun write(file: Path, text: String = "") {
        Files.createDirectories(file.parent)
        Files.write(file, text.toByteArray())
    }

    /**
     * [PythonMissingRequirementProvider.diagnose] builds its `isLocal` as
     * `isLocalModule(moduleDir, it) || isLocalModule(sdk.sitePackages, it)` - the tests below mirror that with
     * real [isLocalModule] calls against a temp dir standing in for
     * [kz.codingOnTheMoon.python.sdk.PythonSdk.sitePackages], rather than a fake `isLocal` predicate, since a
     * fake would prove nothing about the actual fix (the bug was in what the lambda checked, not in
     * [classifyImports] itself).
     */
    @Test
    fun aModuleInTheInterpretersSitePackagesIsNotFlagged() {
        val project = Files.createTempDirectory("classifier-project")
        val sitePackages = Files.createTempDirectory("classifier-site-packages")
        write(sitePackages.resolve("pip/__init__.py"))
        val isLocal: (String) -> Boolean = { isLocalModule(project, it) || isLocalModule(sitePackages, it) }

        // "import pip": present directly in the interpreter's own site-packages, so not a finding at all.
        assertEquals(emptyList<ImportFinding>(), classify(refs("1\t7\t0\tpip"), isLocal = isLocal))
    }

    @Test
    fun aNestedImportUnderASitePackagesModuleIsRecognizedThroughItsTopLevelName() {
        val project = Files.createTempDirectory("classifier-project")
        val sitePackages = Files.createTempDirectory("classifier-site-packages")
        write(sitePackages.resolve("pip/__init__.py"))
        val isLocal: (String) -> Boolean = { isLocalModule(project, it) || isLocalModule(sitePackages, it) }

        // "import pip._internal" and "from pip._internal import X" both reach classifyImports as the bare
        // top-level name "pip" - codeassist_check.py's import_refs() already does `alias.name.partition(".")[0]`
        // (and the same for ImportFrom.module) before a ref is ever sent over, so there is nothing dotted left
        // for isLocalModule to resolve: the already-existing worker-side reduction is the whole mechanism here.
        assertEquals(emptyList<ImportFinding>(), classify(refs("1\t7\t0\tpip"), isLocal = isLocal))
    }

    @Test
    fun aGenuinelyMissingPackageIsStillOfferedAlongsideASitePackagesModule() {
        val project = Files.createTempDirectory("classifier-project")
        val sitePackages = Files.createTempDirectory("classifier-site-packages")
        write(sitePackages.resolve("pip/__init__.py"))
        val isLocal: (String) -> Boolean = { isLocalModule(project, it) || isLocalModule(sitePackages, it) }

        // The broadened isLocal must not swallow a package that really is missing.
        val findings = classify(refs("1\t7\t0\tpip", "2\t7\t0\trequests"), isLocal = isLocal)
        assertEquals(listOf("requests"), findings.map { it.top })
        assertEquals(ImportKind.UNIDENTIFIED, findings.single().kind)
    }

    @Test
    fun existingProjectLocalModuleDetectionIsUnaffected() {
        val project = Files.createTempDirectory("classifier-project")
        val sitePackages = Files.createTempDirectory("classifier-site-packages")
        write(project.resolve("app.py"))
        val isLocal: (String) -> Boolean = { isLocalModule(project, it) || isLocalModule(sitePackages, it) }

        assertTrue(classify(refs("1\t7\t0\tapp"), isLocal = isLocal).isEmpty())
    }
}
