package io.zenwave360.lsp.core.zdl

import io.zenwave360.lsp.core.contracts.CompletionItem
import io.zenwave360.lsp.core.contracts.DocumentSymbolRef
import io.zenwave360.lsp.core.contracts.HoverResult
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.Range
import io.zenwave360.lsp.core.rules.LineIndex

/**
 * Completion and hover for `@commitOn`, `@success` and `@failure` (spec:dsl-kotlin/command-outcomes#co-r3,
 * spec:dsl-kotlin/command-outcomes#co-r4): keys, and values from the method the annotation is on (its states, events and errors).
 * Read from the text, so it works while the annotation is still open; [model] only adds the states of the lifecycle's enum.
 */
internal class ZdlOutcomes(private val uri: String, private val text: String, private val model: Map<String, Any?>?) {
    private val index = LineIndex(text)

    private class Open(val annotation: String, val argsStart: Int)

    /** The signature of the method below an offset, and its `@transition` states. */
    private class Method(val name: String, val returnType: String?, val errors: List<String>, val events: List<String>, val from: List<String>, val to: List<String>)

    fun completion(position: Position): List<CompletionItem> {
        val offset = index.offset(position)
        val open = openAnnotation(offset) ?: return emptyList()
        val method = methodBelow(offset) ?: return emptyList()
        val args = text.substring(open.argsStart, offset)
        if (open.annotation == "commitOn") return method.errors.map { item(it, "value", "error of ${method.name}") }
        val segment = args.substringAfterLast(',')
        val key = Regex("""^\s*(\w+)\s*:""").find(segment)?.groupValues?.get(1)
        if (key == null) {
            val used = Regex("""(\w+)\s*:""").findAll(args).map { it.groupValues[1] }.toSet()
            return KEYS.getValue(open.annotation).filter { it.first !in used }.map { (k, doc) -> item(k, "property", doc, "$k: ") }
        }
        val values = when (key) {
            "to" -> method.to
            "from" -> if (open.annotation == "failure") allStates(method) else method.from
            "returns" -> listOfNotNull(method.returnType)
            "error" -> method.errors
            "events" -> method.events
            else -> emptyList()
        }
        return values.distinct().map { item(it, "value", "$key of ${method.name}") }
    }

    fun hover(position: Position): HoverResult? {
        val offset = index.offset(position)
        val match = Regex("""@(commitOn|success|failure)\b""").findAll(text).firstOrNull { offset in it.range.first..it.range.last + 1 } ?: return null
        val range = Range(index.position(match.range.first), index.position(match.range.last + 1))
        return HoverResult(DocumentSymbolRef(uri, "annotations.${match.groupValues[1]}", range), HOVERS.getValue(match.groupValues[1]), range)
    }

    /** The `@success`, `@failure` or `@commitOn` whose parenthesis is open at [offset], on the lines above it. */
    private fun openAnnotation(offset: Int): Open? {
        val match = Regex("""@(commitOn|success|failure)\s*\(""").findAll(text.substring(0, offset)).lastOrNull() ?: return null
        val args = text.substring(match.range.last + 1, offset)
        if (args.count { it == ')' } >= args.count { it == '(' } + 1) return null
        return Open(match.groupValues[1], match.range.last + 1)
    }

    /** The first method signature after the annotations below [offset], with the `@transition` among those annotations. */
    private fun methodBelow(offset: Int): Method? {
        val lineEnd = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
        val rest = text.substring(lineEnd)
        val signature = Regex("""^[ \t]*(\w+)[ \t]*\(([^)\n]*)\)[ \t]*([^\n{]*)""", RegexOption.MULTILINE).find(rest) ?: return null
        val annotations = rest.substring(0, signature.range.first)
        val tail = signature.groupValues[3].substringBefore("//")
        val union = tail.substringBefore("withEvents").split('|').map { it.trim().removeSuffix("[]").removeSuffix("?") }
        val events = Regex("""\w+""").findAll(tail.substringAfter("withEvents", "")).map { it.value }.toList()
        val transition = Regex("""@transition\s*\(([^)]*)\)""").find(annotations)?.groupValues?.get(1).orEmpty()
        return Method(
            name = signature.groupValues[1],
            returnType = union.firstOrNull()?.takeIf { it.isNotEmpty() && it != "void" },
            errors = union.drop(1).filter { it.isNotEmpty() },
            events = events,
            from = states(transition, "from"),
            to = states(transition, "to"),
        )
    }

    private fun states(transition: String, key: String): List<String> {
        val value = Regex("""\b$key\s*:\s*(\[[^\]]*\]|\w+)""").find(transition)?.groupValues?.get(1) ?: return emptyList()
        return Regex("""\w+""").findAll(value).map { it.value }.toList()
    }

    /** The states of the enum that holds the transition's states, from the model; the transition's own states otherwise. */
    private fun allStates(method: Method): List<String> {
        val own = method.from + method.to
        val enums = model?.get("enums") as? Map<*, *>
        val values = enums?.values?.mapNotNull { (it as? Map<*, *>)?.get("values") as? Map<*, *> }
            ?.map { values -> values.keys.map { it.toString() } }
            ?.firstOrNull { states -> own.any { it in states } }
        return values ?: own
    }

    private fun item(label: String, kind: String, detail: String, insert: String = label) = CompletionItem(label, kind, detail, insert)

    private companion object {
        val KEYS = mapOf(
            "success" to listOf(
                "to" to "the state the command leaves the entity in",
                "from" to "the states this outcome applies to; all the transition's from when omitted",
                "returns" to "what the method returns on this outcome",
                "events" to "the events emitted on this outcome",
            ),
            "failure" to listOf(
                "to" to "the state saved on this failure; omit it for a rejection that changes nothing",
                "from" to "the states this outcome applies to; a state outside every from is a declared rejection",
                "error" to "the error of the method this failure throws",
                "returns" to "what the method returns on this outcome",
                "events" to "the events emitted on this outcome",
            ),
        )
        val HOVERS = mapOf(
            "success" to "**@success** — a successful outcome of the command: `to`, `from`, `returns`, `events`. Read by the model checker and the state diagram; generators ignore it.",
            "failure" to "**@failure** — a failed outcome: `to` (omit for no change), `from`, `error`, `returns`, `events`. A `from` outside every `@transition` row declares a rejection there instead of an E5.",
            "commitOn" to "**@commitOn** — errors of the method that commit the transaction instead of rolling it back (`noRollbackFor`, `dontRollbackOn`).",
        )
    }
}
