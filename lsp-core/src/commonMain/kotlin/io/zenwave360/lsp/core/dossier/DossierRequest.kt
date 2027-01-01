package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.Dossier
import io.zenwave360.language.docs.DossierDesign
import io.zenwave360.language.docs.DossierInput
import io.zenwave360.language.docs.DossierSince
import io.zenwave360.language.docs.DossierVersion
import io.zenwave360.language.docs.DslDocs
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.lsp.core.index.yieldToEventLoop
import io.zenwave360.lsp.core.visualization.RequestParams
import io.zenwave360.lsp.core.visualization.RequestParams.invalid
import io.zenwave360.lsp.core.visualization.RequestParams.orNull
import io.zenwave360.lsp.core.visualization.RequestParams.string
import io.zenwave360.lsp.core.visualization.RequestParams.strings
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The params of `zenwave/dossier` (spec:flows/dossier#dos-r42). Both servers give them as the client sent them. */
internal class DossierRequest(params: String) {
    /** The iteration or the `project.md` that the dossier is about. */
    val uri: String

    /** The `project.md` of an iteration; without it, the nearest one above the iteration. */
    val project: String?
    val title: String?
    val date: String?
    val versions: List<DossierVersion>

    /** What the annex of an export has; without it there is none. */
    val design: DossierDesign?

    /** The files the client found, which go instead of listing the folders: a web client's server cannot list them. */
    val candidates: List<String>?

    /** The version to compare with (spec:flows/dossier#dos-r14), with the paths as the client wrote them. */
    val since: DossierSince?

    init {
        val all = RequestParams.parse(params)
        uri = RequestParams.textDocumentUri(all)
        project = all.string(null, "project")
        title = all.string(null, "title")
        date = all.string(null, "date")
        versions = all["versions"].orNull()?.let { decode(ListSerializer(DossierVersion.serializer()), it, "versions") }.orEmpty()
        design = all["design"].orNull()?.let { decode(DossierDesign.serializer(), it, "design") }
        candidates = all["candidates"].orNull()?.let { strings(it, "candidates") }
        since = all["since"].orNull()?.let(::since)
    }

    private fun since(value: JsonElement): DossierSince {
        val since = value as? JsonObject ?: invalid("since must be an object")
        val files = since["files"] as? JsonArray ?: invalid("since.files must be an array")
        return DossierSince(
            since.string("since", "label") ?: invalid("since.label is required"),
            files.mapIndexed { i, element ->
                val name = "since.files[$i]"
                val file = element as? JsonObject ?: invalid("$name must be an object")
                val path = file.string(name, "path") ?: invalid("$name.path is required")
                val kind = KINDS[path.substringAfterLast('.').lowercase()] ?: invalid("$name.path must be the path of a .zfl, .zdl or .md file")
                DocsSource(kind, path, file.string(name, "text") ?: invalid("$name.text is required"))
            },
            since["missing"].orNull()?.let { strings(it, "since.missing") }.orEmpty(),
        )
    }

    /** The answer for [found], the files of the dossier. */
    suspend fun answer(found: DossierFiles): String {
        val input = DossierInput(found.files.map { it.source }, found.iteration, title, date, versions, found.base, found.since, found.root, design)
        // The only thread of the JS server attends to others before the models are read.
        yieldToEventLoop()
        val dossier = docs.dossier(input)
        return buildJsonObject {
            put("document", JSON.encodeToJsonElement(Dossier.serializer(), dossier.copy(problems = found.problems + dossier.problems)))
            put("sources", buildJsonArray {
                found.files.forEach { file ->
                    add(buildJsonObject {
                        put("path", file.source.path)
                        put("uri", file.uri)
                        put("kind", file.source.kind.name)
                    })
                }
            })
        }.toString()
    }

    companion object {
        private val docs = DslDocs()

        private val KINDS = mapOf("zfl" to SourceKind.ZFL, "zdl" to SourceKind.ZDL, "md" to SourceKind.USE_CASE)

        /** Every field of `dsl-docs`, except the null ones, as in the other requests. */
        private val JSON = Json { encodeDefaults = true; explicitNulls = false }

        private fun <T> decode(serializer: DeserializationStrategy<T>, value: JsonElement, name: String): T =
            try {
                IGNORING.decodeFromJsonElement(serializer, value)
            } catch (e: IllegalArgumentException) {
                invalid("$name cannot be read: ${e.message?.lineSequence()?.firstOrNull()}")
            }

        private val IGNORING = Json { ignoreUnknownKeys = true }
    }
}
