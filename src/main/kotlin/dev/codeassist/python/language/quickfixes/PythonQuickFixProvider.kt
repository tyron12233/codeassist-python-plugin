package dev.codeassist.python.language.quickfixes

import dev.codeassist.python.language.diagnostics.AddRequirement
import dev.codeassist.python.language.diagnostics.PythonStdlibModules
import dev.codeassist.python.language.diagnostics.requirementFor
import dev.codeassist.python.language.imports.PythonImportPlacement
import dev.codeassist.python.language.imports.PythonNameIndex
import dev.codeassist.python.sdk.PythonSdk
import dev.ide.analysis.AnalysisTarget
import dev.ide.analysis.CodeActionKind
import dev.ide.analysis.Codes
import dev.ide.analysis.Diagnostic
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.analysis.QuickFixProvider
import dev.ide.analysis.WorkspaceEdit
import dev.ide.lang.LanguageId
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.platform.notify.UserMessages
import java.nio.file.Paths

/**
 * Quick fixes for pyflakes findings:
 * - an unused import is removed, when it is a single-name import line;
 * - an unused variable is removed, when its value is a literal;
 * - an undefined name gets an import of each stdlib module or installed package that defines it, from [names]. A
 *   package the manifest does not declare also gets its requirement in the same action.
 * - an undefined name with no import candidate, used as a call or attribute base, gets a requirement fix when pip
 *   finds the package (see [requirementForUndefined]).
 *
 * Removals take one whole line, and only when that line is exactly the statement pyflakes reported. A line with
 * several names, or a value that could have side effects, gets no fix.
 */
internal class PythonQuickFixProvider(
    private val names: PythonNameIndex,
    private val sdk: PythonSdk,
    private val stdlib: PythonStdlibModules,
    private val messages: UserMessages? = null,
) : QuickFixProvider {

    override val forCodes = setOf(
        Codes.UNUSED_IMPORT,
        Codes.UNUSED_LOCAL,
        Codes.UNRESOLVED_REFERENCE,
    )
    override val languages = setOf(LanguageId("python"))

    override fun fixes(diagnostic: Diagnostic, target: AnalysisTarget): List<QuickFix> {
        val source = target.parsed.text().toString()
        val start = diagnostic.range.start
        if (start !in 0..source.length) return emptyList()

        val line = lineAt(source, start) ?: return emptyList()

        return when (diagnostic.code) {
            Codes.UNUSED_IMPORT ->
                if (IMPORT_LINE.matches(line)) {
                    listOf(RemoveLine("Remove unused import", line))
                } else {
                    emptyList()
                }

            Codes.UNUSED_LOCAL -> {
                val name = QUOTED.find(diagnostic.message)?.groupValues?.get(1) ?: return emptyList()
                val assignment = LITERAL_ASSIGNMENT.matchEntire(line) ?: return emptyList()

                if (assignment.groupValues[1] != name) {
                    emptyList()
                } else {
                    listOf(RemoveLine("Remove unused variable '$name'", line))
                }
            }

            Codes.UNRESOLVED_REFERENCE -> {
                val name = source.substring(start).takeWhile { it.isLetterOrDigit() || it == '_' }

                if (name.isEmpty()) {
                    emptyList()
                } else {
                    val candidates = names.candidates(name, Paths.get(target.module.dir.path))
                        .take(MAX_IMPORT_FIXES)

                    if (candidates.isNotEmpty()) {
                        candidates.map { withRequirement(AddImport(name, it), it.module, target) }
                    } else {
                        listOfNotNull(requirementForUndefined(name, source, start, target))
                    }
                }
            }

            else -> emptyList()
        }
    }

    private class RemoveLine(
        override val title: String,
        private val line: String,
    ) : QuickFix {
        override val kind = CodeActionKind.QUICK_FIX

        override suspend fun computeEdits(ctx: FixContext): WorkspaceEdit {
            // Find the line in the live buffer, since it may have changed since the fix menu was built.
            val source = ctx.target.parsed.text().toString()
            val (start, end) = removalRange(source, line) ?: return WorkspaceEdit.EMPTY

            return WorkspaceEdit.of(
                ctx.target.file,
                DocumentEdit(start, end - start, ""),
            )
        }
    }

    /**
     * A name with no import candidate, used as a call or attribute base, may be a package the manifest lacks.
     * Only pip can say whether it is one, so the fix adds the line only when pip finds the package.
     *
     * The package isn't installed/indexed yet (that's exactly why [PythonNameIndex.candidates] came back empty),
     * so unlike [withRequirement] there is no [PythonNameIndex.Import] to pair the requirement with - the fix
     * used to add only the manifest line and leave the name unimported even after the package installed. `name.attr`
     * is the dotted-attribute idiom for "`name` is itself the imported module" (the same assumption
     * [PythonNameIndex.Import.isModule] encodes elsewhere), so that case also adds `import $name`. A bare call
     * `name(...)` stays requirement-only: without an index entry there's no way to tell whether `name` is a module
     * or a top-level callable from `from <dist> import name`, and guessing wrong would add a bad import.
     */
    private fun requirementForUndefined(
        name: String,
        source: String,
        start: Int,
        target: AnalysisTarget,
    ): QuickFix? {
        val after = source.getOrNull(start + name.length) ?: return null
        if (after != '(' && after != '.') return null

        val moduleDir = Paths.get(target.module.dir.path)
        val dist = requirementFor(sdk, moduleDir, name, stdlib.cachedNames()) ?: return null
        val requirementFix = AddRequirement(dist, name, moduleDir, sdk, messages = messages)

        return if (after == '.') {
            AddImportAndRequirement(AddPlainImport("import $name"), requirementFix)
        } else {
            requirementFix
        }
    }

    /** The import fix, with the requirement added too when [module] is a package the manifest does not declare. */
    private fun withRequirement(
        importFix: QuickFix,
        module: String,
        target: AnalysisTarget,
    ): QuickFix {
        val moduleDir = Paths.get(target.module.dir.path)

        // A requirement names a distribution, and its import name is the top-level package. `rich.console` is a module
        // inside `rich`, so the dotted path must never reach the manifest.
        val top = module.substringBefore('.')
        val dist = requirementFor(sdk, moduleDir, top, stdlib.cachedNames()) ?: return importFix

        return AddImportAndRequirement(
            importFix,
            AddRequirement(dist, top, moduleDir, sdk, messages = messages),
        )
    }

    private class AddImport(
        private val name: String,
        private val candidate: PythonNameIndex.Import,
    ) : QuickFix {
        private val statement =
            if (candidate.isModule) {
                "import ${candidate.module}"
            } else {
                "from ${candidate.module} import $name"
            }

        override val title = "Add $statement"
        override val kind = CodeActionKind.QUICK_FIX

        override suspend fun computeEdits(ctx: FixContext): WorkspaceEdit =
            addImportEdit(ctx, statement)
    }

    /** Like [AddImport], but for a statement built directly (no [PythonNameIndex.Import] candidate on hand). */
    private class AddPlainImport(private val statement: String) : QuickFix {
        override val title = "Add $statement"
        override val kind = CodeActionKind.QUICK_FIX

        override suspend fun computeEdits(ctx: FixContext): WorkspaceEdit =
            addImportEdit(ctx, statement)
    }

    private companion object {
        const val MAX_IMPORT_FIXES = 5

        val QUOTED = Regex("""'([^']+)'""")

        // One import statement with one name, optionally aliased and optionally commented.
        val IMPORT_LINE = Regex(
            """\s*(?:import\s+[\w.]+(?:\s+as\s+\w+)?|from\s+[\w.]+\s+import\s+\w+(?:\s+as\s+\w+)?)\s*(?:#.*)?"""
        )

        // `name = <literal>`. Group 1 is the name. A literal has no side effects, so removing the line is safe.
        val LITERAL_ASSIGNMENT = Regex(
            """\s*(\w+)\s*=\s*(?:-?\d+(?:\.\d+)?|'[^'\\]*'|"[^"\\]*"|True|False|None)\s*(?:#.*)?"""
        )
    }
}

/** The edit that inserts [statement] as a new import line, or no edit when the buffer already has it. */
private suspend fun addImportEdit(ctx: FixContext, statement: String): WorkspaceEdit {
    // Read the live buffer, since it may have changed since the fix menu was built.
    val source = ctx.target.parsed.text().toString()
    if (source.lines().any { it.trim() == statement }) return WorkspaceEdit.EMPTY

    val (offset, text) = PythonImportPlacement.placement(source, statement)
    return WorkspaceEdit.of(ctx.target.file, DocumentEdit(offset, 0, text))
}

/** The whole line of [source] that contains [offset], without its line break. */
private fun lineAt(source: String, offset: Int): String? {
    if (offset !in 0..source.length) return null

    val start = source.lastIndexOf('\n', offset - 1) + 1
    val newline = source.indexOf('\n', offset)
    val end = if (newline < 0) source.length else newline

    return source.substring(start, end).removeSuffix("\r")
}

/**
 * The range of the one line in [source] that equals [line], including its line break.
 * Null when no line or more than one line matches, so an ambiguous edit is never made.
 */
private fun removalRange(source: String, line: String): Pair<Int, Int>? {
    var matches = 0
    var found: Pair<Int, Int>? = null
    var start = 0

    while (true) {
        val newline = source.indexOf('\n', start)
        val end = if (newline < 0) source.length else newline

        if (source.substring(start, end).removeSuffix("\r") == line) {
            matches++
            found = start to (if (newline < 0) source.length else newline + 1)
        }

        if (newline < 0) break
        start = newline + 1
    }

    return if (matches == 1) found else null
}

/** An import fix that also adds the package to `requirements.txt`, when the package is not declared yet. */
private class AddImportAndRequirement(
    private val importFix: QuickFix,
    private val requirement: QuickFix,
) : QuickFix {
    override val title = importFix.title
    override val kind = importFix.kind

    override suspend fun computeEdits(ctx: FixContext): WorkspaceEdit =
        importFix.computeEdits(ctx) + requirement.computeEdits(ctx)
}

