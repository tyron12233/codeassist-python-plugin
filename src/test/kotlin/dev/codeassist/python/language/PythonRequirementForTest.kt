package dev.codeassist.python.language

import dev.codeassist.python.language.diagnostics.requirementFor
import dev.codeassist.python.project.pip.PythonManifestTool
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.plugin.PluginRegistration
import java.lang.reflect.Proxy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** Production code under test: [requirementFor], which decides whether a missing import is offered as a requirement. */
class PythonRequirementForTest {

    /** A fresh folder for each test instance. Not @TempDir, so the test does not depend on the runner applying that extension. */
    private val root: Path by lazy { Files.createTempDirectory("requirement-for-test") }

    private fun write(file: Path, text: String) {
        Files.createDirectories(file.parent)
        Files.write(file, text.toByteArray())
    }

    /** An SDK with no native library, so the interpreter cannot run: reads of pyproject.toml are refused. */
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
    fun requirementsFileDecidesWhenThereIsNoPyproject() {
        val sdk = sdk()
        val module = module()
        write(module.resolve("requirements.txt"), "tabulate\n")

        assertNull(requirementFor(sdk, module, "tabulate", setOf("os")))
        assertEquals("requests", requirementFor(sdk, module, "requests", setOf("os")))
    }

    @Test
    fun anUnreadPyprojectOffersNothing() {
        val sdk = sdk()
        val module = module()
        write(module.resolve("pyproject.toml"), "[project]\ndependencies = []\n")

        // Nothing has refreshed the cache yet, so nothing is offered: fixes() must not start the interpreter.
        assertNull(requirementFor(sdk, module, "requests", setOf("os")))
    }

    @Test
    fun aModuleBundledInTheInterpretersOwnSitePackagesOffersNothing() {
        // pip (and setuptools) are not stdlib and are not under the project, but ensurepip puts them in the
        // bundled interpreter's own site-packages, where they're always importable regardless of any manifest.
        val sdk = sdk()
        val module = module()
        write(sdk.sitePackages.resolve("pip/__init__.py"), "")

        // No pyproject.toml at all here, so without the site-packages check this would fall through all the way
        // to declaredFor() - which still returns null for an unrelated reason (nothing to read), so this test
        // only proves the point by using "requests" as a control: same module, same missing manifest, still offered.
        assertNull(requirementFor(sdk, module, "pip", setOf("os")))
        assertEquals("requests", requirementFor(sdk, module, "requests", setOf("os")))
    }

    @Test
    fun aProjectLocalModuleStillOffersNothing() {
        // Unaffected by the new site-packages check: a module that's just a file in the project itself is
        // still caught by the first, pre-existing isLocalModule(moduleDir, module) check.
        val sdk = sdk()
        val module = module()
        write(module.resolve("mymodule.py"), "")

        assertNull(requirementFor(sdk, module, "mymodule", setOf("os")))
    }

    @Test
    fun aPyprojectThatCannotBeReadOffersNothing() {
        val sdk = sdk()
        val module = module()
        write(module.resolve("pyproject.toml"), "[project]\ndependencies = []\n")

        // No interpreter here, so the refresh is refused. A refused read is unknown, and unknown offers nothing.
        PythonManifestTool.refreshDeclared(sdk, module)

        assertNull(requirementFor(sdk, module, "requests", setOf("os")))
    }
}
