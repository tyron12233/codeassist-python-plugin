package dev.codeassist.python.project

import dev.codeassist.python.language.entry.PythonEntryScan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [PythonEntryScan] is the pure-text core [PythonMains] relies on to decide what the Run picker offers. */
class PythonEntryScanTest {

    @Test
    fun `a module-level guard is found with either quote style`() {
        assertTrue(PythonEntryScan.hasEntry("if __name__ == \"__main__\":\n    main()\n"))
        assertTrue(PythonEntryScan.hasEntry("if __name__ == '__main__':\n    main()\n"))
    }

    @Test
    fun `extra spacing around the comparison still matches`() {
        assertTrue(PythonEntryScan.hasEntry("if __name__   ==   '__main__' :\n    pass\n"))
    }

    @Test
    fun `a guard indented inside a function or class is not module-level and is ignored`() {
        val text = """
            def run():
                if __name__ == "__main__":
                    pass
        """.trimIndent()
        assertFalse(PythonEntryScan.hasEntry(text))
    }

    @Test
    fun `a file with no guard at all has no entry`() {
        assertFalse(PythonEntryScan.hasEntry("def main():\n    pass\n"))
        assertFalse(PythonEntryScan.hasEntry(""))
    }

    @Test
    fun `a module-level asyncio run call is an entry, with no guard needed`() {
        val text = "async def main():\n    pass\n\nasyncio.run(main())\n"
        assertTrue(PythonEntryScan.hasEntry(text))
    }

    @Test
    fun `an asyncio run call indented inside a function is not module-level and is ignored`() {
        val text = """
            def run():
                asyncio.run(main())
        """.trimIndent()
        assertFalse(PythonEntryScan.hasEntry(text))
    }

    @Test
    fun `hits reports the offset of every module-level guard, in order`() {
        val text = "if __name__ == '__main__':\n    pass\n\nif __name__ == '__main__':\n    pass\n"
        val hits = PythonEntryScan.hits(text)
        assertEquals(2, hits.size)
        assertEquals(0, hits[0])
        assertEquals(text.indexOf("if __name__", 1), hits[1])
    }

    @Test
    fun `hits reports an asyncio run call alongside a guard, in document order`() {
        val text = "if __name__ == '__main__':\n    pass\n\nasyncio.run(main())\n"
        val hits = PythonEntryScan.hits(text)
        assertEquals(2, hits.size)
        assertEquals(0, hits[0])
        assertEquals(text.indexOf("asyncio.run"), hits[1])
    }

    @Test
    fun `lineOf counts newlines before the offset, zero-based`() {
        val text = "a\nb\nc\n"
        assertEquals(0, PythonEntryScan.lineOf(text, 0)) // 'a'
        assertEquals(1, PythonEntryScan.lineOf(text, 2)) // 'b'
        assertEquals(2, PythonEntryScan.lineOf(text, 4)) // 'c'
    }

    @Test
    fun `scriptLine is the first top-level call`() {
        assertEquals(10, PythonEntryScan.scriptLine("import os\nprint(os.name)\nmain()\n"))
        assertEquals(0, PythonEntryScan.scriptLine("app.run (1)\n"))
        assertEquals(12, PythonEntryScan.scriptLine("import os\r\n\nmain()\r\n"))
    }

    @Test
    fun `scriptLine ignores definitions, statements, nested calls and docstrings`() {
        val text = "\"\"\"Usage:\nrun()\n\"\"\"\n'''one line'''\ndef f():\n    print(1)\nif(f):\n    f()\nx = f()\n"
        assertEquals(null, PythonEntryScan.scriptLine(text))
        assertEquals(text.length, PythonEntryScan.scriptLine(text + "f()\n"))
    }
}
