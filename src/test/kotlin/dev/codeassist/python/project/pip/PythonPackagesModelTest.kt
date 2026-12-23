package dev.codeassist.python.project.pip

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class PythonPackagesModelTest {

    @Test
    fun declaredPackagesComeFirstAndTheRestByName() {
        val installed = mapOf(
            "urllib3" to ("urllib3" to "2.5"),
            "requests" to ("requests" to "2.32.5"),
            "certifi" to ("certifi" to "2026.1"),
        )
        assertEquals(
            listOf(
                PackageRow("requests", "Requests[socks]>=2", "2.32.5"),
                PackageRow("missing", "missing==1", null),
                PackageRow("certifi", null, "2026.1"),
                PackageRow("urllib3", null, "2.5"),
            ),
            packageRows(listOf("Requests[socks]>=2", "missing==1"), installed),
        )
    }

    @Test
    fun installedVersionsReadMetadata(@TempDir dir: Path) {
        val info = Files.createDirectory(dir.resolve("Foo_Bar-1.2.dist-info"))
        Files.write(info.resolve("METADATA"), "Metadata-Version: 2.4\nName: Foo_Bar\nVersion: 1.2\n\nVersion: 9\n".toByteArray())
        Files.createDirectory(dir.resolve("broken-1.dist-info"))
        assertEquals(mapOf("foo-bar" to ("Foo_Bar" to "1.2")), installedVersions(dir))
    }

    @Test
    fun outdatedPackagesKeepTheirLatestVersion() {
        val json = """[{"name": "Foo_Bar", "version": "1", "latest_version": "2", "latest_filetype": "wheel"}]"""
        assertEquals(mapOf("foo-bar" to "2"), parseOutdated(json))
        assertEquals(emptyMap<String, String>(), parseOutdated("[]"))
    }
}
