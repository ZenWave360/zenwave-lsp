package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.Dossier
import io.zenwave360.language.docs.DossierAction
import io.zenwave360.language.docs.DossierInput
import io.zenwave360.language.docs.DossierOutline
import io.zenwave360.language.docs.DossierPreset
import io.zenwave360.language.docs.DossierProblem
import io.zenwave360.language.docs.DossierSelection
import io.zenwave360.language.docs.DossierSince
import io.zenwave360.language.docs.DossierVersion
import io.zenwave360.language.docs.DslDocs
import io.zenwave360.language.docs.SourceKind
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

    /** The version to compare with (spec:flows/dossier#dos-r14), with the paths as the client wrote them. */
    val since: DossierSince?
    private val action: DossierAction?

    init {
        if (isTooDeep(params)) invalid("the params have more than $MAX_DEPTH levels")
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
        candidates = all["candidates"].orNull()?.let { strings(it, "candidates") }
        since = all["since"].orNull()?.let(::since)
        action = all["action"].orNull()?.let(::action)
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

    private fun strings(value: JsonElement, name: String): List<String> =
        (value as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content ?: invalid("$name must be an array of strings") }
            ?: invalid("$name must be an array of strings")

    /** What the client asks for one element, or for the whole selection. */
    private fun action(value: JsonElement): DossierAction {
        val (name, detail) = (value as? JsonObject)?.entries?.singleOrNull() ?: invalid("action must have one of check, full and preset")
        fun change(flag: String, action: (String, Boolean) -> DossierAction): DossierAction {
            val fields = detail as? JsonObject ?: invalid("action.$name must be an object")
            val id = fields.string("action.$name", "id") ?: invalid("action.$name.id is required")
            return action(id, fields.boolean("action.$name", flag) ?: invalid("action.$name.$flag is required"))
        }
        return when (name) {
            "check" -> change("checked", DossierAction::Check)
            "full" -> change("full", DossierAction::Full)
            "preset" -> DossierAction.Preset(decode(DossierPreset.serializer(), detail, "action.preset"))
            else -> invalid("action must have one of check, full and preset")
        }
    }

    /**
     * The answer for [found], the files of the dossier, and [saved], the selection to use when the request has none. [compared] is
     * [since] with the paths of [found].
     */
    suspend fun answer(found: DossierFiles, saved: DossierSelection, compared: DossierSince?): String {
        val input = DossierInput(found.files.map { it.source }, saved, title, date, versions, found.base, compared)
        // The only thread of the JS server attends to others before the models are read.
        yieldToEventLoop()
        val result = docs.dossierRequest(input, action, document)
        fun with(problems: List<DossierProblem>) = found.problems + problems
        return buildJsonObject {
            put("selection", Json.parseToJsonElement(result.selection.toJson()))
            put("outline", JSON.encodeToJsonElement(DossierOutline.serializer(), result.outline.copy(problems = with(result.outline.problems))))
            result.document?.let { put("document", JSON.encodeToJsonElement(Dossier.serializer(), it.copy(problems = with(it.problems)))) }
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

        /** No dossier is near it, and what reads JSON calls itself for each level. */
        private const val MAX_DEPTH = 200

        /** The selection of a dossier file. An [IllegalArgumentException] says why [text] is not one. */
        fun selection(text: String): DossierSelection {
            require(!isTooDeep(text)) { "it has more than $MAX_DEPTH levels" }
            return DossierSelection.fromJson(text)
        }

        private fun isTooDeep(json: String): Boolean {
            var depth = 0
            var quoted = false
            var i = 0
            while (i < json.length) {
                when (json[i]) {
                    '\\' -> i++
                    '"' -> quoted = !quoted
                    '{', '[' -> if (!quoted && ++depth > MAX_DEPTH) return true
                    '}', ']' -> if (!quoted) depth--
                }
                i++
            }
            return false
        }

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
