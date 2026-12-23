package dev.codeassist.python.ui

import dev.codeassist.python.project.PythonModules
import dev.ide.plugin.ui.NewFileContent
import dev.ide.plugin.ui.NewFileKind
import dev.ide.plugin.ui.NewFileTemplate
import dev.ide.plugin.ui.UiRegistration

/**
 * Content and naming for the file-tree's New ▸ Python entries ([PythonNewFileTemplates]), mirroring the C#
 * plugin's `CsNewFiles`: one name validator, one content function per kind.
 */
internal object PythonNewFiles {

    private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /**
     * [input] with a trailing `.py` dropped, validated as a Python identifier — what a module, class, and
     * test file name all need to be (importable, or instantiable for the class).
     */
    fun getName(input: String): String {
        val name = input.trim().removeSuffix(".py")
        require(name.isNotEmpty()) { "Enter a name" }
        require(IDENTIFIER.matches(name)) {
            "A name must start with a letter or _, and contain only letters, digits and _"
        }
        return name
    }

    /** A blank module: no stub forced on something that may just be a place to put code. */
    fun module(): String = ""

    fun script(): String = """
        def main():
            pass


        if __name__ == "__main__":
            main()
    """.trimIndent() + "\n"

    fun pyClass(name: String): String = """
        class $name:
            def __init__(self):
                pass
    """.trimIndent() + "\n"

    fun test(className: String): String = """
        import unittest


        class $className(unittest.TestCase):
            def test_example(self):
                pass
    """.trimIndent() + "\n"

    /**
     * `Thing` -> `ThingTest`; a name already ending in `Test`/`Tests` is kept as-is, matching
     * [PythonTestScan]'s own `endsWith("TestCase")`-style check.
     */
    fun testClassName(name: String): String =
        if (name.endsWith("Test") || name.endsWith("Tests")) name else "${name}Test"

    /** The file name `unittest discover` needs ([PythonMains.testFiles]: `test*.py`), from the same input. */
    fun testFileName(name: String): String =
        if (name.startsWith("test")) name else "test_$name"

    fun dataclass(name: String): String = """
        from dataclasses import dataclass


        @dataclass
        class $name:
            pass
    """.trimIndent() + "\n"

    fun enumClass(name: String): String = """
        from enum import Enum


        class $name(Enum):
            pass
    """.trimIndent() + "\n"

    /** The Python interface: a typing.Protocol, which any class with the same methods satisfies. */
    fun protocol(name: String): String = """
        from typing import Protocol


        class $name(Protocol):
            def method(self) -> None:
                ...
    """.trimIndent() + "\n"

    fun abstractClass(name: String): String = """
        from abc import ABC, abstractmethod


        class $name(ABC):
            @abstractmethod
            def method(self) -> None:
                pass
    """.trimIndent() + "\n"

    fun exception(name: String): String = """
        class $name(Exception):
            pass
    """.trimIndent() + "\n"
}

internal object PythonNewFileTemplates {

    fun register(ui: UiRegistration) {
        ui.newFileTemplate(
            NewFileTemplate(
                id = "dev.codeassist.python.file",
                title = "Python File",
                nameLabel = "Name",
                iconId = PythonFileIcons.PYTHON,
                // Unlike the C# plugin's CsNewFiles (which sniffs the directory for a .csproj or sibling .cs
                // files, since it has no module registry handy there), the UI and engine facets share a
                // classloader (confirmed project pattern), so this reaches PythonModules directly instead of
                // guessing from the filesystem. UNVERIFIED: whether PythonModules has already seen this
                // directory (via PythonContextProvider.contextFor) by the time the New menu asks — if not,
                // the entry just doesn't show, rather than showing somewhere wrong.
                appliesTo = { dirPath -> PythonModules.forPath(dirPath) != null },
                kinds = listOf(
                    NewFileKind(
                        id = "module",
                        label = "Module",
                        files = { _, name ->
                            val n = PythonNewFiles.getName(name)
                            listOf(NewFileContent("$n.py", PythonNewFiles.module()))
                        },
                    ),
                    NewFileKind(
                        id = "script",
                        label = "Script",
                        files = { _, name ->
                            val n = PythonNewFiles.getName(name)
                            listOf(NewFileContent("$n.py", PythonNewFiles.script()))
                        },
                    ),
                    NewFileKind(
                        id = "class",
                        label = "Class",
                        files = { _, name ->
                            val n = PythonNewFiles.getName(name)
                            listOf(NewFileContent("$n.py", PythonNewFiles.pyClass(n)))
                        },
                    ),
                    NewFileKind(
                        id = "dataclass",
                        label = "Dataclass",
                        files = { _, name ->
                            val n = PythonNewFiles.getName(name)
                            listOf(NewFileContent("$n.py", PythonNewFiles.dataclass(n)))
                        },
                    ),
                    NewFileKind(
                        id = "enum",
                        label = "Enum",
                        files = { _, name ->
                            val n = PythonNewFiles.getName(name)
                            listOf(NewFileContent("$n.py", PythonNewFiles.enumClass(n)))
                        },
                    ),
                    NewFileKind(
                        id = "interface",
                        label = "Interface",
                        files = { _, name ->
                            val n = PythonNewFiles.getName(name)
                            listOf(NewFileContent("$n.py", PythonNewFiles.protocol(n)))
                        },
                    ),
                    NewFileKind(
                        id = "abstract",
                        label = "Abstract class",
                        files = { _, name ->
                            val n = PythonNewFiles.getName(name)
                            listOf(NewFileContent("$n.py", PythonNewFiles.abstractClass(n)))
                        },
                    ),
                    NewFileKind(
                        id = "exception",
                        label = "Exception",
                        files = { _, name ->
                            val n = PythonNewFiles.getName(name)
                            listOf(NewFileContent("$n.py", PythonNewFiles.exception(n)))
                        },
                    ),
                    NewFileKind(
                        id = "test",
                        label = "Test",
                        files = { _, name ->
                            val n = PythonNewFiles.getName(name)
                            val fileName = PythonNewFiles.testFileName(n)
                            listOf(
                                NewFileContent(
                                    "$fileName.py",
                                    PythonNewFiles.test(PythonNewFiles.testClassName(n)),
                                ),
                            )
                        },
                    ),
                ),
            ),
        )
    }
}

