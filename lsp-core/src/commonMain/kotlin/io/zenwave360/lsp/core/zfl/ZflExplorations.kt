package io.zenwave360.lsp.core.zfl

import io.zenwave360.language.eventflow.view.ZflTraceToMermaidTransformer
import io.zenwave360.language.zfl.explore.ZflExploration
import io.zenwave360.language.zfl.explore.ZflExplorationFinding
import io.zenwave360.language.zfl.explore.ZflStartExploration
import io.zenwave360.language.zfl.explore.ZflStepKind
import io.zenwave360.language.zfl.explore.ZflTraceStep
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.walk.ZflFlowWalk
import io.zenwave360.language.zfl.walk.ZflWalkFinding
import io.zenwave360.lsp.core.contracts.RelatedDocuments
import io.zenwave360.lsp.core.platform.PlatformReadWriteLock
import io.zenwave360.lsp.core.visualization.FlowFindingRef
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A flow and its walk over the lifecycles of its view; the walk is null when the flow has no view. */
internal class ZflWalked(val flow: ZflFlow, val walk: ZflFlowWalk?)

/** A flow and what the explorer found for it. */
internal class ZflExplored(val flow: ZflFlow, val exploration: ZflExploration)

/**
 * The explorations of the documents last checked, kept so that a request, or the next diagnostics, with the same inputs does not
 * explore again. The key is the document, its version and text (a reopened document may differ at the same version), the ZDLs it was read against, the flow, the semantics and the checks.
 */
internal class ZflExplorationCache(private val capacity: Int = 16) {
    private val lock = PlatformReadWriteLock()
    private val entries = linkedMapOf<String, ZflExploration>()
    private val walks = linkedMapOf<String, ZflFlowWalk?>()

    fun getOrPut(key: String, compute: () -> ZflExploration): ZflExploration {
        lock.write { entries.remove(key)?.also { entries[key] = it } }?.let { return it }
        val computed = compute()
        lock.write {
            entries[key] = computed
            while (entries.size > capacity) entries.remove(entries.keys.first())
        }
        return computed
    }

    /** The walk of a flow, kept as the explorations are (null: the flow has no view). Same key as [getOrPut]. */
    fun getOrPutWalk(key: String, compute: () -> ZflFlowWalk?): ZflFlowWalk? {
        lock.write { if (walks.containsKey(key)) Holder(walks.remove(key).also { walks[key] = it }) else null }?.let { return it.value }
        val computed = compute()
        lock.write {
            walks[key] = computed
            while (walks.size > capacity) walks.remove(walks.keys.first())
        }
        return computed
    }

    private class Holder(val value: ZflFlowWalk?)

    companion object {
        /** The exact texts are in the key, not a hash of them, so two contents never share an entry; the maps are small. */
        fun key(uri: String, version: Int, text: String, related: RelatedDocuments, flow: String, semantics: Map<String, String>?, checks: List<String>?): String =
            listOf(
                uri, version.toString(), text, flow,
                semantics.orEmpty().entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" },
                checks?.sorted()?.joinToString(",") ?: "*",
                related.uris.sorted().joinToString("\u0000") { "$it#${related.get(it)?.text}" },
            ).joinToString("\u0000")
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
        if (step.kind == ZflStepKind.TIMER) (step.timer ?: step.command)?.let { put("timer", it) } else step.command?.let { put("command", it) }
        step.trigger?.let { put("trigger", it) }
        step.line?.let { put("line", it) }
        putJsonArray("emits") { step.emits.forEach { add(it) } }
        put("diff", JsonObject(step.diff.mapValues { JsonPrimitive(it.value) }))
        if (step.assumed.isNotEmpty()) putJsonArray("assumed") { step.assumed.forEach { add(it) } }
        if (step.outcomes.isNotEmpty()) putJsonArray("outcomes") { step.outcomes.forEach { add(it) } }
        step.noop?.let { noop ->
            put("noop", buildJsonObject {
                noop.reason?.let { put("reason", it) }
                noop.condition?.let { put("condition", it) }
                noop.line?.let { put("line", it) }
            })
        }
        if (step.reads.isNotEmpty()) put("reads", JsonObject(step.reads.mapValues { JsonPrimitive(it.value) }))
        step.join?.let { put("join", it) }
        putJsonArray("flowNodes") { step.flowNodes.forEach { add(it) } }
        putJsonArray("flowEdges") { step.flowEdges.forEach { add(it) } }
    }
}

/**
 * `zenwave/flowWalk`: the walk of a flow as JSON (spec:dsl-kotlin/state-machines#fv-r8, #fv-r9). `variantId` is that of the EventFlow
 * variant tree (EF-R25), `line` is 1-based. A flow without a view has no variants and no end lines.
 */
internal object ZflWalkViews {

    fun toJson(walked: ZflWalked): String = Json.encodeToString(JsonObject.serializer(), build(walked))

    fun build(walked: ZflWalked): JsonObject {
        val walk = walked.walk
        return buildJsonObject {
            put("flow", walked.flow.name)
            putJsonArray("variants") {
                walk?.variants.orEmpty().forEach { variant ->
                    add(buildJsonObject {
                        put("variantId", variant.variantId)
                        put("title", variant.title)
                        put("failing", variant.failing)
                        putJsonArray("findings") { variant.findings.forEach { add(finding(it)) } }
                        put("boundReached", variant.boundReached)
                    })
                }
            }
            putJsonArray("endLines") {
                walk?.endLines.orEmpty().forEach { line ->
                    add(buildJsonObject {
                        put("line", line.sourceRef.line)
                        put("outcome", line.outcome)
                        putJsonArray("members") {
                            line.members.forEach { member ->
                                add(buildJsonObject {
                                    put("member", member.member)
                                    putJsonArray("expected") { member.expected.forEach { add(it) } }
                                    putJsonArray("atRest") { member.reached.forEach { add(it) } }
                                    // derived: the walk gives the variants that end in an unexpected state, not a flag
                                    put("reachesExpected", member.failingVariants.isEmpty())
                                    putJsonArray("failingVariants") { member.failingVariants.forEach { add(it) } }
                                })
                            }
                        }
                    })
                }
            }
        }
    }

    private fun finding(finding: ZflWalkFinding): JsonObject = buildJsonObject {
        put("check", finding.check.name.lowercase().replace('_', '-'))
        put("severity", finding.severity.name.lowercase())
        put("message", finding.message)
        finding.sourceRef?.line?.let { put("line", it) }
        finding.member?.let { put("member", it) }
        finding.command?.let { put("command", it) }
        putJsonArray("states") { finding.states.forEach { add(it) } }
    }
}
