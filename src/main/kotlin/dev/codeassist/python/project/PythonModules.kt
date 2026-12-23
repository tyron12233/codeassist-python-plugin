package dev.codeassist.python.project

import dev.ide.model.Module

/**
 * The modules this plugin has been handed, by folder, so a file path can be traced to its module.
 *
 * The editor's decoration pass (the Run gutter) gets only a path, and a run mark needs the module's name
 * (the Run row's id carries it). Modules are remembered when [PythonContextProvider] sees them, which
 * happens as the IDE prepares a module's analysis context — so a mark may appear only after that has run
 * once for the module, same as the C# plugin's `CsModules`.
 *
 * [PythonLanguageServer.start] races this: it reads [all] once, synchronously, to decide which modules'
 * packages to lease and (re)install — but on a fresh app launch, the file-open that starts the language
 * server and the analysis pass that calls [PythonContextProvider.contextFor] are two independent engine
 * callbacks with no ordering guarantee between them, so [all] can still be empty when the server asks. A
 * module remembered after that point is invisible to it: nothing else re-reads [all], so without
 * [onNewModule] its already-installed packages (installed in a *previous* session, still on disk — see
 * [PythonPackages]) would stay unleased until some unrelated event
 * (editing the manifest) happened to run [PythonLanguageServer.onPackagesChanged] again.
 */
internal object PythonModules {

    private val byDir = LinkedHashMap<String, Module>()

    /** Set by [PythonPlugin] so a module remembered after the server already started still gets leased. */
    @Volatile
    private var onNewModule: ((Module) -> Unit)? = null

    fun setOnNewModule(callback: ((Module) -> Unit)?) {
        onNewModule = callback
    }

    fun remember(module: Module) {
        val key = module.dir.path.trimEnd('/')
        val isNew = synchronized(this) {
            byDir.put(key, module) == null
        }

        // Outside the lock: the callback calls back into PythonPackages/the installer, which must not run while
        // this object's monitor is held (all() below takes the same lock).
        if (isNew) onNewModule?.invoke(module)
    }

    /** The module owning [path]: the longest remembered folder that contains it. */
    @Synchronized
    fun forPath(path: String): Module? {
        val clean = path.trimEnd('/')
        return byDir.entries
            // The module's own folder counts: a New menu opened on it has that folder as its path.
            .filter { clean == it.key || clean.startsWith(it.key + "/") }
            .maxByOrNull { it.key.length }
            ?.value
    }

    /** Every module remembered so far. A snapshot: a module seen after this call is not in it. */
    @Synchronized
    fun all(): List<Module> = byDir.values.toList()
}

