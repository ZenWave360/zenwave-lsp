package io.zenwave360.lsp.core.visualization

import io.zenwave360.language.eventflow.view.FlowLanes
import io.zenwave360.language.eventflow.view.FlowViewModel
import io.zenwave360.language.eventflow.view.FlowVariant
import io.zenwave360.language.eventflow.view.FlowVariantGroup
import io.zenwave360.language.eventflow.view.ServiceViewModel
import io.zenwave360.lsp.core.contracts.Diagnostic

/**
 * The ZenWave-specific request methods a server answers. Both servers (lsp-jvm and lsp-js) advertise
 * exactly this list in `capabilities.experimental.customRequests`, in this order.
 */
object ZenwaveCustomRequests {
    const val HIERARCHY = "zenwave/hierarchy"
    const val FORWARD_REFERENCES = "zenwave/forwardReferences"
    const val REVERSE_REFERENCES = "zenwave/reverseReferences"
    const val ORGANIZE_ZFL_SERVICES = "zenwave/organizeZflServices"
    const val EVENT_FLOW_VIEWS = "zenwave/eventFlowViews"
    const val PREVIEW = "zenwave/preview"
    const val SYMBOL_AT = "zenwave/symbolAt"
    const val STAT_RESOURCE = "zenwave/statResource"
    const val READ_RESOURCE = "zenwave/readResource"
    const val INDEX_STATUS = "zenwave/indexStatus"
    const val FLOW_EXPLORATION = "zenwave/flowExploration"
    const val FLOW_STATE_GRAPH = "zenwave/flowStateGraph"
    const val FLOW_TRACE = "zenwave/flowTrace"
    const val FLOW_WALK = "zenwave/flowWalk"
    const val DOSSIER = "zenwave/dossier"
    const val NAVIGATION_MAP = "zenwave/navigationMap"
    const val PROJECT_FILES = "zenwave/projectFiles"
    const val SPEC_TOUR = "zenwave/specTour"
    const val CONCEPT_AT = "zenwave/conceptAt"
    const val WORKSPACE_STATUS = "zenwave/workspaceStatus"

    val ALL: List<String> = listOf(
        HIERARCHY,
        FORWARD_REFERENCES,
        REVERSE_REFERENCES,
        ORGANIZE_ZFL_SERVICES,
        EVENT_FLOW_VIEWS,
        PREVIEW,
        SYMBOL_AT,
        STAT_RESOURCE,
        READ_RESOURCE,
        INDEX_STATUS,
        FLOW_EXPLORATION,
        FLOW_STATE_GRAPH,
        FLOW_TRACE,
        FLOW_WALK,
        DOSSIER,
        NAVIGATION_MAP,
        PROJECT_FILES,
        SPEC_TOUR,
        CONCEPT_AT,
        WORKSPACE_STATUS,
    )
}

/** JSON-RPC error codes the ZenWave requests answer with. */
object ZenwaveErrorCodes {
    /** JSON-RPC `InvalidParams`: the request's parameters are malformed. */
    const val INVALID_PARAMS = -32602

    /** LSP `RequestFailed`: the parameters are valid, but the document cannot answer the request. */
    const val REQUEST_FAILED = -32803
}

/** The format a preview representation's content is in. The names match IntelliJ's `PreviewContentFormat`. */
enum class PreviewFormat {
    MARKDOWN,
    MERMAID,
    HTML,
}

/** One rendered representation of a model document. */
data class PreviewRepresentation(
    val id: String,
    val title: String,
    val format: PreviewFormat,
    val content: String,
    /** The optional kind a client uses to group diagram representations. */
    val group: String? = null,
    /** The end outcome of a ZFL sequence diagram, which a client groups its selector by (spec:zenwave-platform-vscode/model-preview#mp-r36). */
    val outcome: String? = null,
    /** Problems of the diagram, for a list under it: the lifecycle warnings of a state machine (spec:dsl-kotlin/state-machines#fv-r7). */
    val problems: List<PreviewProblem> = emptyList(),
)

/** One problem listed under a diagram: [state] is the state it is about, when it is about one. */
data class PreviewProblem(val severity: String, val message: String, val state: String? = null)

/** The ordered representations of a document and the one a client shows first. */
data class PreviewResult(
    val representations: List<PreviewRepresentation>,
    val defaultRepresentationId: String?,
    /**
     * Only when the request asked for `sequenceTree` and the sequences are separate variants: the variants grouped by
     * outcome, as a prefix tree of steps. A leaf's id is its representation's, a branch's one that shows its variants as alt blocks.
     */
    val sequenceTree: List<FlowVariantGroup>? = null,
)

/** The laid-out EventFlow view models of a ZFL document, as dsl-kotlin generates them. */
data class EventFlowViews(
    val flowGraph: FlowViewModel,
    val serviceGraph: ServiceViewModel,
    val variants: List<FlowVariant>,
    /** The variants grouped by outcome, as a prefix tree of steps (spec:flows/eventflow#ef-r25). */
    val variantTree: List<FlowVariantGroup> = emptyList(),
    /** Present only when saved positions were sent for the full diagram. */
    val savedPositions: SavedPositions? = null,
    /** The lanes the flow graph is drawn in, echoed only when the request named them. */
    val lanes: FlowLanes? = null,
)

/** A position a client saved for a node of the flow diagram; non-finite coordinates are reported as `invalid`. */
data class SavedPoint(val x: Double, val y: Double)

/** Whether the positions a client sent were used for the flow graph; [reason] and [missing] explain when not. */
sealed interface SavedPositions {
    data object Applied : SavedPositions
    data class NotApplied(val reason: String, val missing: List<String>) : SavedPositions
}

/** Why a document could not answer a request; [wireName] is the `data.kind` sent to the client. */
enum class DocumentFailureKind(val wireName: String) {
    /** The document is open but cannot be read, for example because of a syntax error. */
    DOCUMENT_UNREADABLE("documentUnreadable"),

    /** The document is neither open nor readable by the server. */
    DOCUMENT_NOT_FOUND("documentNotFound"),

    /** The request does not cover this kind of document. */
    UNSUPPORTED_DOCUMENT("unsupportedDocument"),
}

/**
 * A document could not answer a request. Servers send it as a JSON-RPC error with code
 * [ZenwaveErrorCodes.REQUEST_FAILED] and [VisualizationJson.failureData] as `data`; it is never encoded as a
 * result, so a client can always tell it apart from an empty model.
 */
class DocumentRequestException(
    val kind: DocumentFailureKind,
    message: String,
    val diagnostics: List<Diagnostic> = emptyList(),
) : RuntimeException(message)

/**
 * A numeric switch of `semantics` as the text the explorer reads, the same on every transport: an integer in the range both
 * JSON readers keep exactly. `3`, `3.0` and `3e0` are `"3"`.
 */
fun semanticsNumberText(name: String, value: Double): String {
    if (!value.isFinite() || value != kotlin.math.floor(value) || kotlin.math.abs(value) > 9007199254740991.0) {
        throw InvalidRequestParamsException("semantics.$name must be an integer")
    }
    return value.toLong().toString()
}

/** The finding of a `zenwave/flowTrace` request: its check, its 1-based line and, when several share them, the member or event it is about. */
data class FlowFindingRef(val check: String, val line: Int, val subject: String? = null)

/** A request's parameters are malformed. Servers send it as [ZenwaveErrorCodes.INVALID_PARAMS]. */
class InvalidRequestParamsException(message: String) : IllegalArgumentException(message)

/**
 * The ZenWave-specific notifications a server accepts, advertised in `capabilities.experimental.customNotifications`
 * (additive to `customRequests`, decision 0002).
 */
object ZenwaveCustomNotifications {
    /** Params `{catalogue: <plugin catalogue JSON object>}`: replaces the catalogue `.zw` previews use. */
    const val PLUGIN_CATALOGUE = "zenwave/pluginCatalogue"

    val ALL: List<String> = listOf(PLUGIN_CATALOGUE)
}
