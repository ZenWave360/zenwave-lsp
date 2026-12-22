package io.zenwave360.lsp.core.zfl

import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcomes
import io.zenwave360.language.zdl.statemachine.ZdlStateMachines
import io.zenwave360.language.zfl.ZflModel
import io.zenwave360.language.zfl.explore.Semantics
import io.zenwave360.language.zfl.explore.ZflExploration
import io.zenwave360.language.zfl.explore.ZflExplorationChecks
import io.zenwave360.language.zfl.explore.ZflExplorationResult
import io.zenwave360.language.zfl.explore.ZflFlowExplorer
import io.zenwave360.language.zfl.explore.ZflStepKind
import io.zenwave360.language.zfl.explore.ZflStory
import io.zenwave360.language.zfl.explore.ZflTraceStep
import io.zenwave360.language.zfl.lint.ZflZdlLinter
import io.zenwave360.language.zfl.semantic.Severity as DslSeverity
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflCommand
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import io.zenwave360.language.zfl.semantic.ZflSemanticDiagnostic
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import io.zenwave360.language.zfl.walk.ZflLifecycleWalker
import io.zenwave360.language.zfl.walk.zflWalkDiagnostics
import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.InlayHint
import io.zenwave360.lsp.core.contracts.Range
import io.zenwave360.lsp.core.contracts.RelatedDocuments
import io.zenwave360.lsp.core.contracts.RelatedInformation
import io.zenwave360.lsp.core.rules.codePointsToUtf16
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import kotlinx.coroutines.CancellationException

/**
 * What the server runs on a ZFL against the winning ZDL of each of its systems: the cross-file linter and the lifecycle walk
 * (spec:dsl-kotlin/state-machines#fv-r1) and the flow explorer (spec:dsl-kotlin/flow-explorer#fx-r9), published as diagnostics.
 * The checks live in dsl-kotlin (spec:dsl-kotlin/state-machines#fv-r6); this only maps their findings to ranges and severities.
 * [explore] is the exploration of one flow for `zenwave/flowExploration` (spec:dsl-kotlin/flow-explorer#fx-r7).
 */
internal class ZflFlowChecks(
    snapshot: DocumentSnapshot,
    private val model: Map<String, Any?>,
    private val zflModel: ZflSemanticModel,
    private val related: RelatedDocuments,
    private val cache: ZflExplorationCache,
) {
    private val uri = snapshot.ref.uri
    private val lines = snapshot.text.lines()
    private val inputs = ZflCheckInputs(snapshot, related)
    private val winners: Map<String, String> = winningZdlUris(uri, model, related)
    private val zdls: Map<String, ZdlModel> = parseWinners(uri, winners, related, cache)

    private fun exploration(flow: ZflFlow): ZflExploration? =
        guarded { cache.getOrPut(ZflExplorationCache.key(inputs, flow.name, null, null)) { ZflFlowExplorer().explore(flow, zdls) } }

    /**
     * The warnings of the linter and the walk, those of the ZDL usage (FV-R1), then those of the explorer, which repeat none of
     * the walk's. What needs the ZDL of a system that cannot be read is skipped for that system: its `zfl.zdl-not-found`
     * is the warning, and the exploration says it is incomplete for it.
     */
    fun diagnostics(): List<Diagnostic> {
        if (zflModel.flows.isEmpty()) return emptyList()
        val declared = declaredZdlLocations(uri, model).keys
        val missing = (zflModel.systems.keys + zflModel.flows.flatMap { flow -> flow.commands.mapNotNull { it.system } }).filter { it !in zdls }
        val result = mutableListOf<Diagnostic>()
        val lint = if (zdls.isEmpty()) null else guarded { cache.lint(inputs) { ZflZdlLinter().check(zflModel, zdls) } }
        val fromWalk = lint?.let { zflWalkDiagnostics(it.walks).toSet() }.orEmpty()
        lint?.diagnostics?.forEach { finding ->
            if (declared.any { finding.message.startsWith("System '$it' has no ZDL") }) return@forEach
            // What a system without a readable ZDL would have declared is not missing from the flow.
            if (missing.isNotEmpty() && finding.message.contains("no ZDL of the flow's systems")) return@forEach
            lintDiagnostic(finding, if (finding in fromWalk) "zfl.walk" else "zfl.lint")?.let { result += it }
        }
        val walked = lint?.walks.orEmpty().flatMap { it.findings }.mapNotNull { finding -> finding.member?.let { finding.sourceRef?.line to it } }.toSet()
        zflModel.flows.forEach { flow -> result += usageDiagnostics(flow, walked) }
        zflModel.flows.forEach { flow -> result += exploreDiagnostics(flow, walked) }
        return result
    }

    private fun warning(ref: SourceRef?, fallbackLine: Int, message: String, code: String) = Diagnostic(
        uri = uri,
        range = ref?.let { refRange(it) } ?: lineRange(fallbackLine),
        severity = DiagnosticSeverity.WARNING,
        message = message,
        code = code,
        data = mapOf("language" to "zfl"),
    )

    /**
     * FV-R1: what a flow uses that the winning ZDL of its system lacks: a service, a command, an event; a command whose method has
     * no `@transition` while it runs on a view member with a lifecycle; an event the flow says a command emits that its method
     * does not declare in `withEvents`. Navigation gives no diagnostic for these, so this is their only owner. The linter owns the
     * events of a flow with a view (it checks them against every ZDL), so a missing event is reported here only without one.
     */
    private fun usageDiagnostics(flow: ZflFlow, walked: Set<Pair<Int?, String>>): List<Diagnostic> {
        val flowLine = flow.sourceRef?.line ?: 1
        val result = mutableListOf<Diagnostic>()
        flow.commands.forEach { command ->
            val system = command.system ?: return@forEach
            val zdl = zdls[system] ?: return@forEach
            val ref = command.occurrences.firstOrNull()?.sourceRef ?: command.sourceRef
            val services = (zdl["services"] as? Map<*, *>).orEmpty()
            val aggregates = zdl.getAggregates()
            val serviceName = command.service
            if (serviceName != null && serviceName !in services && serviceName !in aggregates) {
                result += warning(ref, flowLine, "Service '$serviceName' is not in the ZDL of system $system.", "zfl.zdl.service-missing")
                return@forEach
            }
            val owners = if (serviceName != null) listOfNotNull(services[serviceName] as? Map<*, *>) else services.values.mapNotNull { it as? Map<*, *> }
            var method: Map<*, *>? = null
            var entity: String? = null
            for (owner in owners) {
                val found = (owner["methods"] as? Map<*, *>)?.get(command.name) as? Map<*, *> ?: continue
                method = found
                entity = ZdlStateMachines.targetEntity(zdl, (owner["aggregates"] as? List<*>).orEmpty().map { it.toString() }, found)
                break
            }
            if (method == null) {
                // an aggregate block's command is a method too
                for ((_, aggregate) in aggregates) {
                    val aggregateMap = aggregate as? Map<*, *> ?: continue
                    val found = (aggregateMap["commands"] as? Map<*, *>)?.get(command.name) as? Map<*, *> ?: continue
                    method = found
                    entity = aggregateMap["aggregateRoot"] as? String
                    break
                }
            }
            if (method == null) {
                val where = if (serviceName != null) "service $serviceName" else "a service"
                result += warning(ref, flowLine, "Command '${command.name}' is not a method of $where in the ZDL of system $system.", "zfl.zdl.command-missing")
                return@forEach
            }
            if (entity != null && flow.view?.member(entity) != null && (ref.line to entity) !in walked) {
                val machine = ZdlStateMachines.of(zdl).firstOrNull { it.entity == entity }
                if (machine != null && machine.transitions.none { it.method == command.name }) {
                    result += warning(
                        ref, flowLine,
                        "Command '${command.name}' runs on $entity, which has a lifecycle, but its method has no @transition.", "zfl.zdl.no-transition",
                    )
                }
            }
            val declaredEvents = (method["withEvents"] as? List<*>).orEmpty().flatMap { if (it is List<*>) it else listOf(it) }.map { it.toString() }.toSet()
            val knownEvents = zdl.getEvents()
            command.emits.distinctBy { it.eventName }.forEach { emission ->
                val at = emission.sourceRef ?: ref
                when {
                    emission.eventName !in knownEvents ->
                        if (flow.view == null) result += warning(at, flowLine, "Event '${emission.eventName}' is not in the ZDL of system $system.", "zfl.zdl.event-missing")
                    emission.eventName !in declaredEvents ->
                        result += warning(
                            at, flowLine,
                            "Event '${emission.eventName}' is emitted by '${command.name}', but its method does not declare it in withEvents.", "zfl.zdl.event-not-declared",
                        )
                }
            }
        }
        return result
    }

    private fun exploreDiagnostics(flow: ZflFlow, walked: Set<Pair<Int?, String>>): List<Diagnostic> {
        val exploration = exploration(flow) ?: return emptyList()
        val flowLine = flow.sourceRef?.line ?: 1
        val result = mutableListOf<Diagnostic>()
        val seen = mutableSetOf<Triple<String, Int?, String>>()
        (exploration.starts.flatMap { it.findings } + exploration.findings).forEach { finding ->
            // The subject is in the text too: a client may keep only the message of a diagnostic (a code action context drops `data`).
            // The diagnostic says what happens (FX-R19); how it gets there and what was expected are related information.
            val message = "${finding.story?.what ?: finding.message} (${finding.check}, flow ${flow.name}${finding.subject?.let { ", subject $it" }.orEmpty()})"
            val data = buildMap {
                put("language", "zfl"); put("check", finding.check); put("flow", flow.name)
                finding.subject?.let { put("subject", it) }
            }
            if (finding.system != null) {
                // About a ZDL element (E6): at the system's name here, with the element in the ZDL as related information.
                if (!seen.add(Triple(finding.check, finding.line, finding.message))) return@forEach
                val zdlUri = winners[finding.system]
                val zdlLines = zdlUri?.let { related.get(it)?.text?.lines() }.orEmpty()
                val at = model.locationTable()["systems.${finding.system}.name"]?.toRange() ?: lineRange(flowLine)
                val zdlLine = finding.line
                result += Diagnostic(
                    uri = uri, range = at, severity = DiagnosticSeverity.WARNING, message = message, code = "zfl.explore.${finding.check}", data = data,
                    relatedInformation = listOfNotNull(
                        if (zdlUri == null || zdlLine == null) null else RelatedInformation(zdlUri, wholeLine(zdlLines, zdlLine), finding.message),
                    ) + storyInformation(finding.story, at),
                )
                return@forEach
            }
            // The walk already reports it, on that line, for that member.
            if (finding.subject != null && (finding.line to finding.subject) in walked) return@forEach
            if (!seen.add(Triple(finding.check, finding.line, finding.message))) return@forEach
            val range = lineRange(finding.line ?: flowLine)
            result += Diagnostic(
                uri = uri,
                range = range,
                severity = DiagnosticSeverity.WARNING,
                message = message,
                code = "zfl.explore.${finding.check}",
                data = data,
                relatedInformation = storyInformation(finding.story, range) + finding.trace.map { traceInformation(it, range) },
            )
        }
        val withoutZdl = (flow.commands.mapNotNull { it.system } + flow.calls().mapNotNull { it.target?.system }).distinct().filter { it !in zdls }
        if (exploration.result == ZflExplorationResult.INCOMPLETE || withoutZdl.isNotEmpty()) {
            val reasons = withoutZdl.map { "system $it has no readable ZDL, so its aggregates are not tracked" } +
                exploration.starts.flatMap { it.incomplete }.map { "${it.kind}: ${it.detail}${it.line?.let { line -> ", line $line" }.orEmpty()}" }.distinct()
            result += Diagnostic(
                uri = uri,
                range = lineRange(flowLine),
                severity = DiagnosticSeverity.INFO,
                message = "Flow ${flow.name} was not fully explored: ${reasons.joinToString("; ")}",
                code = "zfl.explore.incomplete",
                data = mapOf("language" to "zfl", "flow" to flow.name),
            )
        }
        return result
    }

    /** The `how` and the `expected` of a story (FX-R19), as related information on the diagnostic's own range. */
    private fun storyInformation(story: ZflStory?, range: Range): List<RelatedInformation> =
        if (story == null) emptyList() else listOf(
            RelatedInformation(uri, range, "how: ${story.how}"),
            RelatedInformation(uri, range, "expected: ${story.expected}"),
        )

    /** The whole of a 1-based [line] of a document, as the text [lines] have it. */
    private fun wholeLine(lines: List<String>, line: Int): Range {
        val index = (line - 1).coerceAtLeast(0)
        val text = lines.getOrNull(index).orEmpty()
        val start = text.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        return Range(Position(index, start), Position(index, text.trimEnd().length.coerceAtLeast(start)))
    }

    /** The range of a source reference of this document: the name or string that starts there. */
    private fun refRange(ref: SourceRef): Range {
        val line = ref.line - 1
        val lineText = lines.getOrNull(line).orEmpty()
        // The parser counts code points; LSP positions count UTF-16 units.
        val start = codePointsToUtf16(lineText, ref.column - 1)
        return Range(Position(line, start), Position(line, tokenEnd(lineText, start)))
    }

    private fun traceInformation(trace: ZflTraceStep, fallback: Range): RelatedInformation {
        val step = trace.step
        val what = when (step.kind) {
            ZflStepKind.TIMER -> "timer ${step.timer ?: step.command}"
            ZflStepKind.CONTINUATION -> "continuation of ${step.command ?: step.trigger ?: "-"}"
            else -> step.command ?: step.trigger ?: step.kind.label
        }
        val change = step.diff.entries.joinToString(", ") { "${it.key} ${it.value}" }.ifEmpty { "no state change" }
        return RelatedInformation(
            uri = uri,
            range = step.line?.let { lineRange(it) } ?: fallback,
            message = "${step.line ?: "-"}: $what → $change",
        )
    }

    private fun lintDiagnostic(finding: ZflSemanticDiagnostic, code: String): Diagnostic? {
        val severity = if (finding.severity == DslSeverity.INFO) DiagnosticSeverity.INFO else DiagnosticSeverity.WARNING
        val ref = finding.sourceRef
        val range = if (ref != null) {
            refRange(ref)
        } else {
            // A finding about a system, with no place of its own: at the system's name.
            val system = SYSTEM_WITHOUT_ZDL.find(finding.message)?.groupValues?.get(1) ?: return null
            model.locationTable()["systems.$system.name"]?.toRange() ?: return null
        }
        return Diagnostic(uri = uri, range = range, severity = severity, message = finding.message, code = code, data = mapOf("language" to "zfl"))
    }

    /** The text of a 1-based [line] without its indentation; an empty range at its start when it is blank or beyond the document. */
    private fun lineRange(line: Int): Range = wholeLine(lines, line)

    companion object {
        private val SYSTEM_WITHOUT_ZDL = Regex("""^System '([^']+)' has no ZDL""")

        /** The winning ZDL of each system (NAV-R9): the first location [related] reaches. Systems with none are left out. */
        private fun winningZdlUris(uri: String, model: Map<String, Any?>, related: RelatedDocuments): Map<String, String> =
            declaredZdlLocations(uri, model).mapNotNull { (system, locations) -> locations.firstOrNull { related.get(it) != null }?.let { system to it } }.toMap()

        private fun parseWinners(uri: String, winners: Map<String, String>, related: RelatedDocuments, cache: ZflExplorationCache): Map<String, ZdlModel> {
            val parsed = mutableMapOf<String, ZdlModel?>()
            return winners.mapNotNull { (system, winner) ->
                val zdl = parsed.getOrPut(winner) { guarded { cache.zdl(uri, related.get(winner)!!.text) } } ?: return@mapNotNull null
                system to zdl
            }.toMap()
        }

        private fun winningZdls(uri: String, model: Map<String, Any?>, related: RelatedDocuments, cache: ZflExplorationCache): Map<String, ZdlModel> =
            parseWinners(uri, winningZdlUris(uri, model, related), related, cache)

        /**
         * `may fail: A, B` at the end of each `call … returns` line (ZFL-X6): the errors of the union the called ZDL method declares.
         * No hint for an async call, whose `returns` is ignored, nor for one whose method is not found or declares none.
         */
        fun callFailureHints(uri: String, model: Map<String, Any?>, zflModel: ZflSemanticModel, related: RelatedDocuments, text: String, cache: ZflExplorationCache): List<InlayHint> {
            val zdls = winningZdls(uri, model, related, cache)
            val lines = text.split('\n')
            // a policy's occurrences repeat its calls, and a line may have several: one hint per line
            val callsByLine = zflModel.flows.flatMap { flow -> flow.calls().map { flow to it } }
                .filter { (_, call) -> call.returns != null && !call.async }
                .groupBy { (_, call) -> call.line }
            return callsByLine.mapNotNull { (line, calls) ->
                val failing = calls.map { (flow, call) -> call.action to declaredErrors(zdls, flow, call) }.filter { it.second.isNotEmpty() }
                if (line == null || failing.isEmpty()) return@mapNotNull null
                val index = line - 1
                val end = lines.getOrNull(index)?.trimEnd('\r', ' ', '\t')?.length ?: return@mapNotNull null
                InlayHint(
                    Position(index, end),
                    "may fail: ${failing.flatMap { it.second }.distinct().joinToString(", ")}",
                    "Declared by the ZDL method ${failing.map { it.first }.distinct().joinToString(", ")}",
                )
            }
        }

        /**
         * The errors the ZDL method of [call] declares, those of its `@failure` outcomes included, as the cross-file linter lists them:
         * the method of a qualified call (ZFL-X8), or that of the system and service its command declares. Without a system it is
         * looked for in every ZDL, and has to be the only one with that name.
         */
        private fun declaredErrors(zdls: Map<String, ZdlModel>, flow: ZflFlow, call: ZflCallStep): List<String> {
            val qualified = call.target
            val command = if (qualified == null) flow.commands.firstOrNull { it.name == call.action } else null
            if (qualified == null && command == null) return emptyList()
            val system = qualified?.system ?: command?.system
            val service = qualified?.service ?: command?.service
            val name = qualified?.command ?: call.action
            // systems with the same ZDL share its model
            val methods = (if (system != null) listOfNotNull(zdls[system]) else zdls.values.fold(emptyList<ZdlModel>()) { seen, zdl -> if (seen.any { it === zdl }) seen else seen + zdl }).flatMap { zdl ->
                (zdl["services"] as? Map<*, *>).orEmpty().filterKeys { service == null || it == service }.values
                    .mapNotNull { ((it as? Map<*, *>)?.get("methods") as? Map<*, *>)?.get(name) as? Map<*, *> }
            }
            val method = (if (system != null) methods.firstOrNull() else methods.singleOrNull()) ?: return emptyList()
            val errors = (method["errors"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get("name") as? String }
            return (errors + ZdlCommandOutcomes.outcomesOf(method, "").filter { !it.success }.mapNotNull { it.error }).distinct()
        }

        /** The semantic model of a parsed ZFL, or null when it cannot be analysed. */
        fun analyze(zfl: ZflModel): ZflSemanticModel? = guarded { ZflSemanticAnalyzer().analyze(zfl) }

        /**
         * The exploration of [flowName] (the only flow when null) as the result of spec:dsl-kotlin/flow-explorer#fx-r7. [semantics]
         * are the switches to change, by name, and [checks] the checks to run: all when null, none when empty.
         * @throws InvalidRequestParamsException for an unknown flow, switch, value or check
         */
        fun explore(
            snapshot: DocumentSnapshot,
            model: Map<String, Any?>,
            zflModel: ZflSemanticModel,
            related: RelatedDocuments,
            flowName: String?,
            semantics: Map<String, String>?,
            checks: List<String>?,
            cache: ZflExplorationCache,
        ): ZflExplored {
            val configured = try {
                Semantics.of(semantics.orEmpty())
            } catch (e: IllegalArgumentException) {
                throw InvalidRequestParamsException("semantics: ${e.message}")
            }
            checks?.forEach {
                if (it !in ZflExplorationChecks.ALL) {
                    throw InvalidRequestParamsException("unknown check '$it', the checks are ${ZflExplorationChecks.ALL.sorted().joinToString(", ")}")
                }
            }
            val flow = selectFlow(zflModel, flowName)
            // the switches that differ from their defaults: one asked for at its default is the same exploration
            val key = ZflExplorationCache.key(ZflCheckInputs(snapshot, related), flow.name, configured.differences(), checks)
            return ZflExplored(flow, cache.getOrPut(key) {
                ZflFlowExplorer(configured, enabled = checks?.toSet() ?: ZflExplorationChecks.ALL).explore(flow, winningZdls(snapshot.ref.uri, model, related, cache))
            })
        }

        /**
         * The walk the diagnostics report, from the same lint, of [flowName] (the first flow when null, the one the EventFlow views show) over the winning ZDLs (spec:dsl-kotlin/state-machines#fv-r4, #fv-r5), with no
         * walk when the flow has no view.
         * @throws InvalidRequestParamsException for an unknown flow
         */
        fun walk(
            snapshot: DocumentSnapshot,
            model: Map<String, Any?>,
            zflModel: ZflSemanticModel,
            related: RelatedDocuments,
            flowName: String?,
            cache: ZflExplorationCache,
        ): ZflWalked {
            val flow = if (flowName == null) {
                // The flow the EventFlow views show, so that the variant ids match (EF-R25)
                zflModel.flows.firstOrNull() ?: throw InvalidRequestParamsException("the document declares no flow")
            } else selectFlow(zflModel, flowName)
            val zdls = winningZdls(snapshot.ref.uri, model, related, cache)
            val lint = guarded { cache.lint(ZflCheckInputs(snapshot, related)) { ZflZdlLinter().check(zflModel, zdls) } }
            return ZflWalked(flow, if (lint != null) lint.walks.firstOrNull { it.flow == flow.name } else ZflLifecycleWalker().walk(flow, zdls))
        }

        private fun selectFlow(zflModel: ZflSemanticModel, flowName: String?): ZflFlow {
            val names = zflModel.flows.map { it.name }
            return when {
                flowName != null -> zflModel.flows.firstOrNull { it.name == flowName }
                    ?: throw InvalidRequestParamsException("unknown flow '$flowName', the document has ${names.joinToString(", ").ifEmpty { "none" }}")
                names.size == 1 -> zflModel.flows.single()
                names.isEmpty() -> throw InvalidRequestParamsException("the document declares no flow")
                else -> throw InvalidRequestParamsException("flow is required, the document has ${names.joinToString(", ")}")
            }
        }

        private inline fun <T> guarded(block: () -> T): T? =
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A check that fails must not take the other diagnostics of the document with it.
                null
            }
    }
}

/** Every call of the flow, those that handle the answer of another included. */
internal fun ZflFlow.calls(): List<ZflCallStep> = commands.flatMap { it.calls() }

internal fun ZflCommand.calls(): List<ZflCallStep> {
    fun scan(call: ZflCallStep): List<ZflCallStep> = listOf(call) + call.handlers.flatMap { handler -> handler.chainedCall?.let(::scan).orEmpty() }
    return occurrences.flatMap { it.steps }.ifEmpty { steps }.filterIsInstance<ZflCallStep>().flatMap(::scan)
}
