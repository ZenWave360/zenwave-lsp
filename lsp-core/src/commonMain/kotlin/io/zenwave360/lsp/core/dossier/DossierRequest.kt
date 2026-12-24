package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.docs.Dossier
import io.zenwave360.language.docs.DossierInput
import io.zenwave360.language.docs.DossierOutline
import io.zenwave360.language.docs.DossierPreset
import io.zenwave360.language.docs.DossierProblem
import io.zenwave360.language.docs.DossierSelection
import io.zenwave360.language.docs.DossierVersion
import io.zenwave360.language.docs.DslDocs
import io.zenwave360.lsp.core.index.yieldToEventLoop
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The params of `zenwave/dossier` (spec:flows/dossier#dos-r24). Both servers give them as the client sent them. */
internal class DossierRequest(params: String) {
    val uri: String
    val selection: DossierSelection?
    val title: String?
    val date: String?
    val versions: List<DossierVersion>
    val document: Boolean

    /** The files the client found, which go instead of listing the folders: a web client's server cannot list them. */
    val candidates: List<String>?
    private val action: ((DossierInput) -> DossierSelection)?

    init {
        val all = Json.parseToJsonElement(params) as? JsonObject ?: invalid("the params must be an object")
        uri = (all["textDocument"] as? JsonObject)?.string("textDocument", "uri") ?: invalid("textDocument.uri is required")
        selection = all["selection"].orNull()?.let {
            try {
                DossierSelection.fromJson(it.toString())
            } catch (e: IllegalArgumentException) {
                invalid("the selection cannot be read: ${firstLine(e)}")
            }
        }
        title = all.string(null, "title")
        date = all.string(null, "date")
        versions = all["versions"].orNull()?.let { decode(ListSerializer(DossierVersion.serializer()), it, "versions") }.orEmpty()
        document = all.boolean(null, "document") ?: true
        candidates = all["candidates"].orNull()?.let { value ->
            (value as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { uri -> uri.isString }?.content ?: invalid("candidates must be an array of strings") }
                ?: invalid("candidates must be an array of strings")
        }
        action = all["action"].orNull()?.let(::action)
    }

    /** What the client asks for one element, or for the whole selection. */
    private fun action(value: JsonElement): (DossierInput) -> DossierSelection {
        val (name, detail) = (value as? JsonObject)?.entries?.singleOrNull() ?: invalid("action must have one of check, full and preset")
        fun change(flag: String, apply: (DossierInput, String, Boolean) -> DossierSelection): (DossierInput) -> DossierSelection {
            val fields = detail as? JsonObject ?: invalid("action.$name must be an object")
            val id = fields.string("action.$name", "id") ?: invalid("action.$name.id is required")
            val on = fields.boolean("action.$name", flag) ?: invalid("action.$name.$flag is required")
            return { apply(it, id, on) }
        }
        return when (name) {
            "check" -> change("checked", docs::dossierCheck)
            "full" -> change("full", docs::dossierFull)
            "preset" -> decode(DossierPreset.serializer(), detail, "action.preset").let { preset -> { docs.dossierPreset(it, preset) } }
            else -> invalid("action must have one of check, full and preset")
        }
    }

    /** The answer for [found], the files of the dossier, and [saved], the selection to use when the request has none. */
    suspend fun answer(found: DossierFiles, saved: DossierSelection): String {
        val input = DossierInput(found.files.map { it.source }, saved, title, date, versions)
        // The only thread of the JS server attends to others between these steps, each of which reads all the models.
        yieldToEventLoop()
        val current = action?.let { input.copy(selection = it(input)) } ?: input
        yieldToEventLoop()
        val outline = docs.dossierOutline(current)
        yieldToEventLoop()
        val written = if (document) docs.dossier(current) else null
        fun with(problems: List<DossierProblem>) = found.problems + problems
        return buildJsonObject {
            put("selection", Json.parseToJsonElement(current.selection.toJson()))
            put("outline", JSON.encodeToJsonElement(DossierOutline.serializer(), outline.copy(problems = with(outline.problems))))
            written?.let { put("document", JSON.encodeToJsonElement(Dossier.serializer(), it.copy(problems = with(it.problems)))) }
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

        /** Every field of `dsl-docs`, except the null ones, as in the other requests. */
        private val JSON = Json { encodeDefaults = true; explicitNulls = false }

        fun firstLine(e: Exception): String = e.message?.lineSequence()?.firstOrNull() ?: "it is not a dossier"

        private fun invalid(message: String): Nothing = throw InvalidRequestParamsException(message)

        private fun JsonElement?.orNull(): JsonElement? = takeUnless { it == null || it is JsonNull }

        private fun path(parent: String?, name: String) = if (parent == null) name else "$parent.$name"

        private fun JsonObject.string(parent: String?, name: String): String? = this[name].orNull()?.let { value ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid("${path(parent, name)} must be a string")
        }

        private fun JsonObject.boolean(parent: String?, name: String): Boolean? = this[name].orNull()?.let { value ->
            (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: invalid("${path(parent, name)} must be a boolean")
        }

        private fun <T> decode(serializer: DeserializationStrategy<T>, value: JsonElement, name: String): T =
            try {
                IGNORING.decodeFromJsonElement(serializer, value)
            } catch (e: IllegalArgumentException) {
                invalid("$name cannot be read: ${firstLine(e)}")
            }

        private val IGNORING = Json { ignoreUnknownKeys = true }
    }
}
