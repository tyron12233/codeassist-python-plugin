package dev.codeassist.python

import dev.codeassist.python.ui.PythonFileIcons
import dev.codeassist.python.ui.PythonNewFileTemplates
import dev.codeassist.python.ui.PackagesScreen
import dev.codeassist.python.ui.PythonPackagesAction
import dev.ide.plugin.ui.EditorLanguage
import dev.ide.plugin.ui.FileIcon
import dev.ide.plugin.ui.Screen
import dev.ide.plugin.ui.SyntaxStyle
import dev.ide.plugin.ui.UiPlugin
import dev.ide.plugin.ui.UiRegistration

class PythonUIPlugin : UiPlugin {

    override val id: String = "dev.codeassist.python"

    override fun contribute(ui: UiRegistration) {
        ui.editorLanguage(
            EditorLanguage(
                id = "python",
                suffixes = PythonFileIcons.SUFFIXES,
                syntax = SyntaxStyle.INDENT_BLOCK,
                stringPrefixes = setOf("f", "r", "b", "u", "rb", "br", "fr", "rf"),
                interpolatingPrefixes = setOf("f", "rf"),
            )
        )
        ui.fileIcon(
            FileIcon(
                id = PythonFileIcons.PYTHON,
                suffixes = PythonFileIcons.SUFFIXES,
                badge = "Py",
                color = 0xFF3776AB
            )
        )
        PythonNewFileTemplates.register(ui)
        ui.screen(Screen(PythonPackagesAction.SCREEN, "Python packages") { PackagesScreen(it) })
    }
}
