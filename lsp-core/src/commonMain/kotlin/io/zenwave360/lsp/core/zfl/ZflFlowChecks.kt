package io.zenwave360.lsp.core.zfl

import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.ZflModel
import io.zenwave360.language.zfl.explore.Semantics
import io.zenwave360.language.zfl.explore.ZflExploration
import io.zenwave360.language.zfl.explore.ZflExplorationChecks
import io.zenwave360.language.zfl.explore.ZflExplorationResult
import io.zenwave360.language.zfl.explore.ZflFlowExplorer
import io.zenwave360.language.zfl.explore.ZflStepKind
import io.zenwave360.language.zfl.explore.ZflTraceStep
import io.zenwave360.language.zfl.lint.ZflZdlLinter
import io.zenwave360.language.zfl.semantic.Severity as DslSeverity
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import io.zenwave360.language.zfl.semantic.ZflSemanticDiagnostic
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import io.zenwave360.language.zfl.walk.zflWalkDiagnostics
import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.Position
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
    private val uri: String,
    text: String,
    private val model: Map<String, Any?>,
    private val zflModel: ZflSemanticModel,
    related: RelatedDocuments,
) {
    private val lines = text.lines()
    private val zdls: Map<String, ZdlModel> = winningZdls(uri, model, related)

    /** The warnings of the linter and the walk, then those of the explorer, which repeat none of the walk's. */
    fun diagnostics(): List<Diagnostic> {
        if (zflModel.flows.isEmpty()) return emptyList()
        // A system whose @zdl cannot be read has its own warning (zfl.zdl-not-found); what its ZDL would have checked is skipped,
        // not reported as missing from the flow.
        val declared = declaredZdlLocations(uri, model).keys
        if (declared.any { it !in zdls }) return emptyList()
        val lint = guarded { ZflZdlLinter().check(zflModel, zdls) } ?: return emptyList()
        val fromWalk = zflWalkDiagnostics(lint.walks).toSet()
        val result = mutableListOf<Diagnostic>()
        lint.diagnostics.forEach { finding ->
            lintDiagnostic(finding, if (finding in fromWalk) "zfl.walk" else "zfl.lint")?.let { result += it }
        }
        val walked = lint.walks.flatMap { it.findings }.mapNotNull { finding -> finding.member?.let { finding.sourceRef?.line to it } }.toSet()
        zflModel.flows.forEach { flow -> result += exploreDiagnostics(flow, walked) }
        return result
    }

    private fun exploreDiagnostics(flow: ZflFlow, walked: Set<Pair<Int?, String>>): List<Diagnostic> {
        val exploration = guarded { ZflFlowExplorer().explore(flow, zdls) } ?: return emptyList()
        val flowLine = flow.sourceRef?.line ?: 1
        val result = mutableListOf<Diagnostic>()
        val seen = mutableSetOf<Triple<String, Int?, String>>()
        (exploration.starts.flatMap { it.findings } + exploration.findings).forEach { finding ->
            // E6 about a ZDL element is anchored on a line of that ZDL, not of this document.
            if (finding.system != null) return@forEach
            // The walk already reports it, on that line, for that member.
            if (finding.subject != null && (finding.line to finding.subject) in walked) return@forEach
            if (!seen.add(Triple(finding.check, finding.line, finding.message))) return@forEach
            val range = lineRange(finding.line ?: flowLine)
            result += Diagnostic(
                uri = uri,
                range = range,
                severity = DiagnosticSeverity.WARNING,
                message = "${finding.message} (${finding.check}, flow ${flow.name})",
                code = "zfl.explore.${finding.check}",
                data = mapOf("language" to "zfl", "check" to finding.check, "flow" to flow.name),
                relatedInformation = finding.trace.map { traceInformation(it, range) },
            )
        }
        if (exploration.result == ZflExplorationResult.INCOMPLETE) {
            val reasons = exploration.starts.flatMap { it.incomplete }
                .map { "${it.kind}: ${it.detail}${it.line?.let { line -> ", line $line" }.orEmpty()}" }.distinct()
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

    /** One step of a trace as `line: command → state change`, at the line of the command. */
    private fun traceInformation(trace: ZflTraceStep, fallback: Range): RelatedInformation {
        val step = trace.step
        val what = if (step.kind == ZflStepKind.TIMER) "timer ${step.timer ?: step.command}" else step.command ?: step.trigger ?: step.kind.label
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
            val line = ref.line - 1
            val lineText = lines.getOrNull(line).orEmpty()
            // The parser counts code points; LSP positions count UTF-16 units.
            val start = codePointsToUtf16(lineText, ref.column - 1)
            Range(Position(line, start), Position(line, tokenEnd(lineText, start)))
        } else {
            // A finding about a system, with no place of its own: at the system's name.
            val system = SYSTEM_WITHOUT_ZDL.find(finding.message)?.groupValues?.get(1) ?: return null
            model.locationTable()["systems.$system.name"]?.toRange() ?: return null
        }
        return Diagnostic(uri = uri, range = range, severity = severity, message = finding.message, code = code, data = mapOf("language" to "zfl"))
    }

    /** The text of a 1-based [line] without its indentation; an empty range at its start when it is blank or beyond the document. */
    private fun lineRange(line: Int): Range {
        val index = (line - 1).coerceAtLeast(0)
        val lineText = lines.getOrNull(index).orEmpty()
        val start = lineText.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        return Range(Position(index, start), Position(index, lineText.trimEnd().length.coerceAtLeast(start)))
    }

    companion object {
        private val SYSTEM_WITHOUT_ZDL = Regex("""^System '([^']+)' has no ZDL""")

        /** The ZDL of each system that lists a location [related] reaches: the first one, its winner (NAV-R9). Systems with none are left out. */
        private fun winningZdls(uri: String, model: Map<String, Any?>, related: RelatedDocuments): Map<String, ZdlModel> {
            val parsed = mutableMapOf<String, ZdlModel?>()
            return declaredZdlLocations(uri, model).mapNotNull { (system, locations) ->
                val winner = locations.firstOrNull { related.get(it) != null } ?: return@mapNotNull null
                val zdl = parsed.getOrPut(winner) { guarded { ZdlParser().parseModel(related.get(winner)!!.text) } } ?: return@mapNotNull null
                system to zdl
            }.toMap()
        }

        /** The semantic model of a parsed ZFL, or null when it cannot be analysed. */
        fun analyze(zfl: ZflModel): ZflSemanticModel? = guarded { ZflSemanticAnalyzer().analyze(zfl) }

        /**
         * The exploration of [flowName] (the only flow when null) as the result of spec:dsl-kotlin/flow-explorer#fx-r7. [semantics]
         * are the switches to change, by name, and [checks] the checks to run: all when null, none when empty.
         * @throws InvalidRequestParamsException for an unknown flow, switch, value or check
         */
        fun explore(
            uri: String,
            model: Map<String, Any?>,
            zflModel: ZflSemanticModel,
            related: RelatedDocuments,
            flowName: String?,
            semantics: Map<String, String>?,
            checks: List<String>?,
        ): ZflExploration {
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
            val names = zflModel.flows.map { it.name }
            val flow = when {
                flowName != null -> zflModel.flows.firstOrNull { it.name == flowName }
                    ?: throw InvalidRequestParamsException("unknown flow '$flowName', the document has ${names.joinToString(", ").ifEmpty { "none" }}")
                names.size == 1 -> zflModel.flows.single()
                names.isEmpty() -> throw InvalidRequestParamsException("the document declares no flow")
                else -> throw InvalidRequestParamsException("flow is required, the document has ${names.joinToString(", ")}")
            }
            return ZflFlowExplorer(configured, enabled = checks?.toSet() ?: ZflExplorationChecks.ALL)
                .explore(flow, winningZdls(uri, model, related))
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
