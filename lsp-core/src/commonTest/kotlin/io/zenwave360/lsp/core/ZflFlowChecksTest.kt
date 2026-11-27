package io.zenwave360.lsp.core

import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.visualization.DocumentFailureKind
import io.zenwave360.lsp.core.visualization.DocumentRequestException
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * The checks of a ZFL against the ZDLs of its systems, published as diagnostics (spec:dsl-kotlin/state-machines#fv-r1,
 * spec:dsl-kotlin/state-machines#fv-r2, spec:dsl-kotlin/flow-explorer#fx-r9) and asked for as JSON
 * (spec:dsl-kotlin/flow-explorer#fx-r7, spec:dsl-kotlin/flow-explorer#fx-r14).
 */
class ZflFlowChecksTest {

    private fun server() = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule(), ZflLanguageModule()),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
    )

    private fun ZenwaveLanguageServer.opened(uri: String, text: String, version: Int = 1): ZenwaveLanguageServer {
        open(DocumentSnapshot(DocumentRef(uri, uri.substringAfterLast('.'), version), text))
        return this
    }

    private val shopZdl = """
        @aggregate
        @lifecycle(field: status, initial: CREATED)
        entity Order {
            orderId String required unique
            status OrderStatus
        }
        enum OrderStatus { CREATED, CONFIRMED, CANCELLED }

        @aggregate
        @lifecycle(field: status, initial: AUTHORIZED)
        entity Payment {
            orderId String required unique
            status PaymentStatus
        }
        enum PaymentStatus { AUTHORIZED, DECLINED, CAPTURED, VOIDED, VOID_FAILED }

        input OrderInput { orderId String }

        service OrderService for (Order) {
            @transition(to: CREATED)
            placeOrder(OrderInput) Order
            @transition(from: CREATED, to: CONFIRMED)
            confirmOrder(OrderInput) Order
            @transition(from: [CREATED, CONFIRMED], to: CANCELLED)
            cancelOrder(OrderInput) Order
        }

        service PaymentService for (Payment) {
            @transition(to: [AUTHORIZED, DECLINED])
            authorizePayment(OrderInput) Payment
            @transition(from: AUTHORIZED, to: CAPTURED)
            capturePayment(OrderInput) Payment
            @transition(from: AUTHORIZED, to: [VOIDED, VOID_FAILED])
            voidPayment(OrderInput) Payment
        }
    """.trimIndent()

    private val authorize = """
        when OrderPlaced do authorizePayment {
            service Shop.PaymentService
            @outcome(authorized)
            emits PaymentAuthorized
            @outcome(declined)
            emits PaymentDeclined
        }
    """

    private val happy = authorize + """
        when PaymentAuthorized do confirmOrder {
            service Shop.OrderService
            emits OrderConfirmed
        }

        when OrderConfirmed do capturePayment {
            service Shop.PaymentService
            emits PaymentCaptured
        }

        when PaymentDeclined do cancelOrder {
            service Shop.OrderService
            emits OrderCancelled
        }
    """

    private val happyEnd = """
        completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }
        cancelled: OrderCancelled { Order: CANCELLED, Payment: DECLINED }
    """

    private fun flow(body: String, end: String, name: String = "OrderFlow", zdl: String = "shop.zdl") = """
        systems {
            @zdl("$zdl")
            Shop {
                service OrderService { commands: placeOrder, confirmOrder, cancelOrder }
                service PaymentService { commands: authorizePayment, capturePayment, voidPayment }
            }
        }

        flow $name {
            view OrderView by Order.orderId {
                Order
                Payment.orderId
            }

            start PlaceOrder {
                orderId String
            }

            when PlaceOrder do placeOrder {
                service Shop.OrderService
                emits OrderPlaced
            }

            $body

            end {
                $end
            }
        }
    """.trimIndent()

    private fun lineOf(text: String, fragment: String) = text.lines().indexOfFirst { fragment in it }

    private suspend fun diagnosticsOf(server: ZenwaveLanguageServer, zfl: String): List<Diagnostic> =
        server.diagnosticsWithLinks(zfl).orEmpty()

    @Test
    fun aFlowThatLeavesAStateAtRestWithoutAnEndIsAWarningWithTheTraceAsRelatedInformation() = runTest {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }")
        val zdl = writeTestFile("flowchecks/stuck/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/stuck/order.zfl", text)
        val server = server().opened(zfl, text).opened(zdl, shopZdl)

        val diagnostics = diagnosticsOf(server, zfl)
        val stuck = diagnostics.single { it.code == "zfl.explore.E1" }

        assertEquals(DiagnosticSeverity.WARNING, stuck.severity)
        assertTrue(stuck.message.startsWith("stuck: at rest no end was reached"), stuck.message)
        assertEquals(lineOf(text, "when PaymentDeclined do cancelOrder"), stuck.range.start.line)
        assertEquals(
            listOf("placeOrder", "authorizePayment", "cancelOrder"),
            stuck.relatedInformation.map { it.message.substringAfter(": ").substringBefore(" →") }.drop(1),
        )
        val step = stuck.relatedInformation.last()
        assertEquals(zfl, step.uri)
        assertEquals(lineOf(text, "when PaymentDeclined do cancelOrder") + 1, step.message.substringBefore(":").toInt())
        assertTrue(step.message.endsWith("→ Order CREATED→CANCELLED"), step.message)
        assertEquals("E1", stuck.data["check"])
    }

    @Test
    fun aFlowThatIsRightIsNotWarnedAbout() = runTest {
        val text = flow(happy, happyEnd)
        val zdl = writeTestFile("flowchecks/right/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/right/order.zfl", text)
        val server = server().opened(zfl, text).opened(zdl, shopZdl)

        val diagnostics = diagnosticsOf(server, zfl)

        assertEquals(emptyList(), diagnostics.filter { it.code?.startsWith("zfl.explore") == true || it.code == "zfl.walk" }.map { it.message })
    }

    @Test
    fun theExplorerDoesNotRepeatAFindingTheWalkReportsOnTheSameLineForTheSameMember() = runTest {
        val wrong = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: AUTHORIZED }\ncancelled: OrderCancelled { Order: CANCELLED, Payment: DECLINED }")
        val zdl = writeTestFile("flowchecks/dedup/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/dedup/order.zfl", wrong)
        val server = server().opened(zfl, wrong).opened(zdl, shopZdl)

        val diagnostics = diagnosticsOf(server, zfl)

        val endLine = lineOf(wrong, "completed: PaymentCaptured")
        val onEnd = diagnostics.filter { it.range.start.line == endLine && it.message.contains("Payment") }
        assertTrue(onEnd.any { it.code == "zfl.walk" }, "the walk reports it: $diagnostics")
        assertEquals(emptyList(), onEnd.filter { it.code == "zfl.explore.E3" }, "and the explorer does not repeat it")
    }

    @Test
    fun theCrossFileLinterWarnsAtTheNameThatFails() = runTest {
        val text = flow(happy, happyEnd).replace("emits PaymentCaptured", "emits PaymentCaptured\n            emits NoSuchEvent")
        val zdl = writeTestFile("flowchecks/lint/shop.zdl", shopZdl.replace("capturePayment(OrderInput) Payment", "capturePayments(OrderInput) Payment"))
        val zfl = writeTestFile("flowchecks/lint/order.zfl", text)
        val server = server().opened(zfl, text)

        val diagnostics = diagnosticsOf(server, zfl).filter { it.code == "zfl.lint" || it.code == "zfl.walk" }

        assertTrue(diagnostics.isNotEmpty(), "the ZDL lacks capturePayment, which the walk and the linter see")
        assertTrue(diagnostics.all { it.severity == DiagnosticSeverity.WARNING || it.severity == DiagnosticSeverity.INFO })
    }

    @Test
    fun aSystemWithoutAZdlIsAnInformationAtItsName() = runTest {
        val text = flow(happy, happyEnd).replaceFirst("systems {", "systems {\n    Ledger { service LedgerService { commands: book } }")
        val zdl = writeTestFile("flowchecks/nozdl/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/nozdl/order.zfl", text)
        val server = server().opened(zfl, text).opened(zdl, shopZdl)

        val information = diagnosticsOf(server, zfl).single { it.severity == DiagnosticSeverity.INFO && it.code == "zfl.lint" }

        assertTrue(information.message.startsWith("System 'Ledger' has no ZDL"), information.message)
        val line = text.lines()[information.range.start.line]
        assertEquals("Ledger", line.substring(information.range.start.character, information.range.end.character))
    }

    @Test
    fun anIncompleteExplorationIsOneInformationOnTheFlowLine() = runTest {
        val join = """
            when PaymentAuthorized and OrderPlaced do confirmOrder {
                service Shop.OrderService
                emits OrderConfirmed
            }
        """
        val text = flow(authorize + join, "confirmed: OrderConfirmed { Order: CONFIRMED }")
        val zdl = writeTestFile("flowchecks/incomplete/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/incomplete/order.zfl", text)
        val server = server().opened(zfl, text).opened(zdl, shopZdl)

        val information = diagnosticsOf(server, zfl).single { it.code == "zfl.explore.incomplete" }

        assertEquals(DiagnosticSeverity.INFO, information.severity)
        assertEquals(lineOf(text, "flow OrderFlow"), information.range.start.line)
        assertTrue("`and` join not explored" in information.message, information.message)
    }

    @Test
    fun theZdlsThatAreNotReachableSkipTheirChecks() = runTest {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }", zdl = "missing.zdl")
        val zfl = writeTestFile("flowchecks/missing/order.zfl", text)
        val server = server().opened(zfl, text)

        val diagnostics = diagnosticsOf(server, zfl)

        assertEquals(listOf("zfl.zdl-not-found"), diagnostics.mapNotNull { it.code }.filter { it.startsWith("zfl.") && it != "zfl.semantic" })
    }

    @Test
    fun aChangeInTheZdlChangesWhatTheOpenFlowsThatLinkItAreCheckedAgainst() = runTest {
        val text = flow(happy, happyEnd)
        val zdl = writeTestFile("flowchecks/relint/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/relint/order.zfl", text)
        val other = writeTestFile("flowchecks/relint/other.zfl", text.replace("@zdl(\"shop.zdl\")", "@zdl(\"nothing.zdl\")"))
        val server = server().opened(zfl, text).opened(zdl, shopZdl).opened(other, text.replace("@zdl(\"shop.zdl\")", "@zdl(\"nothing.zdl\")"))
        assertEquals(emptyList(), diagnosticsOf(server, zfl).filter { it.code?.startsWith("zfl.explore") == true })

        // FV-R2: the open flows that link the ZDL are the ones to check again; the one that links another is not.
        assertEquals(listOf(zfl), server.openDocumentsLinking(zdl))

        val edited = shopZdl.replace("@transition(from: AUTHORIZED, to: CAPTURED)", "@transition(from: VOIDED, to: CAPTURED)")
        server.change(zdl, edited, 2)
        val after = diagnosticsOf(server, zfl)
        assertTrue(after.any { it.code == "zfl.walk" || it.code?.startsWith("zfl.explore") == true }, "the new transition shows in the flow: $after")

        // Closing the flow ends its checks.
        server.close(zfl)
        assertEquals(emptyList(), server.openDocumentsLinking(zdl))
    }

    @Test
    fun aCheckScheduledForAnEditThatWasReplacedDoesNotRun() = runTest {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }")
        val zdl = writeTestFile("flowchecks/stale/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/stale/order.zfl", text)
        val server = server().opened(zfl, text, version = 1).opened(zdl, shopZdl)
        server.change(zfl, "$text\n", 2)

        assertNull(server.diagnosticsWithLinks(zfl, version = 1))
        assertNotNull(server.diagnosticsWithLinks(zfl, version = 2))
    }

    @Test
    fun aFlowIsExploredWithinASecond() = runTest {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }")
        val zdl = writeTestFile("flowchecks/speed/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/speed/order.zfl", text)
        val server = server().opened(zfl, text).opened(zdl, shopZdl)
        server.diagnosticsWithLinks(zfl) // warms the parsers

        val started = TimeSource.Monotonic.markNow()
        server.diagnosticsWithLinks(zfl)
        val elapsed = started.elapsedNow()

        assertTrue(elapsed.inWholeMilliseconds < 1000, "checks took $elapsed")
    }

    // ---- zenwave/flowExploration

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun theExplorationOfAFlowIsTheJsonOfFxR7() = runTest {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }")
        val zdl = writeTestFile("flowchecks/request/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/request/order.zfl", text)
        val server = server().opened(zfl, text) // the ZDL is not open: the server reads it

        val result = json(server.flowExploration(zfl))

        assertEquals("OrderFlow", result["flow"]!!.jsonPrimitive.content)
        assertEquals("violations", result["result"]!!.jsonPrimitive.content)
        val start = result["starts"]!!.jsonArray.single().jsonObject
        assertEquals("PlaceOrder", start["start"]!!.jsonPrimitive.content)
        val finding = start["findings"]!!.jsonArray.map { it.jsonObject }.single { it["check"]!!.jsonPrimitive.content == "E1" }
        assertTrue(finding["trace"]!!.jsonArray.isNotEmpty())
        assertEquals(lineOf(text, "when PaymentDeclined do cancelOrder") + 1, finding["range"]!!.jsonObject["line"]!!.jsonPrimitive.content.toInt())
        assertNotNull(zdl)
    }

    @Test
    fun theSwitchesOfTheSemanticsAreParametersAndTheResultSaysWhichDiffer() = runTest {
        val text = flow(happy, happyEnd)
        writeTestFile("flowchecks/switch/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/switch/order.zfl", text)
        val server = server().opened(zfl, text)

        val result = json(server.flowExploration(zfl, semantics = mapOf("delivery" to "atLeastOnce", "retryBound" to "3")))

        assertEquals("atLeastOnce", result["semantics"]!!.jsonObject["delivery"]!!.jsonPrimitive.content)
        assertEquals("3", result["semantics"]!!.jsonObject["retryBound"]!!.jsonPrimitive.content)
    }

    @Test
    fun aSubsetOfTheChecksRunsAndNoneRunsNoCheck() = runTest {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }")
        writeTestFile("flowchecks/subset/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/subset/order.zfl", text)
        val server = server().opened(zfl, text)

        val onlyE2 = json(server.flowExploration(zfl, checks = listOf("E2")))
        assertEquals("ok", onlyE2["result"]!!.jsonPrimitive.content, "E1 did not run")
        val none = json(server.flowExploration(zfl, checks = emptyList()))
        assertEquals("explored", none["result"]!!.jsonPrimitive.content)
        assertEquals("not run", none["starts"]!!.jsonArray.single().jsonObject["checks"]!!.jsonPrimitive.content)
    }

    @Test
    fun anUnknownSwitchValueCheckOrFlowIsInvalidParams() = runTest {
        val text = flow(happy, happyEnd)
        writeTestFile("flowchecks/invalid/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/invalid/order.zfl", text)
        val server = server().opened(zfl, text)

        assertFailsWith<InvalidRequestParamsException> { server.flowExploration(zfl, semantics = mapOf("nope" to "x")) }
        assertFailsWith<InvalidRequestParamsException> { server.flowExploration(zfl, semantics = mapOf("delivery" to "sometimes")) }
        assertFailsWith<InvalidRequestParamsException> { server.flowExploration(zfl, semantics = mapOf("atomicCommand" to "false")) }
        assertFailsWith<InvalidRequestParamsException> { server.flowExploration(zfl, checks = listOf("E9")) }
        assertFailsWith<InvalidRequestParamsException> { server.flowExploration(zfl, flow = "OtherFlow") }
    }

    @Test
    fun aDocumentWithSeveralFlowsNeedsTheFlowNamed() = runTest {
        val first = flow(happy, happyEnd)
        val text = first + "\n\n" + first.substringAfter("flow OrderFlow").let { "flow SecondFlow$it" }
        writeTestFile("flowchecks/several/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/several/order.zfl", text)
        val server = server().opened(zfl, text)

        val failure = assertFailsWith<InvalidRequestParamsException> { server.flowExploration(zfl) }
        assertTrue("OrderFlow" in failure.message!! && "SecondFlow" in failure.message!!, failure.message)
        assertEquals("SecondFlow", json(server.flowExploration(zfl, flow = "SecondFlow"))["flow"]!!.jsonPrimitive.content)
    }

    @Test
    fun aDocumentThatIsNotAnOpenFlowCannotBeExplored() = runTest {
        val text = flow(happy, happyEnd)
        val zdl = writeTestFile("flowchecks/kinds/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/kinds/order.zfl", text)
        val server = server().opened(zdl, shopZdl)

        assertEquals(DocumentFailureKind.DOCUMENT_NOT_FOUND, assertFailsWith<DocumentRequestException> { server.flowExploration(zfl) }.kind)
        assertEquals(DocumentFailureKind.UNSUPPORTED_DOCUMENT, assertFailsWith<DocumentRequestException> { server.flowExploration(zdl) }.kind)
        server.opened(zfl, text.replace("flow OrderFlow {", "flow OrderFlow {{{"))
        assertEquals(DocumentFailureKind.DOCUMENT_UNREADABLE, assertFailsWith<DocumentRequestException> { server.flowExploration(zfl) }.kind)
    }

    @Test
    fun theExplorationWithoutAnyZdlIsStillAnswered() = runTest {
        val text = flow(happy, happyEnd).replace("@zdl(\"shop.zdl\")\n", "")
        val zfl = writeTestFile("flowchecks/nolink/order.zfl", text)
        val server = server().opened(zfl, text)

        val result = json(server.flowExploration(zfl))

        assertTrue(result["starts"] is JsonArray)
    }

    @Test
    fun anInformationProblemOfAZdlIsNotAnError() {
        val info = io.zenwave360.lsp.core.zdl.toDiagnostic("file:///a.zdl", mapOf("severity" to "INFO", "message" to "terminal"))
        val warning = io.zenwave360.lsp.core.zdl.toDiagnostic("file:///a.zdl", mapOf("severity" to "WARNING", "message" to "w"))
        val error = io.zenwave360.lsp.core.zdl.toDiagnostic("file:///a.zdl", mapOf("message" to "e"))

        assertEquals(listOf(DiagnosticSeverity.INFO, DiagnosticSeverity.WARNING, DiagnosticSeverity.ERROR), listOf(info, warning, error).map { it.severity })
    }
}
