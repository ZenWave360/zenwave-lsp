package io.zenwave360.lsp.core

import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.RelatedDocuments
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.platform.WatchedFileChange
import io.zenwave360.lsp.core.platform.WatchedFileChangeKind
import io.zenwave360.lsp.core.visualization.DocumentFailureKind
import io.zenwave360.lsp.core.visualization.DocumentRequestException
import io.zenwave360.lsp.core.visualization.FlowFindingRef
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import io.zenwave360.lsp.core.zfl.ZflExplorationCache
import io.zenwave360.lsp.core.zfl.ZflFlowChecks
import io.zenwave360.lsp.core.zfl.ZflSemanticModel
import io.zenwave360.lsp.core.model.SemanticModel
import io.zenwave360.lsp.core.zfl.asZflMap
import io.zenwave360.language.zfl.lint.ZflZdlLintResult
import io.zenwave360.language.zfl.lint.ZflZdlLinter
import kotlinx.coroutines.async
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
        enum PaymentStatus { AUTHORIZED, DECLINED, CAPTURED }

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
        // what happens is the message, how it gets there and what was expected are the first related information (FX-R19)
        assertTrue(stuck.message.startsWith("the flow stops with no end reached"), stuck.message)
        assertEquals(lineOf(text, "when PaymentDeclined do cancelOrder"), stuck.range.start.line)
        assertTrue(stuck.relatedInformation[0].message.startsWith("how: "), stuck.relatedInformation[0].message)
        assertTrue(stuck.relatedInformation[1].message.startsWith("expected: "), stuck.relatedInformation[1].message)
        assertEquals(
            listOf("placeOrder", "authorizePayment", "cancelOrder"),
            stuck.relatedInformation.drop(2).map { it.message.substringAfter(": ").substringBefore(" →") }.drop(1),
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
        val timerAt = """
            timer at Notification.orderId do cancelOrder {
                service Shop.OrderService
                emits OrderCancelled
            }
        """
        val text = flow(happy + timerAt, happyEnd + "\ncancelled2: OrderCancelled", zdl = "shop.zdl")
            .replace("Payment.orderId\n", "Payment.orderId\n    Notification.orderId\n")
        val zdl = writeTestFile("flowchecks/incomplete/shop.zdl", shopZdl + "\n@aggregate\nentity Notification { orderId String required unique }\n")
        val zfl = writeTestFile("flowchecks/incomplete/order.zfl", text)
        val server = server().opened(zfl, text).opened(zdl, shopZdl)

        val information = diagnosticsOf(server, zfl).single { it.code == "zfl.explore.incomplete" }

        assertEquals(DiagnosticSeverity.INFO, information.severity)
        assertEquals(lineOf(text, "flow OrderFlow"), information.range.start.line)
        assertTrue("timer at Notification" in information.message, information.message)
    }

    @Test
    fun aSystemWhoseZdlCannotBeReadSkipsItsChecksAndTheExplorationSaysItIsIncomplete() = runTest {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }", zdl = "missing.zdl")
        val zfl = writeTestFile("flowchecks/missing/order.zfl", text)
        val server = server().opened(zfl, text)

        val diagnostics = diagnosticsOf(server, zfl)

        assertEquals(1, diagnostics.count { it.code == "zfl.zdl-not-found" })
        assertEquals(emptyList(), diagnostics.filter { it.code == "zfl.lint" || it.code == "zfl.walk" }.map { it.message })
        val incomplete = diagnostics.single { it.code == "zfl.explore.incomplete" }
        assertTrue("system Shop has no readable ZDL" in incomplete.message, incomplete.message)
    }

    @Test
    fun theSystemsThatCanBeReadAreStillCheckedWhenAnotherCannot() = runTest {
        val wrongEnd = "completed: PaymentCaptured { Order: CONFIRMED, Payment: AUTHORIZED }\ncancelled: OrderCancelled { Order: CANCELLED, Payment: DECLINED }"
        val withBilling = flow(
            happy + "\nwhen OrderConfirmed do invoice {\n    service Billing.BillingService\n    emits Invoiced\n}\n",
            wrongEnd,
        ).replaceFirst("systems {", "systems {\n    @zdl(\"missing.zdl\")\n    Billing { service BillingService { commands: invoice } }")
        val zdl = writeTestFile("flowchecks/partial/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/partial/order.zfl", withBilling)
        val server = server().opened(zfl, withBilling).opened(zdl, shopZdl)

        val diagnostics = diagnosticsOf(server, zfl)

        assertEquals(listOf("ZDL of system Billing not found: missing.zdl"), diagnostics.filter { it.code == "zfl.zdl-not-found" }.map { it.message })
        assertTrue(diagnostics.any { it.code == "zfl.walk" && "Payment" in it.message }, "Shop is still walked: ${diagnostics.map { it.code }}")
        assertEquals(emptyList(), diagnostics.filter { "no ZDL of the flow's systems" in it.message }.map { it.message })
        assertTrue("system Billing has no readable ZDL" in diagnostics.single { it.code == "zfl.explore.incomplete" }.message)
    }

    @Test
    fun aFlowWithoutAnyZdlIsStillExplored() = runTest {
        val text = flow(happy, happyEnd).replace("@zdl(\"shop.zdl\")\n", "")
        val zfl = writeTestFile("flowchecks/unlinked/order.zfl", text)
        val server = server().opened(zfl, text)

        val diagnostics = assertNotNull(server.diagnosticsWithLinks(zfl))

        assertEquals(emptyList(), diagnostics.filter { it.code == "zfl.lint" }.map { it.message })
        assertTrue("system Shop has no readable ZDL" in diagnostics.single { it.code == "zfl.explore.incomplete" }.message)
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
    fun aCheckThatIsNotTheLatestOfItsDocumentPublishesNothing() = runTest {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }")
        val zdl = writeTestFile("flowchecks/stale/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/stale/order.zfl", text)
        val server = server().opened(zfl, text).opened(zdl, shopZdl)
        val first = server.beginLinkCheck(zfl)
        val second = server.beginLinkCheck(zfl)

        assertNull(server.diagnosticsWithLinks(zfl, first))
        assertNotNull(server.diagnosticsWithLinks(zfl, second))
    }

    @Test
    fun aCheckStillReadingWhenALaterOneStartsPublishesNothing() = runTest {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }")
        val zdl = writeTestFile("flowchecks/inflight/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/inflight/order.zfl", text)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var reads = 0
        val server = ZenwaveLanguageServer(
            modules = listOf(ZdlLanguageModule(), ZflLanguageModule()),
            sessionStore = InMemoryDocumentSessionStore(),
            crossReferenceIndex = InMemoryCrossReferenceIndex(),
            documentReader = io.zenwave360.lsp.core.platform.DocumentReader {
                if (reads++ == 0) gate.await()
                shopZdl
            },
        ).opened(zfl, text)
        assertNotNull(zdl)

        val older = this.async { server.diagnosticsWithLinks(zfl) }
        testScheduler.runCurrent()
        val newer = server.diagnosticsWithLinks(zfl)
        gate.complete(Unit)

        assertNull(older.await(), "the older reading finished last and must not republish")
        assertNotNull(newer)
    }

    @Test
    fun afterAFixTheCheckStillPublishesSoTheOldWarningsGoAway() = runTest {
        val stuck = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }")
        val zdl = writeTestFile("flowchecks/fixed/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/fixed/order.zfl", stuck)
        val server = server().opened(zfl, stuck).opened(zdl, shopZdl)
        assertTrue(diagnosticsOf(server, zfl).any { it.code == "zfl.explore.E1" })

        server.change(zfl, flow(happy, happyEnd), 2)
        val fixed = assertNotNull(server.diagnosticsWithLinks(zfl), "an empty result of the links is still a result")

        assertEquals(emptyList(), fixed.filter { it.code?.startsWith("zfl.explore") == true || it.code == "zfl.walk" }.map { it.message })
    }

    @Test
    fun onlyTheWinningZdlOrOneThatMayBecomeItChecksTheFlowAgain() = runTest {
        val text = flow(happy, happyEnd).replace("@zdl(\"shop.zdl\")", "@zdl(\"first.zdl\", \"shop.zdl\", \"other.zdl\")")
        val first = writeTestFile("flowchecks/winner/first.zdl", shopZdl)
        val shop = writeTestFile("flowchecks/winner/shop.zdl", shopZdl)
        val other = writeTestFile("flowchecks/winner/other.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/winner/order.zfl", text)
        val server = server().opened(zfl, text).opened(shop, shopZdl).opened(other, shopZdl)

        assertEquals(listOf(zfl), server.openDocumentsLinking(shop), "the first one that exists wins")
        assertEquals(listOf(zfl), server.openDocumentsLinking(first), "it outranks the winner: it may become it")
        assertEquals(emptyList(), server.openDocumentsLinking(other), "a fallback behind the winner changes nothing")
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

    // ---- FV-R1: what the flow uses that the winning ZDL lacks

    private suspend fun usageOf(zdlText: String, flowText: String = flow(happy, happyEnd), name: String): List<Diagnostic> {
        val zdl = writeTestFile("flowchecks/usage/$name/shop.zdl", zdlText)
        val zfl = writeTestFile("flowchecks/usage/$name/order.zfl", flowText)
        val server = server().opened(zfl, flowText).opened(zdl, zdlText)
        return diagnosticsOf(server, zfl).filter { it.code?.startsWith("zfl.zdl.") == true }
    }

    @Test
    fun aCommandTheZdlLacksIsAWarningAtTheCommand() = runTest {
        val text = flow(happy, happyEnd)
        val found = usageOf(shopZdl.replace("capturePayment(OrderInput) Payment", "capturePayments(OrderInput) Payment"), text, "command")

        val missing = found.single { it.code == "zfl.zdl.command-missing" }
        assertEquals(DiagnosticSeverity.WARNING, missing.severity)
        assertEquals("Command 'capturePayment' is not a method of service PaymentService in the ZDL of system Shop.", missing.message)
        assertEquals(lineOf(text, "do capturePayment"), missing.range.start.line)
    }

    @Test
    fun aServiceTheZdlLacksIsAWarningAndItsCommandsAreNotAlsoMissing() = runTest {
        val found = usageOf(shopZdl.replace("service PaymentService for", "service PaymentsService for"), name = "service")

        assertEquals(listOf("zfl.zdl.service-missing"), found.map { it.code }.distinct())
        assertTrue(found.all { "Service 'PaymentService' is not in the ZDL of system Shop." == it.message })
    }

    @Test
    fun aCommandWithoutATransitionOnAViewMemberWithALifecycleIsAWarning() = runTest {
        val text = flow(happy, happyEnd)
        val found = usageOf(shopZdl.replace("@transition(from: AUTHORIZED, to: CAPTURED)\n", ""), text, "transition")

        val missing = found.single { it.code == "zfl.zdl.no-transition" }
        assertEquals("Command 'capturePayment' runs on Payment, which has a lifecycle, but its method has no @transition.", missing.message)
        assertEquals(lineOf(text, "do capturePayment"), missing.range.start.line)
    }

    @Test
    fun anEventTheMethodDoesNotDeclareInWithEventsIsAWarningAtTheEmission() = runTest {
        val text = flow(happy, happyEnd)
        val zdl = shopZdl.replace("placeOrder(OrderInput) Order", "placeOrder(OrderInput) Order withEvents OrderRegistered") +
            "\nevent OrderPlaced { orderId String }\nevent OrderRegistered { orderId String }\n"
        val found = usageOf(zdl, text, "events")

        val undeclared = found.single { it.code == "zfl.zdl.event-not-declared" }
        assertEquals("Event 'OrderPlaced' is emitted by 'placeOrder', but its method does not declare it in withEvents.", undeclared.message)
        // the explicit emission has no source reference of its own: the command is where it is anchored
        assertEquals(lineOf(text, "do placeOrder"), undeclared.range.start.line)
    }

    @Test
    fun aMissingEventIsReportedHereOnlyWhenTheFlowHasNoViewForTheLinterToCheckItAgainst() = runTest {
        val viewless = flow(happy, happyEnd).replace(Regex("view OrderView by Order.orderId \\{[^}]*\\}"), "")
        val withView = flow(happy, happyEnd)

        assertTrue(usageOf(shopZdl, viewless, "viewless").any { it.code == "zfl.zdl.event-missing" && "OrderPlaced" in it.message })
        assertEquals(emptyList(), usageOf(shopZdl, withView, "withview").filter { it.code == "zfl.zdl.event-missing" })
    }

    @Test
    fun aLinterThatFailsTakesNeitherTheWalkNorTheExplorerWithIt() {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }")
        val zdl = shopZdl.replace("capturePayment(OrderInput) Payment", "capturePayments(OrderInput) Payment")
        val snapshot = DocumentSnapshot(DocumentRef("file:///ws/order.zfl", "zfl", 1), text)
        val related = RelatedDocuments(mapOf("file:///ws/shop.zdl" to DocumentSnapshot(DocumentRef("file:///ws/shop.zdl", "zdl", 1), zdl)))
        val parsed = ZflLanguageModule().parse(snapshot).model as SemanticModel
        fun codes(vararg lint: (io.zenwave360.language.zfl.semantic.ZflSemanticModel, Map<String, io.zenwave360.language.zdl.ZdlModel>) -> ZflZdlLintResult) =
            (lint.firstOrNull() ?: ZflZdlLinter()::check).let { ZflFlowChecks(snapshot, parsed.asZflMap(), (parsed as ZflSemanticModel).analyzed!!, related, ZflExplorationCache(), it) }
                .diagnostics().map { it.code!! }

        val all = codes()
        val rest = codes({ _, _ -> error("the usage check failed") })

        assertTrue("zfl.zdl.command-missing" in all && "zfl.walk" in all && all.any { it.startsWith("zfl.explore.") }, all.toString())
        assertEquals(all.filterNot { it.startsWith("zfl.zdl.") || it == "zfl.lint" }, rest)
    }

    @Test
    fun anExplorerFindingAboutAZdlElementIsOnTheSystemWithTheZdlLocationAsRelatedInformation() = runTest {
        val text = flow(happy, happyEnd)
        val zdlText = shopZdl.replace("enum PaymentStatus { AUTHORIZED, DECLINED, CAPTURED }", "enum PaymentStatus { AUTHORIZED, DECLINED, CAPTURED, VOIDED }")
        val zdl = writeTestFile("flowchecks/e6/shop.zdl", zdlText)
        val zfl = writeTestFile("flowchecks/e6/order.zfl", text)
        val server = server().opened(zfl, text).opened(zdl, zdlText)

        val e6 = diagnosticsOf(server, zfl).single { it.code == "zfl.explore.E6" && "VOIDED" in it.message }

        assertEquals("state:Payment.VOIDED", e6.data["subject"])
        assertTrue(e6.message.endsWith("(E6, flow OrderFlow, subject state:Payment.VOIDED)"), e6.message)
        assertEquals(DiagnosticSeverity.WARNING, e6.severity)
        assertEquals(lineOf(text, "Shop {"), e6.range.start.line)
        val related = e6.relatedInformation.first()
        assertEquals(zdl, related.uri)
        assertEquals(lineOf(zdlText, "enum PaymentStatus"), related.range.start.line)
        // spec:dsl-kotlin/flow-explorer#fx-r19: the rest of the story, on the diagnostic's own range
        assertEquals(listOf("how: no trace of any start reaches it", "expected: a trace that reaches this state"), e6.relatedInformation.drop(1).map { it.message })
        assertTrue(e6.relatedInformation.drop(1).all { it.uri == zfl && it.range == e6.range })
    }

    @Test
    fun numericSwitchesAreIntegersWhateverTheJsonSaidAboutThem() {
        assertEquals("3", io.zenwave360.lsp.core.visualization.semanticsNumberText("retryBound", 3.0))
        assertEquals("1000", io.zenwave360.lsp.core.visualization.semanticsNumberText("stateCap", 1e3))
        for (bad in listOf(2.5, Double.NaN, Double.POSITIVE_INFINITY, 1e300)) {
            assertEquals(
                "semantics.retryBound must be an integer",
                assertFailsWith<InvalidRequestParamsException> { io.zenwave360.lsp.core.visualization.semanticsNumberText("retryBound", bad) }.message,
            )
        }
    }

    // ---- zenwave/flowStateGraph and zenwave/flowTrace

    private suspend fun stuckServer(name: String): Pair<ZenwaveLanguageServer, String> {
        val text = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }")
        val zdl = writeTestFile("flowchecks/views/$name/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/views/$name/order.zfl", text)
        return server().opened(zfl, text).opened(zdl, shopZdl) to zfl
    }

    @Test
    fun theStateGraphOfAStartIsTheJsonOfFxR11() = runTest {
        val (server, zfl) = stuckServer("graph")

        val graph = json(server.flowStateGraph(zfl))

        assertEquals("OrderFlow", graph["flow"]!!.jsonPrimitive.content)
        assertEquals("PlaceOrder", graph["start"]!!.jsonPrimitive.content)
        assertTrue(graph["nodes"]!!.jsonArray.size > 1)
        assertTrue(graph["edges"]!!.jsonArray.isNotEmpty())
        val withSwitch = json(server.flowStateGraph(zfl, start = "PlaceOrder", semantics = mapOf("retryBound" to "3")))
        assertEquals("3", withSwitch["semantics"]!!.jsonObject["retryBound"]!!.jsonPrimitive.content)
    }

    @Test
    fun aFindingsTraceIsAMarkedSequenceDiagramAndAStatesIsNot() = runTest {
        val (server, zfl) = stuckServer("trace")
        val finding = json(server.flowExploration(zfl))["starts"]!!.jsonArray[0].jsonObject["findings"]!!.jsonArray
            .map { it.jsonObject }.first { it["check"]!!.jsonPrimitive.content == "E1" }
        val line = finding["range"]!!.jsonObject["line"]!!.jsonPrimitive.content.toInt()

        val marked = json(server.flowTrace(zfl, finding = FlowFindingRef("E1", line)))

        val mermaid = marked["mermaid"]!!.jsonPrimitive.content
        assertTrue(mermaid.startsWith("sequenceDiagram"), mermaid)
        assertTrue("E1" in mermaid, "the breaking step carries the check: $mermaid")
        val trace = marked["trace"]!!.jsonArray.map { it.jsonObject }
        assertEquals(finding["trace"]!!.jsonArray.size, trace.size)
        assertEquals("PlaceOrder", marked["start"]!!.jsonPrimitive.content)

        val stateId = trace.last()["state"]!!.jsonPrimitive.content
        val unmarked = json(server.flowTrace(zfl, stateId = stateId))
        assertTrue(unmarked["mermaid"]!!.jsonPrimitive.content.startsWith("sequenceDiagram"))
        assertTrue("E1" !in unmarked["mermaid"]!!.jsonPrimitive.content, "a state's trace is not marked")
        assertEquals(stateId, unmarked["trace"]!!.jsonArray.last().jsonObject["state"]!!.jsonPrimitive.content)
    }

    @Test
    fun anUnknownStartFindingOrStateIsInvalidParamsWithTheSameMessagesOnEveryTransport() = runTest {
        val (server, zfl) = stuckServer("invalid")
        suspend fun invalid(message: String, block: suspend () -> Unit) {
            assertEquals(message, assertFailsWith<InvalidRequestParamsException> { block() }.message)
        }

        invalid("unknown start 'Nope', the flow has PlaceOrder") { server.flowStateGraph(zfl, start = "Nope") }
        invalid("finding or stateId is required") { server.flowTrace(zfl) }
        invalid("finding and stateId are exclusive") { server.flowTrace(zfl, finding = FlowFindingRef("E1", 1), stateId = "s0") }
        invalid("unknown finding E3 at line 7 of start PlaceOrder") { server.flowTrace(zfl, finding = FlowFindingRef("E3", 7)) }
        invalid("unknown state 's9999' of start PlaceOrder") { server.flowTrace(zfl, stateId = "s9999") }
        invalid("unknown flow 'Other', the document has OrderFlow") { server.flowStateGraph(zfl, flow = "Other") }
        assertEquals(DocumentFailureKind.DOCUMENT_NOT_FOUND, assertFailsWith<DocumentRequestException> { server.flowTrace("file:///nope.zfl", stateId = "s0") }.kind)
    }

    @Test
    fun anExplorationIsReusedWhileItsInputsAreTheSame() {
        val cache = io.zenwave360.lsp.core.zfl.ZflExplorationCache(capacity = 2)
        val related = io.zenwave360.lsp.core.contracts.RelatedDocuments(
            mapOf("file:///a.zdl" to DocumentSnapshot(DocumentRef("file:///a.zdl", "zdl", 1), "entity A {}")),
        )
        val changed = io.zenwave360.lsp.core.contracts.RelatedDocuments(
            mapOf("file:///a.zdl" to DocumentSnapshot(DocumentRef("file:///a.zdl", "zdl", 2), "entity B {}")),
        )
        fun key(version: Int = 1, text: String = "flow F {}", with: io.zenwave360.lsp.core.contracts.RelatedDocuments = related, semantics: Map<String, String>? = null, checks: List<String>? = null) =
            io.zenwave360.lsp.core.zfl.ZflExplorationCache.key(
                io.zenwave360.lsp.core.zfl.ZflCheckInputs(DocumentSnapshot(DocumentRef("file:///f.zfl", "zfl", version), text), with), "F", semantics, checks,
            )
        val sample = io.zenwave360.language.zfl.explore.ZflExploration("F", null, emptyList(), emptyMap(), emptyList())
        var explored = 0

        repeat(3) { cache.getOrPut(key()) { explored++; sample } }
        assertEquals(1, explored, "same document version, ZDLs, semantics and checks")
        cache.getOrPut(key(version = 2)) { explored++; sample }
        cache.getOrPut(key(with = changed)) { explored++; sample }
        assertEquals(3, explored, "a new version or a changed ZDL explores again")
        cache.getOrPut(key(text = "flow F { }")) { explored++; sample }
        assertEquals(4, explored, "a document that differs at the same version explores again")
        assertEquals(key(semantics = mapOf("a" to "1", "b" to "2")), key(semantics = mapOf("b" to "2", "a" to "1")))
        assertEquals(key(checks = listOf("E1", "E2")), key(checks = listOf("E2", "E1")))
        assertTrue(key(semantics = mapOf("a" to "1")) != key() && key(checks = emptyList()) != key())
    }

    // ---- zenwave/flowWalk

    private val wrongEnd = "completed: PaymentCaptured { Order: CONFIRMED, Payment: AUTHORIZED }\ncancelled: OrderCancelled { Order: CANCELLED, Payment: DECLINED }"

    @Test
    fun theWalkOfAFlowHasItsVariantsAndWhatEachEndLineReaches() = runTest {
        val text = flow(happy, wrongEnd)
        val zdl = writeTestFile("flowchecks/walk/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/walk/order.zfl", text)
        val server = server().opened(zfl, text) // the ZDL is not open: the server reads it

        val walk = json(server.flowWalk(zfl))

        assertEquals("OrderFlow", walk["flow"]!!.jsonPrimitive.content)
        val variants = walk["variants"]!!.jsonArray.map { it.jsonObject }
        assertEquals(2, variants.size)
        val failing = variants.single { it["failing"]!!.jsonPrimitive.content == "true" }
        assertEquals("false", failing["boundReached"]!!.jsonPrimitive.content)
        val finding = failing["findings"]!!.jsonArray.map { it.jsonObject }.single { it["check"]!!.jsonPrimitive.content == "end-state-not-expected" }
        assertEquals("Payment", finding["member"]!!.jsonPrimitive.content)
        assertEquals(lineOf(text, "completed: PaymentCaptured") + 1, finding["line"]!!.jsonPrimitive.content.toInt())
        assertEquals("false", variants.single { it !== failing }["failing"]!!.jsonPrimitive.content)

        val completed = walk["endLines"]!!.jsonArray.map { it.jsonObject }.single { it["outcome"]!!.jsonPrimitive.content == "completed" }
        assertEquals(lineOf(text, "completed: PaymentCaptured") + 1, completed["line"]!!.jsonPrimitive.content.toInt())
        val members = completed["members"]!!.jsonArray.map { it.jsonObject }.associateBy { it["member"]!!.jsonPrimitive.content }
        assertEquals(setOf("Order", "Payment"), members.keys)
        val payment = members.getValue("Payment")
        assertEquals(listOf("AUTHORIZED"), payment["expected"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("CAPTURED"), payment["atRest"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("false", payment["reachesExpected"]!!.jsonPrimitive.content)
        assertEquals(listOf(failing["variantId"]!!.jsonPrimitive.content), payment["failingVariants"]!!.jsonArray.map { it.jsonPrimitive.content })
        val order = members.getValue("Order")
        assertEquals("true", order["reachesExpected"]!!.jsonPrimitive.content)
        assertEquals(emptyList(), order["failingVariants"]!!.jsonArray.toList())
        assertNotNull(zdl)
    }

    @Test
    fun theVariantIdsOfTheWalkAreThoseOfTheEventFlowVariants() = runTest {
        val text = flow(happy, wrongEnd)
        writeTestFile("flowchecks/walkids/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/walkids/order.zfl", text)
        val server = server().opened(zfl, text)

        val walkIds = json(server.flowWalk(zfl))["variants"]!!.jsonArray.map { it.jsonObject["variantId"]!!.jsonPrimitive.content }
        val viewIds = server.eventFlowViews(zfl).variants.map { it.id }

        assertEquals(viewIds.sorted(), walkIds.sorted())
        val titles = json(server.flowWalk(zfl))["variants"]!!.jsonArray.associate { it.jsonObject["variantId"]!!.jsonPrimitive.content to it.jsonObject["title"]!!.jsonPrimitive.content }
        assertEquals(server.eventFlowViews(zfl).variants.associate { it.id to it.title }, titles)
    }

    @Test
    fun aFlowThatIsRightHasNoFailingVariantAndEndLinesThatReachWhatTheyExpect() = runTest {
        val text = flow(happy, happyEnd)
        writeTestFile("flowchecks/walkright/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/walkright/order.zfl", text)
        val server = server().opened(zfl, text)

        val walk = json(server.flowWalk(zfl))

        assertEquals(emptyList(), walk["variants"]!!.jsonArray.filter { it.jsonObject["failing"]!!.jsonPrimitive.content == "true" })
        val members = walk["endLines"]!!.jsonArray.flatMap { it.jsonObject["members"]!!.jsonArray }.map { it.jsonObject }
        assertTrue(members.isNotEmpty() && members.all { it["reachesExpected"]!!.jsonPrimitive.content == "true" })
    }

    @Test
    fun theWalkAnswersFromTheLastCheckAndFollowsTheDocumentVersion() = runTest {
        val text = flow(happy, wrongEnd)
        writeTestFile("flowchecks/walkcache/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/walkcache/order.zfl", text)
        val server = server().opened(zfl, text)

        assertEquals(server.flowWalk(zfl), server.flowWalk(zfl))
        server.opened(zfl, flow(happy, happyEnd), version = 2)
        val fixed = json(server.flowWalk(zfl))

        assertEquals(emptyList(), fixed["variants"]!!.jsonArray.filter { it.jsonObject["failing"]!!.jsonPrimitive.content == "true" })
    }

    @Test
    fun theWalkRejectsWhatTheExplorationRejects() = runTest {
        val text = flow(happy, happyEnd)
        val zdl = writeTestFile("flowchecks/walkerrors/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/walkerrors/order.zfl", text)
        val two = text + "\n\n" + text.substringAfter("flow OrderFlow").let { "flow SecondFlow$it" }
        val twoZfl = writeTestFile("flowchecks/walkerrors/two.zfl", two)
        val server = server().opened(zfl, text).opened(twoZfl, two)

        val unknown = assertFailsWith<InvalidRequestParamsException> { server.flowWalk(zfl, flow = "OtherFlow") }
        assertEquals(assertFailsWith<InvalidRequestParamsException> { server.flowExploration(zfl, flow = "OtherFlow") }.message, unknown.message)
        assertEquals("SecondFlow", json(server.flowWalk(twoZfl, flow = "SecondFlow"))["flow"]!!.jsonPrimitive.content)
        assertEquals(DocumentFailureKind.DOCUMENT_NOT_FOUND, assertFailsWith<DocumentRequestException> { server.flowWalk("file:///nope.zfl") }.kind)
        assertEquals(DocumentFailureKind.UNSUPPORTED_DOCUMENT, assertFailsWith<DocumentRequestException> { server.opened(zdl, shopZdl).flowWalk(zdl) }.kind)
    }

    @Test
    fun theWalkOfADocumentWithSeveralFlowsDefaultsToTheFirstOneTheEventFlowViewsShow() = runTest {
        val text = flow(happy, wrongEnd)
        writeTestFile("flowchecks/walktwo/shop.zdl", shopZdl)
        val two = text + "\n\n" + text.substringAfter("flow OrderFlow").let { "flow Second$it" }
        val zfl = writeTestFile("flowchecks/walktwo/two.zfl", two)
        val server = server().opened(zfl, two)

        val walk = json(server.flowWalk(zfl))

        assertEquals("OrderFlow", walk["flow"]!!.jsonPrimitive.content)
        val ids = walk["variants"]!!.jsonArray.map { it.jsonObject["variantId"]!!.jsonPrimitive.content }
        assertEquals(server.eventFlowViews(zfl).variants.map { it.id }.sorted(), ids.sorted())
        assertEquals("Second", json(server.flowWalk(zfl, flow = "Second"))["flow"]!!.jsonPrimitive.content)
        assertFailsWith<InvalidRequestParamsException> { server.flowWalk(zfl, flow = "Third") }
    }

    @Test
    fun aDocumentReopenedWithOtherContentAtTheSameVersionIsWalkedAgain() = runTest {
        val wrong = flow(happy, wrongEnd)
        val right = flow(happy, happyEnd)
        writeTestFile("flowchecks/walkreopen/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/walkreopen/order.zfl", wrong)
        val server = server().opened(zfl, wrong)
        suspend fun failing() = json(server.flowWalk(zfl))["variants"]!!.jsonArray.any { it.jsonObject["failing"]!!.jsonPrimitive.content == "true" }
        assertTrue(failing())

        server.close(zfl)
        server.opened(zfl, right) // changed on disk meanwhile, same version 1

        assertTrue(!failing(), "the walk is not the one cached for the old content")
    }

    @Test
    fun aZdlChangedOnDiskReachesTheOpenFlowsThatLinkItAndTheirWalk() = runTest {
        val text = flow(happy, happyEnd)
        val zdl = writeTestFile("flowchecks/walkzdl/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/walkzdl/order.zfl", text)
        val server = server().opened(zfl, text) // the ZDL is not open
        val before = server.flowWalk(zfl)
        assertEquals(emptyList(), diagnosticsOf(server, zfl).filter { it.code == "zfl.walk" })

        val edited = shopZdl.replace("@transition(from: AUTHORIZED, to: CAPTURED)", "@transition(from: VOIDED, to: CAPTURED)")
        writeTestFile("flowchecks/walkzdl/shop.zdl", edited)
        val toCheck = server.workspaceFilesChanged(listOf(WatchedFileChange(zdl, WatchedFileChangeKind.CHANGED)))

        assertEquals(listOf(zfl), toCheck, "the open flow that links the ZDL is checked again")
        assertTrue(diagnosticsOf(server, zfl).any { it.code == "zfl.walk" || it.code?.startsWith("zfl.explore") == true }, "the new ZDL shows in the diagnostics")
        assertTrue(before != server.flowWalk(zfl), "the walk is not the one cached for the old ZDL")
    }

    @Test
    fun aWalkFindingOmitsWhatItDoesNotHaveInsteadOfNull() = runTest {
        val text = flow(happy, wrongEnd)
        writeTestFile("flowchecks/walknull/shop.zdl", shopZdl)
        val zfl = writeTestFile("flowchecks/walknull/order.zfl", text)
        val raw = server().opened(zfl, text).flowWalk(zfl)

        assertTrue(!Regex(":\\s*null").containsMatchIn(raw), "no JSON null in $raw")
        val findings = json(raw)["variants"]!!.jsonArray.flatMap { it.jsonObject["findings"]!!.jsonArray }.map { it.jsonObject }
        assertTrue(findings.isNotEmpty() && findings.all { it["command"] == null || it["command"] !is kotlinx.serialization.json.JsonNull })
    }
}
