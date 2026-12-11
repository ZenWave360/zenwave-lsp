package io.zenwave360.lsp.core

import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** spec:dsl-kotlin/command-outcomes#co-r3 and spec:dsl-kotlin/command-outcomes#co-r4: completion and hover for `@commitOn`, `@success`, `@failure`. */
class ZdlOutcomesCompletionTest {
    private val uri = "file:///workspace/payments.zdl"

    private fun zdl(annotation: String) = """
        @aggregate
        @lifecycle(field: status, initial: AUTHORIZED)
        entity Payment { status PaymentStatus }
        enum PaymentStatus { AUTHORIZED, CAPTURE_FAILED, VOIDED, VOID_FAILED }
        output VoidFailed { reason String }
        event PaymentVoided { id String }
        event PaymentVoidFailed { id String }
        service PaymentService for (Payment) {
            $annotation
            @transition(from: [AUTHORIZED, CAPTURE_FAILED], to: [VOIDED, VOID_FAILED])
            voidPayment(id) Payment | VoidFailed | PaymentNotFound withEvents [PaymentVoided | PaymentVoidFailed]
        }
    """.trimIndent()

    /** Completion labels with the cursor on `|`, removed from the text. */
    private fun labels(annotation: String): List<String> {
        val text = zdl(annotation)
        val offset = text.indexOf('|')
        val before = text.substring(0, offset)
        val position = Position(before.count { it == '\n' }, offset - (before.lastIndexOf('\n') + 1))
        val server = server(text.removeRange(offset, offset + 1))
        return server.completion(uri, position).map { it.label }
    }

    private fun server(text: String) = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule()),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
    ).also { it.open(DocumentSnapshot(DocumentRef(uri, "zdl", 1), text)) }

    @Test
    fun keysOfSuccessAndFailureWithoutTheOnesWritten() {
        assertEquals(listOf("to", "from", "returns", "events"), labels("@success(|"))
        assertEquals(listOf("from", "error", "returns", "events"), labels("@failure(to: VOID_FAILED, |"))
    }

    @Test
    fun valuesComeFromTheMethodBelow() {
        assertEquals(listOf("VOIDED", "VOID_FAILED"), labels("@success(to: |"))
        assertEquals(listOf("VoidFailed", "PaymentNotFound"), labels("@failure(to: VOID_FAILED, error: |"))
        assertEquals(listOf("PaymentVoided", "PaymentVoidFailed"), labels("@success(to: VOIDED, events: |"))
        assertEquals(listOf("Payment"), labels("@success(returns: |"))
        assertEquals(listOf("VoidFailed", "PaymentNotFound"), labels("@commitOn(|"))
    }

    @Test
    fun aFailureMayComeFromAnyStateOfTheLifecycle() {
        assertEquals(listOf("AUTHORIZED", "CAPTURE_FAILED"), labels("@success(from: |"))
        assertEquals(listOf("AUTHORIZED", "CAPTURE_FAILED", "VOIDED", "VOID_FAILED"), labels("@failure(from: |").sorted())
    }

    @Test
    fun nothingOutsideAnOpenAnnotation() {
        assertTrue(labels("@success(to: VOIDED) |").isEmpty())
    }

    @Test
    fun hoverExplainsTheAnnotation() {
        val text = zdl("@commitOn(VoidFailed)")
        val line = text.lines().indexOfFirst { "@commitOn" in it }
        val hover = server(text).hover(uri, Position(line, text.lines()[line].indexOf("@commitOn") + 3))
        assertNotNull(hover)
        assertTrue(hover.markdown.startsWith("**@commitOn**"), hover.markdown)
    }
}
