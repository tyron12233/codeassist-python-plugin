package dev.codeassist.python.ui

import dev.codeassist.python.project.PythonModuleType
import dev.codeassist.python.project.PythonModules
import dev.codeassist.python.project.pip.PythonPackages
import dev.ide.model.Module
import dev.ide.model.WORKSPACE_SERVICE
import dev.ide.plugin.action.ActionContext
import dev.ide.plugin.action.ActionEffect
import dev.ide.plugin.action.ActionPlaces
import dev.ide.plugin.action.ActionResult
import dev.ide.plugin.action.IdeAction
import dev.ide.plugin.action.SimpleAction

/** Opens the packages screen, in projects that have a Python module. */
internal class PythonPackagesAction : IdeAction by SimpleAction(
    id = "python.packages",
    text = "Python packages",
    places = setOf(ActionPlaces.COMMAND_PALETTE, ActionPlaces.FILE_CONTEXT, ActionPlaces.MAIN_TOOLBAR),
    iconId = "layers",
    visible = { ctx ->
        val modules = pythonModules(ctx)
        when (ctx.place) {
            // Beside the manifest it edits, not in the way of everything else.
            ActionPlaces.MAIN_TOOLBAR -> modules.isNotEmpty() && isManifest(ctx.activeFilePath)
            ActionPlaces.FILE_CONTEXT ->
                modules.isNotEmpty() && (isManifest(ctx.contextPath) || modules.any { it.dir.path == ctx.contextPath })
            else -> modules.isNotEmpty()
        }
    },
    onPerform = { ctx ->
        // The screen lists the remembered modules, and none is remembered before a Python file was opened.
        pythonModules(ctx).forEach(PythonModules::remember)
        ActionResult.effect(ActionEffect.Navigate(SCREEN))
    },
) {
    companion object {
        const val SCREEN = "dev.codeassist.python.packages"
    }
}

private fun isManifest(path: String?): Boolean = path != null && PythonPackages.isManifest(path)

private fun pythonModules(ctx: ActionContext): List<Module> =
    ctx.workspaceServices.getServiceOrNull(WORKSPACE_SERVICE)?.projects.orEmpty()
        .flatMap { it.modules }
        .filter { it.type.id == PythonModuleType.ID }
