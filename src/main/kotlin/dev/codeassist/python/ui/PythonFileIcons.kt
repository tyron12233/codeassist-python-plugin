package dev.codeassist.python.ui

import dev.ide.model.FileIconProvider
import dev.ide.model.IconTarget

/** Shared Python file-icon identity for the project tree, tabs, and template picker. */
object PythonFileIcons {
    
    const val PYTHON = "python.file"
    val SUFFIXES = listOf(".py")

    fun idFor(fileName: String): String? =
        if (fileName.lowercase().endsWith(".py")) PYTHON else null
}

/** Engine-side file icon lookup. */
object PythonFileIconProvider : FileIconProvider {
    override val priority: Int get() = 50

    override fun iconFor(target: IconTarget): String? = when (target) {
        is IconTarget.File -> PythonFileIcons.idFor(target.fileName)
        else -> null
    }
}

