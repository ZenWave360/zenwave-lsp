package io.zenwave360.lsp.core.zfl

import io.zenwave360.language.eventflow.view.ZflTraceToMermaidTransformer
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.ZflExploration
import io.zenwave360.language.zfl.explore.ZflExplorationChecks
import io.zenwave360.language.zfl.explore.ZflExplorationFinding
import io.zenwave360.language.zfl.explore.ZflStartExploration
import io.zenwave360.language.zfl.explore.ZflStepKind
import io.zenwave360.language.zfl.explore.ZflTraceStep
import io.zenwave360.language.zfl.lint.ZflZdlLintResult
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.walk.ZflFlowWalk
import io.zenwave360.language.zfl.walk.ZflWalkFinding
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.RelatedDocuments
import io.zenwave360.lsp.core.platform.FileUris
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

/** What the checks of a document read: its version and text (a reopened document may differ at the same version) and the ZDLs it links. */
internal data class ZflCheckInputs(val uri: String, val version: Int, val text: String, val related: Map<String, String>) {
    constructor(snapshot: DocumentSnapshot, related: RelatedDocuments) :
        this(snapshot.ref.uri, snapshot.ref.version, snapshot.text, related.uris.associateWith { related.get(it)!!.text })
}

/**
 * What was worked out for the documents last checked, shared by the diagnostics and every request with the same inputs, also while
 * it is being worked out. What a document gave is dropped when it, a ZDL it links or what its links reach changes. The exact
 * texts are compared, not a hash of them, so two contents never share an entry.
 */
internal class ZflExplorationCache(private val capacity: Int = 16) {
    private val lock = PlatformReadWriteLock()
    private val explorations = linkedMapOf<Key, Lazy<ZflExploration>>()
    private val lints = linkedMapOf<ZflCheckInputs, Lazy<ZflZdlLintResult>>()
    private val zdls = linkedMapOf<String, Lazy<ZdlModel>>()

    /** The documents that link each of [zdls]. */
    private val zdlUsers = mutableMapOf<String, MutableSet<String>>()

    internal data class Key(val inputs: ZflCheckInputs, val flow: String, val semantics: Map<String, String>, val checks: Set<String>?)

    fun getOrPut(key: Key, compute: () -> ZflExploration): ZflExploration =
        explorations.kept(key, capacity, { it.inputs.uri == key.inputs.uri && it.inputs != key.inputs }, compute)

    /** The cross-file lint of a document, with the walks of its flows. */
    fun lint(inputs: ZflCheckInputs, compute: () -> ZflZdlLintResult): ZflZdlLintResult =
        lints.kept(inputs, capacity, { it.uri == inputs.uri && it != inputs }, compute)

    /** How many explorations, lints and ZDL models it holds. */
    fun size(): Int = lock.read { explorations.size + lints.size + zdls.size }

    /** The model of a ZDL that the document [uri] links. It is shared, so it must not be changed. */
    fun zdl(uri: String, text: String): ZdlModel =
        zdls.kept(text, ZDL_CAPACITY, { false }) { ZdlParser().parseModel(text) }.also {
            lock.write {
                zdlUsers.getOrPut(text) { mutableSetOf() } += FileUris.key(uri)
                zdlUsers.keys.retainAll(zdls.keys)
            }
        }

    /** Drops what was worked out for the document [uri] and no other one uses. */
    fun closed(uri: String) {
        val closed = FileUris.key(uri)
        lock.write {
            explorations.keys.removeAll { FileUris.key(it.inputs.uri) == closed }
            lints.keys.removeAll { FileUris.key(it.uri) == closed }
            zdlUsers.values.forEach { it.remove(closed) }
            zdlUsers.values.removeAll { it.isEmpty() }
            zdls.keys.retainAll(zdlUsers.keys)
        }
    }

    /** Computed outside the lock; a second caller waits for the first one's result. One that failed is tried again. */
    private fun <K, V> LinkedHashMap<K, Lazy<V>>.kept(key: K, capacity: Int, stale: (K) -> Boolean, compute: () -> V): V =
        lock.write {
            keys.filter(stale).forEach { remove(it) }
            val entry = remove(key) ?: lazy(compute)
            put(key, entry)
            while (size > capacity) remove(keys.first())
            entry
        }.value

    companion object {
        private const val ZDL_CAPACITY = 32

        /** No [semantics] is the defaults, and no [checks] is all of them. */
        fun key(inputs: ZflCheckInputs, flow: String, semantics: Map<String, String>?, checks: Collection<String>?): Key =
            Key(inputs, flow, semantics.orEmpty(), checks?.toSet()?.takeIf { it != ZflExplorationChecks.ALL })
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
            put("trace", kotlinx.serialization.json.JsonArray(trace.map { it.toJsonObject() }))
        })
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
