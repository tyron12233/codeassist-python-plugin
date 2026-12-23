package dev.codeassist.python.project.templates

import dev.codeassist.python.project.PythonModuleType
import dev.codeassist.python.ui.PythonFileIcons
import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.template.ProjectScaffold
import dev.ide.model.template.ProjectTemplate
import dev.ide.model.template.TemplateArgs
import dev.ide.model.template.TemplateCategory
import dev.ide.model.template.TemplateId
import dev.ide.model.template.TemplateParameter


/** Creates a small Python command-line project that runs with the plugin's bundled interpreter. */
class PythonConsoleTemplate : ProjectTemplate {

    override val id = TemplateId("python-console")
    override val displayName = "Python Console App"
    override val description =
        "A Python command-line program, run on the device with the bundled interpreter."
    override val category = TemplateCategory.OTHER
    override val iconId = PythonFileIcons.PYTHON

    override fun parameters(): List<TemplateParameter> = emptyList()

    override fun generate(scaffold: ProjectScaffold, args: TemplateArgs) {
        val packageName = distributionName(args.name)
        createModule(scaffold, args, packageName)
        writeProjectFiles(scaffold, args.name, packageName)
    }

    private fun createModule(scaffold: ProjectScaffold, args: TemplateArgs, moduleName: String) {
        scaffold.workspace.beginModification().apply {
            addProject(args.name, BuildSystemId.NATIVE, scaffold.rootDir)
            commit()
        }

        scaffold.workspace.projects.first { it.name == args.name }
            .beginModification()
            .apply {
                addModule(moduleName, scaffold.moduleType(PythonModuleType.ID)).apply {
                    dirRelPath = ""
                    languageLevel = scaffold.languageLevel

                    addContentRoot(
                        "main",
                        "",
                        setOf(PythonModuleType.PYTHON_SOURCE, ContentRole.SOURCE),
                    )
                    addContentRoot("main", ".venv", setOf(ContentRole.EXCLUDED))
                    addContentRoot("main", "__pycache__", setOf(ContentRole.EXCLUDED))
                    addContentRoot("main", ".pytest_cache", setOf(ContentRole.EXCLUDED))
                }
                commit()
            }
    }

    private fun writeProjectFiles(scaffold: ProjectScaffold, projectName: String, packageName: String) {
        scaffold.writeText("main.py", program())
        scaffold.writeText("pyproject.toml", pyproject(packageName))
        scaffold.writeText(".gitignore", GITIGNORE)
        scaffold.writeText("README.md", readme(projectName))
    }

    /**
     * Creates the primary package manifest.
     *
     * A distribution name needs no TOML escaping. The empty dependency list is populated
     * later by the package system when a fix or import requires an additional package.
     */
    private fun pyproject(packageName: String) = """
        [project]
        name = "$packageName"
        version = "0.1.0"
        dependencies = []
    """.trimIndent() + "\n"

    private fun program() = """
        def main():
            name = input("What is your name? ").strip()
            if not name:
                print("No name given.")
                raise SystemExit(1)

            print(f"Hello, {name}! This program ran on your device.")


        if __name__ == "__main__":
            main()
    """.trimIndent() + "\n"

    private fun readme(projectName: String) = """
        # $projectName

        A small Python console application run by the Python plugin's bundled interpreter.

        - `main.py` is the program entry point.
        - Press Run to execute it. Output appears in the Run console, and text entered there is sent to standard input.
        - The first run prepares the bundled Python runtime. No network access or external packages are required.
        - Python errors and the process exit code are shown in the Run console.
    """.trimIndent() + "\n"

    internal companion object {
        private const val GITIGNORE =
            "__pycache__/\n*.py[cod]\n.venv/\n.pytest_cache/\n"

        private const val FALLBACK_NAME = "app"

        private val NOT_IN_NAME = Regex("[^A-Za-z0-9_.-]+")

        /**
         * The name pyproject.toml and the module take from a project named [projectName]: ASCII letters, digits,
         * '_', '-' and '.', with a letter or digit at both ends ("My App" is "My-App").
         */
        fun distributionName(projectName: String): String =
            projectName.replace(NOT_IN_NAME, "-").trim('-', '_', '.').ifEmpty { FALLBACK_NAME }
    }
}
