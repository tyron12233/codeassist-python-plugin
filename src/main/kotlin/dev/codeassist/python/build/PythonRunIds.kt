package dev.codeassist.python.build

import dev.ide.plugin.editor.GutterActions

/**
 * Builds and parses task IDs for Python Run actions.
 *
 * Supported formats:
 * - `pythonRun:<module>` runs the module's configured entry point.
 * - `pythonRun:<module>:<relative path>` runs an individual Python file.
 *
 * The module entry point is resolved using Module Settings > Run,
 * followed by `main.py`, or the first file containing a module-level
 * entry point detected by [PythonEntryScan].
 *
 * IDs follow the host's `<kind>:<module>[:...]` format so the Run button
 * can identify tasks belonging to the current project.
 */
internal object PythonRunIds {

    const val PREFIX = "pythonRun:"

    /** Prefix used to associate editor gutter actions with Run tasks. */
    const val GUTTER_ACTION_PREFIX = GutterActions.RUN_TASK_PREFIX

    class Parsed(
        val module: String,
        val file: String?
    )

    /** Creates a task ID for a module or an individual file. */
    fun taskId(
        module: String,
        file: String? = null
    ): String {
        return buildString {
            append(PREFIX)
            append(module)

            if (file != null) {
                append(':')
                append(file)
            }
        }
    }

    /** Parses a task ID, returning null when it does not match this plugin's prefix. */
    fun parse(id: String): Parsed? {
        if (!id.startsWith(PREFIX)) return null

        val remainder = id.removePrefix(PREFIX)
        val module = remainder.substringBefore(':')

        if (module.isEmpty()) return null

        val file = remainder.substringAfter(':', "")
            .ifEmpty { null }

        return Parsed(
            module = module,
            file = file
        )
    }
}
