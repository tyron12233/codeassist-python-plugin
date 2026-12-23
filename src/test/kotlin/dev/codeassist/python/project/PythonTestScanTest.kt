package dev.codeassist.python.project

import dev.codeassist.python.language.entry.PythonTestScan
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PythonTestScanTest {

    @Test
    fun `a direct TestCase subclass is a test class, and its test methods are found`() {
        val text = """
            class ThingTest(unittest.TestCase):
                def test_one(self):
                    pass

                def helper(self):
                    pass

                def test_two(self):
                    pass
        """.trimIndent()

        val names = PythonTestScan.targets(text).map { it.name }
        assertEquals(listOf("ThingTest", "ThingTest.test_one", "ThingTest.test_two"), names)
    }

    @Test
    fun `a class that does not inherit TestCase is not a test class`() {
        val text = """
            class PlainHelper(object):
                def test_looks_like_one(self):
                    pass
        """.trimIndent()

        assertTrue(PythonTestScan.targets(text).isEmpty())
    }

    @Test
    fun `a subclass of a test class in the same file is followed transitively`() {
        val text = """
            class BaseTest(unittest.TestCase):
                def test_base(self):
                    pass

            class MiddleTest(BaseTest):
                def test_middle(self):
                    pass

            class LeafTest(MiddleTest):
                def test_leaf(self):
                    pass
        """.trimIndent()

        val classNames = PythonTestScan.targets(text).map { it.cls }.toSet()
        assertEquals(setOf("BaseTest", "MiddleTest", "LeafTest"), classNames)
    }

    @Test
    fun `IsolatedAsyncioTestCase counts as TestCase since it ends with TestCase`() {
        val text = """
            class AsyncThing(unittest.IsolatedAsyncioTestCase):
                async def test_it(self):
                    pass
        """.trimIndent()

        assertEquals(listOf("AsyncThing"), PythonTestScan.targets(text).map { it.cls }.distinct())
    }

    @Test
    fun `an async test method is found, not just a plain def`() {
        val text = """
            class AsyncThing(unittest.IsolatedAsyncioTestCase):
                async def test_one(self):
                    pass

                async def not_a_test_helper(self):
                    pass

                def test_two(self):
                    pass
        """.trimIndent()

        val names = PythonTestScan.targets(text).map { it.name }
        assertEquals(listOf("AsyncThing", "AsyncThing.test_one", "AsyncThing.test_two"), names)
    }

    @Test
    fun `a base class imported from another project file is followed when moduleDir is given`(@TempDir dir: Path) {
        Files.write(
            dir.resolve("base.py"),
            "import unittest\n\nclass CommonTest(unittest.TestCase):\n    pass\n".toByteArray(),
        )
        val text = """
            from base import CommonTest

            class ThingTest(CommonTest):
                def test_one(self):
                    pass
        """.trimIndent()

        assertTrue(PythonTestScan.targets(text, moduleDir = null).isEmpty())
        val names = PythonTestScan.targets(text, moduleDir = dir).map { it.name }
        assertEquals(listOf("ThingTest", "ThingTest.test_one"), names)
    }

    @Test
    fun `a relative import is not followed`(@TempDir dir: Path) {
        Files.write(
            dir.resolve("base.py"),
            "import unittest\n\nclass CommonTest(unittest.TestCase):\n    pass\n".toByteArray(),
        )
        val text = """
            from .base import CommonTest

            class ThingTest(CommonTest):
                def test_one(self):
                    pass
        """.trimIndent()

        assertTrue(PythonTestScan.targets(text, moduleDir = dir).isEmpty())
    }

    @Test
    fun `a method not starting with test, or not at class body indentation, is not a target`() {
        val text = """
            class ThingTest(unittest.TestCase):
                def setUp(self):
                    pass

                def not_a_test(self):
                    pass

                class Nested:
                    def test_inner(self):
                        pass
        """.trimIndent()

        val methods = PythonTestScan.targets(text).mapNotNull { it.method }
        assertTrue(methods.isEmpty())
    }
}
