package dev.codeassist.python.project

import dev.ide.model.FacetCodec

/**
 * Round-trips [PythonFacet] through the `[python]` table of `module.toml`, the way `AndroidFacetCodec`
 * round-trips `AndroidFacet` through `[android]`.
 *
 * `name`/`version` are omitted when unset (absent key, not null — see [FacetCodec]'s own doc comment) so an
 * in-memory facet with no `pyproject.toml` behind it compares structurally equal to a reload. `dependencies`
 * is always emitted, even empty: Module Settings derives its editable list from the encoded map, and a key
 * that only appears once a dependency exists would leave no field to add the first one from.
 */
object PythonFacetCodec : FacetCodec<PythonFacet> {
    override val key
        get() = PythonFacet.KEY

    override val tomlTable = "python"

    override fun encode(facet: PythonFacet): Map<String, Any?> = buildMap {
        facet.name?.let { put("name", it) }
        facet.version?.let { put("version", it) }
        facet.requiresPython?.let { put("requiresPython", it) }
        put("dependencies", facet.dependencies)
    }

    override fun decode(values: Map<String, Any?>): PythonFacet = PythonFacet(
        name = (values["name"] as? String)?.takeIf { it.isNotBlank() },
        version = (values["version"] as? String)?.takeIf { it.isNotBlank() },
        dependencies = (values["dependencies"] as? List<*>)?.mapNotNull { it as? String }
            ?: emptyList(),
        requiresPython = (values["requiresPython"] as? String)?.takeIf { it.isNotBlank() },
    )
}

