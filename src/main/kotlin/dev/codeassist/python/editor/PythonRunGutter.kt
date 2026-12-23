package dev.codeassist.python.editor

import dev.codeassist.python.build.PythonRunIds
import dev.codeassist.python.language.entry.PythonEntryScan
import dev.codeassist.python.language.entry.PythonMains
import dev.codeassist.python.project.PythonModules
import dev.codeassist.python.project.PythonRunSettings
import dev.ide.plugin.editor.DecorationTint
import dev.ide.plugin.editor.EditorDecorationContext
import dev.ide.plugin.editor.EditorDecorationProvider
import dev.ide.plugin.editor.EditorDecorations
import dev.ide.plugin.editor.GutterMark
import java.nio.file.Paths

/**
 * Provides Run gutter marks for Python files containing module-level entry points.
 *
 * Entry points are detected by [PythonEntryScan], including `__main__` guards
 * and top-level `asyncio.run(...)` calls.
 *
 * The configured module entry point uses the module task. Other runnable files
 * receive independent per-file tasks.
 *
 * Module resolution depends on [PythonModules], which is populated during
 * the initial module inspection by PythonContextProvider.
 */
internal class PythonRunGutter : EditorDecorationProvider {

    override val id = "python.run.gutter"

    override fun appliesTo(ctx: EditorDecorationContext): Boolean =
        ctx.path.endsWith(".py", ignoreCase = true)

    override suspend fun decorate(
        ctx: EditorDecorationContext
    ): EditorDecorations {
        val hits = PythonEntryScan.hits(ctx.text).ifEmpty {
            listOfNotNull(PythonEntryScan.scriptLine(ctx.text).takeIf { PythonMains.mayBeScript(Paths.get(ctx.path)) })
        }
        if (hits.isEmpty()) return EditorDecorations.EMPTY

        val module = PythonModules.forPath(ctx.path)
            ?: return EditorDecorations.EMPTY

        val moduleDir = Paths.get(module.dir.path)
            .toAbsolutePath()
            .normalize()

        val file = Paths.get(ctx.path)
            .toAbsolutePath()
            .normalize()

        val override = PythonRunSettings.entryPoint(module, moduleDir)

        val entryPoint = PythonMains.entry(moduleDir, override)
            ?.toAbsolutePath()
            ?.normalize()

        val taskId = if (file != entryPoint) {
            PythonRunIds.taskId(
                module.name,
                moduleDir.relativize(file).toString()
            )
        } else {
            PythonRunIds.taskId(module.name)
        }

        return EditorDecorations(
            gutter = hits.map { offset ->
                GutterMark(
                    line = PythonEntryScan.lineOf(ctx.text, offset),
                    iconId = "run",
                    tint = DecorationTint.Success,
                    tooltip = "Run ${file.fileName}",
                    actionId = PythonRunIds.GUTTER_ACTION_PREFIX + taskId,
                    order = 100
                )
            }
        )
    }
}
