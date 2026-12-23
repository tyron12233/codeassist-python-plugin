package dev.codeassist.python.ui

import dev.codeassist.python.project.PythonModuleType
import dev.codeassist.python.project.PythonModules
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
    places = setOf(ActionPlaces.MORE_MENU, ActionPlaces.COMMAND_PALETTE),
    visible = { pythonModules(it).isNotEmpty() },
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

private fun pythonModules(ctx: ActionContext): List<Module> =
    ctx.workspaceServices.getServiceOrNull(WORKSPACE_SERVICE)?.projects.orEmpty()
        .flatMap { it.modules }
        .filter { it.type.id == PythonModuleType.ID }
