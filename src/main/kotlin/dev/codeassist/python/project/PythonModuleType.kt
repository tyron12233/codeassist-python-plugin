package dev.codeassist.python.project

import dev.codeassist.python.project.pip.PythonPackages
import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.FacetTemplate
import dev.ide.model.ModuleType
import dev.ide.model.PlatformKind
import dev.ide.model.SourceSetTemplate

/** A Python project whose project directory is also its source root. */
object PythonModuleType : ModuleType {

    const val ID = "python-project"

    override val id = ID
    override val displayName = "Python project"

    override val platform: PlatformKind
        get() = PYTHON_PLATFORM

    override fun defaultSourceSets(): List<SourceSetTemplate> = listOf(
        SourceSetTemplate(
            "main",
            DependencyScope.IMPLEMENTATION,
            mapOf(
                "" to setOf(PYTHON_SOURCE, ContentRole.SOURCE),
                ".venv" to setOf(ContentRole.EXCLUDED),
                "__pycache__" to setOf(ContentRole.EXCLUDED),
                ".pytest_cache" to setOf(ContentRole.EXCLUDED),
                PythonPackages.DIR_NAME to setOf(ContentRole.EXCLUDED),
                PythonPackages.DIR_NEW to setOf(ContentRole.EXCLUDED),
                PythonPackages.DIR_OLD to setOf(ContentRole.EXCLUDED),
            ),
        ),
    )

    // An empty PythonFacet, like AndroidModuleType seeding a default AndroidFacet: Module Settings then has
    // a `[python]` table to show and edit even before a pyproject.toml exists. PythonImporter overwrites
    // this with the real metadata the moment one is found.
    override fun defaultFacets(): List<FacetTemplate> = listOf(
        FacetTemplate(
            PythonFacet.KEY,
            PythonFacetCodec.encode(PythonFacet()),
        ),
    )

    override fun supportedBuildSystems(): Set<BuildSystemId> = setOf(BuildSystemId.NATIVE)

    val PYTHON_SOURCE = ContentRole("python-source")
    val PYTHON_PLATFORM = PlatformKind("PYTHON")
}

