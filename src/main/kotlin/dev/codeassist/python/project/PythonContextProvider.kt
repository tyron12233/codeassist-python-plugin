package dev.codeassist.python.project

import dev.ide.lang.CompilationContext
import dev.ide.lang.CompilationContextProvider
import dev.ide.lang.LanguageId
import dev.ide.model.Module
import dev.ide.model.Workspace

/**
 * Exists only to be handed a [Workspace] reference. Python has no compile step and so no real compilation
 * context of its own - this always returns null - but `contextFor` is the one callback a plugin gets with a
 * live [Workspace], and [PythonRunSettings] (the module's Run-card entry point) and [PythonModules] (the
 * gutter's path -> module lookup) both need one. Mirrors the C# plugin's `CsContextProvider`.
 */
internal class PythonContextProvider : CompilationContextProvider {

    override val languages = setOf(LanguageId("python"))

    override fun contextFor(
        workspace: Workspace,
        module: Module,
        language: LanguageId,
        variant: Set<String>?,
    ): CompilationContext? {
        PythonRunSettings.remember(workspace)
        PythonModules.remember(module)
        return null
    }
}

