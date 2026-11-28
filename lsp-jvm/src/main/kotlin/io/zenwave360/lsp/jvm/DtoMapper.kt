package io.zenwave360.lsp.jvm

import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.HierarchyNode
import io.zenwave360.lsp.core.contracts.NavigationTarget
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.Range
import com.google.gson.JsonElement
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DiagnosticSeverity as LspDiagnosticSeverity
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.Position as LspPosition
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range as LspRange
import io.zenwave360.lsp.core.platform.WorkspaceStatus

internal object DtoMapper {
    fun toPosition(position: LspPosition): Position =
        Position(
            line = position.line,
            character = position.character
        )

    fun toLspRange(range: Range?): LspRange? =
        range?.let {
            LspRange(
                LspPosition(it.start.line, it.start.character),
                LspPosition(it.end.line, it.end.character)
            )
        }

    fun fromLspRange(range: LspRange): Range =
        Range(toPosition(range.start), toPosition(range.end))

    fun toCompletionItem(item: io.zenwave360.lsp.core.contracts.CompletionItem): CompletionItem =
        CompletionItem(item.label).apply {
            kind = CompletionItemKind.EnumMember
            detail = item.detail
            insertText = item.insertText
            item.textEdit?.let { edit -> textEdit = Either.forLeft(TextEdit(requireNotNull(toLspRange(edit.range)), edit.newText)) }
            item.documentation?.let { setDocumentation(MarkupContent(MarkupKind.MARKDOWN, it)) }
        }

    /** Whether a code action of [kind] is wanted when the client asks for [only]: no filter, the kind itself or one of its parents. */
    fun kindRequested(kind: String, only: List<String>?): Boolean =
        only.isNullOrEmpty() || only.any { it.isEmpty() || kind == it || kind.startsWith("$it.") }

    fun toCodeAction(action: io.zenwave360.lsp.core.contracts.CodeAction): CodeAction =
        CodeAction(action.title).apply {
            kind = action.kind
            isPreferred = action.isPreferred
            diagnostics = action.diagnostics.map { toLspDiagnostic(it) }
            edit = WorkspaceEdit(
                action.edits.groupBy { it.uri }.mapValues { (_, edits) ->
                    edits.map { TextEdit(requireNotNull(toLspRange(it.range)), it.newText) }
                }
            )
        }

    fun toHoverContent(markdown: String): MarkupContent =
        MarkupContent(MarkupKind.MARKDOWN, markdown)

    fun toFullDocumentEdit(text: String, replacement: String): TextEdit =
        TextEdit(fullDocumentRange(text), replacement)

    /** A target with no range opens its document at the start. */
    fun toLocation(target: NavigationTarget): Location =
        Location(target.uri, toLspRange(target.range) ?: LspRange(LspPosition(0, 0), LspPosition(0, 0)))

    fun toDocumentSymbol(node: HierarchyNode): DocumentSymbol =
        DocumentSymbol(
            node.label,
            toSymbolKind(node.kind),
            requireNotNull(toLspRange(node.source.range)),
            requireNotNull(toLspRange(node.source.range)),
            null,
            node.children.map(::toDocumentSymbol)
        )

    fun toPublishDiagnostics(uri: String, diagnostics: List<io.zenwave360.lsp.core.contracts.Diagnostic>): PublishDiagnosticsParams =
        PublishDiagnosticsParams(uri, diagnostics.map(::toLspDiagnostic))

    fun toLspDiagnostic(diagnostic: io.zenwave360.lsp.core.contracts.Diagnostic): Diagnostic =
        Diagnostic(
            requireNotNull(toLspRange(diagnostic.range)),
            diagnostic.message
        ).apply {
            severity = diagnostic.severity.toLspSeverity()
            source = diagnostic.source
            setCode(diagnostic.code)
            data = diagnostic.data
            if (diagnostic.relatedInformation.isNotEmpty()) {
                relatedInformation = diagnostic.relatedInformation.map {
                    org.eclipse.lsp4j.DiagnosticRelatedInformation(org.eclipse.lsp4j.Location(it.uri, requireNotNull(toLspRange(it.range))), it.message)
                }
            }
        }

    private fun DiagnosticSeverity.toLspSeverity(): LspDiagnosticSeverity =
        when (this) {
            DiagnosticSeverity.ERROR -> LspDiagnosticSeverity.Error
            DiagnosticSeverity.WARNING -> LspDiagnosticSeverity.Warning
            DiagnosticSeverity.INFO -> LspDiagnosticSeverity.Information
            DiagnosticSeverity.HINT -> LspDiagnosticSeverity.Hint
        }

    private fun toSymbolKind(kind: String): SymbolKind =
        when (kind) {
            "entity", "enum", "input", "output" -> SymbolKind.Class
            "service" -> SymbolKind.Interface
            "method", "command" -> SymbolKind.Method
            "event" -> SymbolKind.Event
            "rule" -> SymbolKind.Constant
            "field" -> SymbolKind.Field
            "flow" -> SymbolKind.Function
            "domain", "subdomain" -> SymbolKind.Package
            "manifest" -> SymbolKind.File
            "artifacts", "docs", "consumers" -> SymbolKind.Namespace
            "zdl", "zfl", "asyncapi", "asyncapi-client", "openapi" -> SymbolKind.File
            "consumer" -> SymbolKind.Variable
            else -> SymbolKind.Object
        }

    private fun fullDocumentRange(text: String): LspRange {
        val lines = text.split('\n')
        val lastLineIndex = (lines.size - 1).coerceAtLeast(0)
        val lastCharacter = lines.lastOrNull()?.length ?: 0
        return LspRange(
            LspPosition(0, 0),
            LspPosition(lastLineIndex, lastCharacter)
        )
    }
}

data class HierarchyRequest(
    val uri: String
)

data class SemanticReferenceRequest(
    val uri: String,
    val semanticId: String
)

/** Params of `zenwave/organizeZflServices`. `mode` is `full` (default) or `additive`. */
data class OrganizeZflServicesRequest(
    val uri: String,
    val mode: com.google.gson.JsonElement? = null,
)

data class ConceptAtRequest(
    val uri: String,
    val semanticPath: String? = null,
    val position: LspPosition? = null,
)

data class WorkspaceStatusDto(
    val state: String,
    val manifestUri: String?,
    val message: String?,
)

internal fun WorkspaceStatus.toDto(): WorkspaceStatusDto =
    WorkspaceStatusDto(
        state = state.name.lowercase(),
        manifestUri = manifestUri,
        message = message,
    )

/** Params of `zenwave/eventFlowViews`. Nullable: Gson leaves absent properties null, reported as InvalidParams. */
data class TextDocumentRequest(
    val textDocument: org.eclipse.lsp4j.TextDocumentIdentifier?,
    val variant: com.google.gson.JsonElement? = null,
    val positions: com.google.gson.JsonElement? = null,
    val lanes: com.google.gson.JsonElement? = null,
)

/** Params of `zenwave/flowExploration`. Nullable: Gson leaves absent properties null. */
data class FlowExplorationRequest(
    val textDocument: org.eclipse.lsp4j.TextDocumentIdentifier?,
    val flow: com.google.gson.JsonElement? = null,
    val semantics: com.google.gson.JsonElement? = null,
    val checks: com.google.gson.JsonElement? = null,
)

/** Params of `zenwave/flowStateGraph`. Nullable: Gson leaves absent properties null. */
data class FlowStateGraphRequest(
    val textDocument: org.eclipse.lsp4j.TextDocumentIdentifier?,
    val flow: com.google.gson.JsonElement? = null,
    val start: com.google.gson.JsonElement? = null,
    val semantics: com.google.gson.JsonElement? = null,
    val checks: com.google.gson.JsonElement? = null,
)

/** Params of `zenwave/flowTrace`: a `finding` or a `stateId`. */
data class FlowTraceRequest(
    val textDocument: org.eclipse.lsp4j.TextDocumentIdentifier?,
    val flow: com.google.gson.JsonElement? = null,
    val start: com.google.gson.JsonElement? = null,
    val finding: com.google.gson.JsonElement? = null,
    val stateId: com.google.gson.JsonElement? = null,
    val semantics: com.google.gson.JsonElement? = null,
    val checks: com.google.gson.JsonElement? = null,
)

/** Params of `zenwave/flowWalk`. Nullable: Gson leaves absent properties null. */
data class FlowWalkRequest(
    val textDocument: org.eclipse.lsp4j.TextDocumentIdentifier?,
    val flow: com.google.gson.JsonElement? = null,
)

/** Params of `zenwave/preview`; `mode` is docs (default) or diagrams for ZDL. */
data class PreviewRequest(
    val textDocument: org.eclipse.lsp4j.TextDocumentIdentifier?,
    val sequenceRenderMode: String? = null,
    val mode: com.google.gson.JsonElement? = null,
    val sequenceTree: com.google.gson.JsonElement? = null,
    val representationId: com.google.gson.JsonElement? = null,
)

/** Params of `zenwave/symbolAt`: LSP's TextDocumentPositionParams. Nullable, reported as InvalidParams when absent. */
data class SymbolAtRequest(
    val textDocument: org.eclipse.lsp4j.TextDocumentIdentifier?,
    val position: org.eclipse.lsp4j.Position?
)

/** Params of `zenwave/statResource` and `zenwave/readResource`. Nullable, reported as InvalidParams when absent. */
data class ResourceRequest(val uri: com.google.gson.JsonElement?)

/** Result of `zenwave/symbolAt`: what `forwardReferences` and `reverseReferences` take, and where the symbol is. */
data class SymbolAtResult(
    val uri: String,
    val semanticId: String,
    val range: Range?
)

data class ModuleSelector(
    val languageId: String,
    val extensions: List<String>
)

data class HierarchyNodeDto(
    val id: String,
    val label: String,
    val kind: String,
    val language: String,
    val sourceUri: String,
    val sourceRange: Range,
    val children: List<HierarchyNodeDto>,
    val relatedResources: List<NavigationTarget>,
    val uiHints: Map<String, String>,
    /** Ids of the nodes and service groups in the same document's `zenwave/eventFlowViews` that stand for this concept. */
    val viewNodeIds: List<String> = emptyList(),
    val version: String? = null,
    val address: String? = null,
    val disabledReason: String? = null,
)

internal fun HierarchyNode.toDto(): HierarchyNodeDto =
    HierarchyNodeDto(
        id = id,
        label = label,
        kind = kind,
        language = language,
        sourceUri = source.uri,
        sourceRange = source.range,
        children = children.map { it.toDto() },
        relatedResources = relatedResources,
        uiHints = uiHints,
        viewNodeIds = viewNodeIds,
        version = version,
        address = address,
        disabledReason = disabledReason,
    )

/** Params of the `zenwave/pluginCatalogue` notification: the catalogue as a JSON object. Nullable: Gson leaves absent properties null. */
data class PluginCatalogueParams(
    val catalogue: JsonElement? = null
)

/** The `mode` param as lsp-js reads it: absent or null is the default, any other non-string is InvalidParams. */
internal fun modeOrNull(mode: com.google.gson.JsonElement?): String? {
    if (mode == null || mode.isJsonNull) return null
    if (!mode.isJsonPrimitive || !mode.asJsonPrimitive.isString) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("mode must be a string")
    return mode.asString
}

/** The `sequenceTree` param as lsp-js reads it: absent or null is false, any other non-boolean is InvalidParams. */
internal fun sequenceTreeOrFalse(value: com.google.gson.JsonElement?): Boolean {
    if (value == null || value.isJsonNull) return false
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isBoolean) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("sequenceTree must be a boolean")
    return value.asBoolean
}

/** The `representationId` param as lsp-js reads it: absent or null is none, any other non-string is InvalidParams. */
internal fun representationIdOrNull(value: com.google.gson.JsonElement?): String? {
    if (value == null || value.isJsonNull) return null
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("representationId must be a string")
    return value.asString
}

/** The `variant` param as lsp-js reads it: absent or null selects the full flow. */
internal fun variantOrNull(variant: com.google.gson.JsonElement?): String? {
    if (variant == null || variant.isJsonNull) return null
    if (!variant.isJsonPrimitive || !variant.asJsonPrimitive.isString) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("variant must be a string")
    return variant.asString
}

/** The `lanes` param as lsp-js reads it: absent or null is not named (answered as `none`); an unknown value is rejected by the server as invalid params. */
internal fun lanesOrNull(lanes: com.google.gson.JsonElement?): String? {
    if (lanes == null || lanes.isJsonNull) return null
    if (!lanes.isJsonPrimitive || !lanes.asJsonPrimitive.isString) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("lanes must be a string")
    return lanes.asString
}

/**
 * The `positions` param as lsp-js reads it: absent or null is no positions, anything but an object is invalid
 * params, and an entry that is not `{ x, y }` of numbers becomes a non-finite point (reported as `invalid`).
 */
internal fun positionsOrNull(positions: JsonElement?): Map<String, io.zenwave360.lsp.core.visualization.SavedPoint>? {
    if (positions == null || positions.isJsonNull) return null
    if (!positions.isJsonObject) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("positions must be an object")
    fun number(entry: JsonElement?): Double? =
        entry?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
    return positions.asJsonObject.entrySet().associate { (id, entry) ->
        val obj = entry.takeIf { it.isJsonObject }?.asJsonObject
        val x = number(obj?.get("x"))
        val y = number(obj?.get("y"))
        id to if (x != null && y != null) io.zenwave360.lsp.core.visualization.SavedPoint(x, y)
        else io.zenwave360.lsp.core.visualization.SavedPoint(Double.NaN, Double.NaN)
    }
}

/** The `flow` param as lsp-js reads it: absent or null is the only flow of the document; any other non-string is InvalidParams. */
internal fun flowNameOrNull(value: com.google.gson.JsonElement?): String? {
    if (value == null || value.isJsonNull) return null
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("flow must be a string")
    return value.asString
}

/** The `semantics` param as lsp-js reads it: an object of switch names to a string, number or boolean; absent or null is the defaults. */
internal fun semanticsOrNull(value: com.google.gson.JsonElement?): Map<String, String>? {
    if (value == null || value.isJsonNull) return null
    if (!value.isJsonObject) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("semantics must be an object")
    return value.asJsonObject.entrySet().associate { (name, entry) ->
        if (!entry.isJsonPrimitive) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("semantics.$name must be a string, a number or a boolean")
        name to if (entry.asJsonPrimitive.isNumber) io.zenwave360.lsp.core.visualization.semanticsNumberText(name, entry.asDouble) else entry.asString
    }
}

/** The `checks` param as lsp-js reads it: an array of check ids; absent or null is all of them. */
internal fun checksOrNull(value: com.google.gson.JsonElement?): List<String>? {
    if (value == null || value.isJsonNull) return null
    if (!value.isJsonArray || value.asJsonArray.any { !it.isJsonPrimitive || !it.asJsonPrimitive.isString }) {
        throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("checks must be an array of strings")
    }
    return value.asJsonArray.map { it.asString }
}

/** The `start` param as lsp-js reads it: absent or null is the only start of the flow. */
internal fun startNameOrNull(value: com.google.gson.JsonElement?): String? {
    if (value == null || value.isJsonNull) return null
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("start must be a string")
    return value.asString
}

/** The `stateId` param as lsp-js reads it. */
internal fun stateIdOrNull(value: com.google.gson.JsonElement?): String? {
    if (value == null || value.isJsonNull) return null
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException("stateId must be a string")
    return value.asString
}

/** The `finding` param as lsp-js reads it: `{ check, line, subject? }`. */
internal fun findingOrNull(value: com.google.gson.JsonElement?): io.zenwave360.lsp.core.visualization.FlowFindingRef? {
    if (value == null || value.isJsonNull) return null
    fun invalid(message: String): Nothing = throw io.zenwave360.lsp.core.visualization.InvalidRequestParamsException(message)
    if (!value.isJsonObject) invalid("finding must be an object")
    val finding = value.asJsonObject
    val check = finding.get("check")
    if (check == null || !check.isJsonPrimitive || !check.asJsonPrimitive.isString) invalid("finding.check must be a string")
    val line = finding.get("line")
    if (line == null || !line.isJsonPrimitive || !line.asJsonPrimitive.isNumber || line.asDouble != Math.floor(line.asDouble) || line.asDouble < 1) invalid("finding.line must be a positive integer")
    val subject = finding.get("subject")
    if (subject != null && !subject.isJsonNull && (!subject.isJsonPrimitive || !subject.asJsonPrimitive.isString)) invalid("finding.subject must be a string")
    return io.zenwave360.lsp.core.visualization.FlowFindingRef(check.asString, line.asInt, subject?.takeIf { !it.isJsonNull }?.asString)
}
