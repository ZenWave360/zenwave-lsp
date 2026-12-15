package io.zenwave360.lsp.core.architecture

import io.zenwave360.lsp.core.platform.ConceptAtResult
import io.zenwave360.lsp.core.platform.WorkspaceStatus
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The JSON both servers send for `zenwave/conceptAt` and `zenwave/workspaceStatus`. */
object ArchitectureRequestsJson {
    /** `{concepts: [{id, kind, name, identityOrigin}], truncated, architectureResolved}`. */
    fun conceptAt(result: ConceptAtResult): String =
        buildJsonObject {
            put(
                "concepts",
                buildJsonArray {
                    result.concepts.forEach { concept ->
                        add(
                            buildJsonObject {
                                put("id", concept.id)
                                put("kind", concept.kind)
                                put("name", concept.name)
                                put("identityOrigin", concept.identityOrigin)
                            },
                        )
                    }
                },
            )
            put("truncated", result.truncated)
            put("architectureResolved", result.architectureResolved)
        }.toString()

    /** `{state, manifestUri?, message?}`; `state` is `none`, `building`, `ready`, `stale` or `failed`. */
    fun workspaceStatus(status: WorkspaceStatus): String =
        buildJsonObject {
            put("state", status.state.name.lowercase())
            status.manifestUri?.let { put("manifestUri", it) }
            status.message?.let { put("message", it) }
        }.toString()
}
