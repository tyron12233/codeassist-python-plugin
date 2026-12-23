package dev.codeassist.python.build

import dev.ide.build.BuildSeverity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PythonCheckTypesTest {

    @Test
    fun `a problem carries its place and code`() {
        val problem = PythonCheckTypesTask.parse("error\t/p/a.py\t4\t3\targ-type\tIncompatible type")!!
        assertEquals(BuildSeverity.ERROR, problem.severity)
        assertEquals("/p/a.py", problem.location?.path)
        assertEquals(4 to 3, problem.location?.line to problem.location?.column)
        assertEquals("arg-type", problem.code)
        assertEquals("Incompatible type", problem.message)
    }

    @Test
    fun `an unknown position and code are left out`() {
        val problem = PythonCheckTypesTask.parse("note\t/p/a.py\t0\t0\t\tSee the docs")!!
        assertEquals(BuildSeverity.INFO, problem.severity)
        assertEquals(-1 to -1, problem.location?.line to problem.location?.column)
        assertNull(problem.code)
    }

    @Test
    fun `other output is not a problem`() {
        assertNull(PythonCheckTypesTask.parse("Success: no issues found"))
    }
}
