package io.zenwave360.lsp.core.visualization

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Reads the params that both servers give as the client sent them. What is wrong in them is an [InvalidRequestParamsException]. */
internal object RequestParams {
    /** No params are near it, and what reads JSON calls itself for each level. */
    const val MAX_DEPTH = 200

    fun parse(params: String): JsonObject {
        if (isTooDeep(params)) invalid("the params have more than $MAX_DEPTH levels")
        return Json.parseToJsonElement(params) as? JsonObject ?: invalid("the params must be an object")
    }

    fun textDocumentUri(params: JsonObject): String =
        (params["textDocument"] as? JsonObject)?.string("textDocument", "uri") ?: invalid("textDocument.uri is required")

    fun invalid(message: String): Nothing = throw InvalidRequestParamsException(message)

    fun JsonElement?.orNull(): JsonElement? = takeUnless { it == null || it is JsonNull }

    fun JsonObject.string(parent: String?, name: String): String? = this[name].orNull()?.let { value ->
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid("${path(parent, name)} must be a string")
    }

    fun JsonObject.boolean(parent: String?, name: String): Boolean? = this[name].orNull()?.let { value ->
        (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: invalid("${path(parent, name)} must be a boolean")
    }

    fun strings(value: JsonElement, name: String): List<String> =
        (value as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content ?: invalid("$name must be an array of strings") }
            ?: invalid("$name must be an array of strings")

    fun isTooDeep(json: String): Boolean {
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

    private fun path(parent: String?, name: String) = if (parent == null) name else "$parent.$name"
}
