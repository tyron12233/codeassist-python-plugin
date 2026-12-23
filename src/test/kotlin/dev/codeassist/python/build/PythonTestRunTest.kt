package dev.codeassist.python.build

import dev.codeassist.python.language.diagnostics.LatestRequests
import dev.codeassist.python.language.entry.PythonMains
import dev.codeassist.python.language.entry.PythonTestScan
import dev.ide.build.TestReport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

class PythonTestRunTest {

    private fun lines(vararg text: String): Pair<List<String>, PythonTestEvents> {
        val out = mutableListOf<String>()
        val events = PythonTestEvents(out::add)
        text.forEach(events::line)
        return out to events
    }

    @Test
    fun eventsBecomeReportRecords() {
        val (out, events) = lines(
            PythonTestEvents.MARK + """{"event":"started","suite":"tests.test_a","test":"A.test_b"}""",
            PythonTestEvents.MARK + """{"event":"failed","suite":"tests.test_a","test":"A.test_b","millis":12,"message":"x\ny"}""",
            PythonTestEvents.MARK + """{"event":"finished","message":""}""",
        )
        assertEquals(
            listOf(
                TestReport.started("tests.test_a", "A.test_b"),
                TestReport.failed("tests.test_a", "A.test_b", 12, "x\ny"),
                TestReport.finished(),
            ),
            out,
        )
        assertTrue(events.finished)
    }

    @Test
    fun outputAroundAnEventIsKept() {
        val (out, events) = lines("plain", "no newline" + PythonTestEvents.MARK + """{"event":"started","suite":"s","test":"t"}""")
        assertEquals(listOf("plain\n", "no newline\n", TestReport.started("s", "t")), out)
        assertFalse(events.finished)
    }

    @Test
    fun pytestFunctionsAndPlainClassesCountOnlyWithPytest() {
        val text = "def test_f():\n    pass\n\nclass TestC:\n    def test_m(self):\n        pass\n\nclass Other:\n    def test_n(self): pass\n"
        assertEquals(listOf("test_f", "TestC", "TestC.test_m"), PythonTestScan.targets(text, pytest = true).map { it.name })
        assertTrue(PythonTestScan.targets(text).isEmpty())
    }

    @Test
    fun suffixedTestFilesNeedPytest() {
        val file = Paths.get("api_test.py")
        assertTrue(PythonMains.isTestFile(file, pytest = true))
        assertFalse(PythonMains.isTestFile(file))
    }

    @Test
    fun aPassOverOneFileDoesNotSupersedeAnother() {
        val requests = LatestRequests()
        val a = requests.next("a.py")
        val b = requests.next("b.py")
        assertTrue(requests.isLatest("a.py", a))
        requests.next("a.py")
        assertFalse(requests.isLatest("a.py", a))
        assertTrue(requests.isLatest("b.py", b))
    }
}
