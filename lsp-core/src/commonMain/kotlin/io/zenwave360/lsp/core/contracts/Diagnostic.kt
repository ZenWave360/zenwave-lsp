package io.zenwave360.lsp.core.contracts

enum class DiagnosticSeverity {
    ERROR,
    WARNING,
    INFO,
    HINT
}

data class Diagnostic(
    val uri: String,
    val range: Range,
    val severity: DiagnosticSeverity,
    val message: String,
    val code: String?,
    val source: String = "zenwave-lsp",
    val data: Map<String, String> = emptyMap(),
    /** Other places that explain this diagnostic, such as the steps of a trace (LSP `relatedInformation`). */
    val relatedInformation: List<RelatedInformation> = emptyList(),
)

/** One place that explains a [Diagnostic]: [message] says what it shows at [range] of [uri]. */
data class RelatedInformation(
    val uri: String,
    val range: Range,
    val message: String,
)
