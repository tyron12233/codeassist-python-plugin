package dev.codeassist.python.editor

import dev.codeassist.python.build.PythonRunIds
import dev.codeassist.python.build.PythonTestIds
import dev.codeassist.python.language.entry.PythonEntryScan
import dev.codeassist.python.language.entry.PythonMains
import dev.codeassist.python.language.entry.PythonTestScan
import dev.codeassist.python.project.PythonModules
import dev.ide.plugin.editor.DecorationTint
import dev.ide.plugin.editor.EditorDecorationContext
import dev.ide.plugin.editor.EditorDecorationProvider
import dev.ide.plugin.editor.EditorDecorations
import dev.ide.plugin.editor.GutterMark
import java.nio.file.Paths

/**
 * Provides Run gutter marks for individual unittest classes and test methods.
 *
 * Only files recognized by [PythonMains.testFiles] receive decorations.
 * Each mark runs the corresponding test target exposed by the Run picker.
 */
internal class PythonTestGutter : EditorDecorationProvider {

    override val id = "python.test.gutter"

    override fun appliesTo(ctx: EditorDecorationContext): Boolean =
        ctx.path.endsWith(".py", ignoreCase = true)

    override suspend fun decorate(
        ctx: EditorDecorationContext
    ): EditorDecorations {
        val module = PythonModules.forPath(ctx.path)
            ?: return EditorDecorations.EMPTY

        val moduleDir = Paths.get(module.dir.path)
            .toAbsolutePath()
            .normalize()

        val file = Paths.get(ctx.path)
            .toAbsolutePath()
            .normalize()

        // Ensure every gutter mark corresponds to an available test target.
        if (PythonMains.testFiles(moduleDir).none { it == file }) {
            return EditorDecorations.EMPTY
        }

        val targets = PythonTestScan.targets(ctx.text, moduleDir)
        if (targets.isEmpty()) return EditorDecorations.EMPTY

        val relativePath = moduleDir.relativize(file).toString()

        return EditorDecorations(
            gutter = targets.map { target ->
                GutterMark(
                    line = PythonEntryScan.lineOf(ctx.text, target.offset),
                    iconId = "run",
                    tint = DecorationTint.Success,
                    tooltip = "Test ${target.name}",
                    actionId = PythonRunIds.GUTTER_ACTION_PREFIX +
                        PythonTestIds.taskId(
                            module.name,
                            relativePath,
                            target.name
                        ),
                    order = 100
                )
            }
        )
    }
}
