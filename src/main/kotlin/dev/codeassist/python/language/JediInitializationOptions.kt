package dev.codeassist.python.language

 /**
 * Builds the `initializationOptions` JSON passed to jedi-language-server.
 *
 * Kept independent of SPI types so the output can be tested offline.
 *
 * Jedi reads `workspace.extraPaths` only during initialization.
 * Its `didChangeConfiguration` handler does not update these paths, so package
 * directories must be provided here.
 */
 
internal object JediInitializationOptions {

    /**
     * Disables Jedi diagnostics and adds [extraPaths] to Jedi's `sys.path`.
     *
     * Syntax errors and pyflakes findings are handled by [PythonPyflakesProvider].
     */
    fun json(extraPaths: List<String>): String {
        val paths = extraPaths.joinToString(",") { jsonString(it) }

        return """{"diagnostics":{"enable":false},"workspace":{"extraPaths":[$paths]}}"""
    }

    private fun jsonString(value: String): String =
        "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
}

