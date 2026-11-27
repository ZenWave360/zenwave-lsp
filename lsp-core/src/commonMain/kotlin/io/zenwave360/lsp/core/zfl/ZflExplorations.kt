package io.zenwave360.lsp.core.zfl

import io.zenwave360.language.eventflow.view.ZflTraceToMermaidTransformer
import io.zenwave360.language.zfl.explore.ZflExploration
import io.zenwave360.language.zfl.explore.ZflExplorationFinding
import io.zenwave360.language.zfl.explore.ZflStartExploration
import io.zenwave360.language.zfl.explore.ZflTraceStep
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.lsp.core.contracts.RelatedDocuments
import io.zenwave360.lsp.core.platform.PlatformReadWriteLock
import io.zenwave360.lsp.core.visualization.FlowFindingRef
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A flow and what the explorer found for it. */
internal class ZflExplored(val flow: ZflFlow, val exploration: ZflExploration)

/**
 * The explorations of the documents last checked, kept so that a request, or the next diagnostics, with the same inputs does not
 * explore again. The key is the document, its version, the ZDLs it was read against, the flow, the semantics and the checks.
 */
internal class ZflExplorationCache(private val capacity: Int = 16) {
    private val lock = PlatformReadWriteLock()
    private val entries = linkedMapOf<String, ZflExploration>()

    fun getOrPut(key: String, compute: () -> ZflExploration): ZflExploration {
        lock.write { entries.remove(key)?.also { entries[key] = it } }?.let { return it }
        val computed = compute()
        lock.write {
            entries[key] = computed
            while (entries.size > capacity) entries.remove(entries.keys.first())
        }
        return computed
    }

    companion object {
        fun key(uri: String, version: Int, related: RelatedDocuments, flow: String, semantics: Map<String, String>?, checks: List<String>?): String =
            listOf(
                uri, version.toString(), flow,
                semantics.orEmpty().entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" },
                checks?.sorted()?.joinToString(",") ?: "*",
                related.uris.sorted().joinToString(",") { "$it#${related.get(it)?.text?.length}:${related.get(it)?.text?.hashCode()}" },
            ).joinToString("|")
    }
}

/** `zenwave/flowStateGraph` and `zenwave/flowTrace`: what to ask of one start of an exploration (spec:dsl-kotlin/flow-explorer#fx-r11, #fx-r12). */
internal object ZflExplorationViews {

    fun startOf(explored: ZflExplored, start: String?): ZflStartExploration {
        val starts = explored.exploration.starts
        val names = starts.map { it.start }
        return when {
            start != null -> starts.firstOrNull { it.start == start }
                ?: throw InvalidRequestParamsException("unknown start '$start', the flow has ${names.joinToString(", ").ifEmpty { "none" }}")
            starts.size == 1 -> starts.single()
            starts.isEmpty() -> throw InvalidRequestParamsException("the flow declares no start")
            else -> throw InvalidRequestParamsException("start is required, the flow has ${names.joinToString(", ")}")
        }
    }

    fun graph(explored: ZflExplored, start: String?): String =
        startOf(explored, start).graphJson(explored.exploration.flow, explored.exploration.semantics)

    /** `{mermaid, trace}` of a finding (its last step marked with the check) or of the shortest trace to a state (unmarked). */
    fun trace(explored: ZflExplored, start: String?, finding: FlowFindingRef?, stateId: String?): String {
        if (finding != null && stateId != null) throw InvalidRequestParamsException("finding and stateId are exclusive")
        if (finding == null && stateId == null) throw InvalidRequestParamsException("finding or stateId is required")
        val chosen = startOf(explored, start)
        val transformer = ZflTraceToMermaidTransformer(explored.flow)
        val mermaid: String
        val trace: List<ZflTraceStep>
        if (finding != null) {
            val found = chosen.findings.firstOrNull { it.check == finding.check && it.line == finding.line && (finding.subject == null || it.subject == finding.subject) }
                ?: throw InvalidRequestParamsException("unknown finding ${finding.check} at line ${finding.line} of start ${chosen.start}")
            mermaid = transformer.finding(found) ?: throw InvalidRequestParamsException("finding ${finding.check} at line ${finding.line} has no trace")
            trace = found.trace
        } else {
            mermaid = transformer.state(chosen, stateId!!) ?: throw InvalidRequestParamsException("unknown state '$stateId' of start ${chosen.start}")
            trace = chosen.traceTo(stateId)
        }
        return Json.encodeToString(JsonElement.serializer(), buildJsonObject {
            put("mermaid", mermaid)
            put("start", chosen.start)
            put("trace", kotlinx.serialization.json.JsonArray(trace.map(::traceJson)))
        })
    }

    /** One trace step as in the result of FX-R7. */
    private fun traceJson(trace: ZflTraceStep): JsonObject = buildJsonObject {
        val step = trace.step
        put("state", trace.state)
        put("kind", step.kind.label)
        if (step.kind.label == "timer") (step.timer ?: step.command)?.let { put("timer", it) } else step.command?.let { put("command", it) }
        step.trigger?.let { put("trigger", it) }
        step.line?.let { put("line", it) }
        putJsonArray("emits") { step.emits.forEach { add(it) } }
        put("diff", JsonObject(step.diff.mapValues { JsonPrimitive(it.value) }))
        if (step.assumed.isNotEmpty()) putJsonArray("assumed") { step.assumed.forEach { add(it) } }
        putJsonArray("flowNodes") { step.flowNodes.forEach { add(it) } }
        putJsonArray("flowEdges") { step.flowEdges.forEach { add(it) } }
    }
}
