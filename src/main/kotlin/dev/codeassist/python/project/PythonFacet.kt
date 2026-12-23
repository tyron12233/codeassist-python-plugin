package dev.codeassist.python.project

import dev.ide.model.Facet
import dev.ide.model.FacetKey

/**
 * The Python project configuration attached to a `python-project` [dev.ide.model.Module]. The core model
 * knows nothing about Python; this facet, contributed by the Python plugin, carries the metadata declared
 * in `pyproject.toml`'s `[project]` table: `name`, `version`, `dependencies`, and `requiresPython`.
 *
 * For a project whose `pyproject.toml` is the source of truth, [PythonImporter] re-derives this facet on
 * every sync, the way `AndroidFacet` is re-derived from a Gradle build. For a natively-created module with
 * no `pyproject.toml` yet, [PythonModuleType.defaultFacets] seeds an empty one so Module Settings has
 * something to show and edit.
 *
 * `dependencies` mirrors `[project].dependencies` only when that array is the module's active manifest.
 * It is NOT read by `PythonPackageInstaller`, which talks to `pyproject_deps`/`requirements.txt` directly
 * and does not depend on the project model. This facet is the project-model-visible projection of the same
 * data, not a second source pip installs from.
 *
 * Persisted to the `[python]` table of `module.toml` by [PythonFacetCodec].
 */
data class PythonFacet(
    /** `[project].name`, or null when `pyproject.toml` is absent or does not declare it. */
    val name: String? = null,

    /** `[project].version`, or null when `pyproject.toml` is absent or does not declare it. */
    val version: String? = null,

    /**
     * `[project].dependencies`, in declaration order. Empty when there is none
     * (a requirements.txt-only project).
     */
    val dependencies: List<String> = emptyList(),

    /**
     * `[project].requires-python` (e.g. `">=3.9,<4.0"`), or null when `pyproject.toml` is absent or does
     * not declare it. [PythonImporter] compares this against the bundled interpreter via
     * [PythonVersionSpec].
     */
    val requiresPython: String? = null,
) : Facet {
    override val key: FacetKey<PythonFacet>
        get() = KEY

    companion object {
        /** The single shared key — facet lookup is identity-based, so always reference this instance. */
        val KEY = FacetKey<PythonFacet>("python")
    }
}

