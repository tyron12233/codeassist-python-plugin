package dev.codeassist.python.build


/**
 * Builds and parses task IDs for Python test execution.
 *
 * Supported formats:
 * - `pythonTest:<module>` runs all tests in the module.
 * - `pythonTest:<module>:<file>` runs a single test file.
 * - `pythonTest:<module>:<file>#<Class>` runs a test class.
 * - `pythonTest:<module>:<file>#<Class>.<method>` runs a test method.
 *
 * Test files follow the discovery rules defined by [PythonMains.testFiles].
 */
internal object PythonTestIds {

    const val PREFIX = "pythonTest:"

    class Parsed(
        val module: String,
        val file: String?,
        val target: String?
    )

    /** Creates a task ID for a module, file, class, or method. */
    fun taskId(
        module: String,
        file: String? = null,
        target: String? = null
    ): String {
        return buildString {
            append(PREFIX)
            append(module)

            if (file != null) {
                append(':')
                append(file)

                if (target != null) {
                    append('#')
                    append(target)
                }
            }
        }
    }

    /** Parses a task ID, returning null when it does not match this plugin's prefix. */
    fun parse(id: String): Parsed? {
        if (!id.startsWith(PREFIX)) return null

        val remainder = id.removePrefix(PREFIX)
        val module = remainder.substringBefore(':')

        if (module.isEmpty()) return null

        val tail = remainder.substringAfter(':', "")
            .ifEmpty { null }

        val file = tail?.substringBefore('#')
        val target = tail?.substringAfter('#', "")
            ?.ifEmpty { null }

        return Parsed(
            module = module,
            file = file,
            target = target
        )
    }
}
