package dev.codeassist.python.project.templates

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PythonConsoleTemplateTest {

    private fun name(projectName: String) = PythonConsoleTemplate.distributionName(projectName)

    @Test
    fun `a valid name is kept`() {
        assertEquals("my_app-2.0", name("my_app-2.0"))
    }

    @Test
    fun `spaces and symbols become one dash`() {
        assertEquals("My-App", name("My App"))
        assertEquals("a-b", name("a \"&\n b"))
    }

    @Test
    fun `it starts and ends with a letter or digit`() {
        assertEquals("app", name(" -app_. "))
    }

    @Test
    fun `a name without any usable character falls back`() {
        assertEquals("app", name("日本"))
    }
}
