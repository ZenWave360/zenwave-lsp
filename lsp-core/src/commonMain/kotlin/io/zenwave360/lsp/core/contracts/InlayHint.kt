package io.zenwave360.lsp.core.contracts

/** A dim text shown at [position], as LSP `textDocument/inlayHint` has it. */
data class InlayHint(
    val position: Position,
    val label: String,
    val tooltip: String? = null,
    val paddingLeft: Boolean = true,
)
