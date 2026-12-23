package dev.codeassist.python.project

import dev.ide.model.Module

/**
 * The modules this plugin has been handed, by folder, so that a file's path leads to its module.
 *
 * Some callers get only a path (the Run gutter, the package watcher). A module is remembered when
 * [PythonContextProvider] sees it, as the IDE prepares its analysis, or when the packages screen is opened.
 *
 * The language server can start before that, so it cannot rely on [all] alone: [setOnNewModule]'s callback is how
 * a module seen later still gets its packages.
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

