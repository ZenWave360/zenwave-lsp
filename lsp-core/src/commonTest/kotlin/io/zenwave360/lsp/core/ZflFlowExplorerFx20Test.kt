package io.zenwave360.lsp.core

import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.Range
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * FX/20: the explorer's new switches as parameters, the graph and finding JSON of FX-R17 and FX-R19, the stories in the diagnostics
 * (spec:dsl-kotlin/flow-explorer#fx-r19) and the `may fail` inlay hint of `call … returns` (spec:dsl-kotlin/zfl-language#zfl-x6).
 */
class ZflFlowExplorerFx20Test {

    private fun server() = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule(), ZflLanguageModule()),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
    )

    private fun ZenwaveLanguageServer.opened(uri: String, text: String): ZenwaveLanguageServer {
        open(DocumentSnapshot(DocumentRef(uri, uri.substringAfterLast('.'), 1), text))
        return this
    }

    private val stockZdl = """
        @aggregate
        @lifecycle(field: status, initial: RESERVED)
        entity Reservation { orderId String required unique  status ReservationStatus }
        enum ReservationStatus { RESERVED, RELEASED }
        input StockInput { orderId String }
        service StockService for (Reservation) {
            @transition(to: RESERVED)
            reserve(StockInput) Reservation
            @transition(from: RESERVED, to: RELEASED)
            release(StockInput) Reservation
            @transition(from: RESERVED, to: RELEASED)
            expire(StockInput) Reservation
        }
    """.trimIndent()

    private val payZdl = """
        @aggregate
        @lifecycle(field: status, initial: STARTED)
        entity Payment { orderId String required unique  status PaymentStatus }
        enum PaymentStatus { STARTED, DONE }
        input PayInput { orderId String }
        service PayService for (Payment) {
            @transition(to: STARTED)
            pay(PayInput) Payment
            getPayment(PayInput) Payment? | PaymentLookupFailed | PaymentGone
        }
    """.trimIndent()

    private fun flow(stock: String, pay: String, unless: String = "") = """
        systems {
            @zdl("$stock")
            Stock { service StockService { commands: reserve, release, expire } }
            @zdl("$pay")
            Pay { service PayService { commands: pay, getPayment } }
        }
        flow F {
            view V by Reservation.orderId { Reservation Payment.orderId }
            start Go { orderId String }
            when Go do reserve {
                service Stock.StockService
                emits Reserved
            }
            when Reserved do pay {
                service Pay.PayService
                emits Paid
            }
            timer after Reserved "10 minutes" $unless do expire {
                service Stock.StockService
                call getPayment returns Payment
                on { Payment: not none } noop("payment owns the end")
                emits Expired
            }
            do getPayment {
                service Pay.PayService
            }
            end {
                paid: Paid { Reservation: RESERVED }
                expired: Expired { Reservation: RELEASED }
            }
        }
    """.trimIndent()

    private val qualifiedFlow = flow("stock.zdl", "pay.zdl")
        .replace("call getPayment returns Payment", "call Pay.PayService.getPayment returns Payment")
        .replace(Regex("""\s*do getPayment \{[^}]*\}"""), "") // a qualified call names a command the flow does not declare

    private suspend fun openedQualified(name: String): Pair<ZenwaveLanguageServer, String> {
        writeTestFile("fx20/$name/stock.zdl", stockZdl)
        writeTestFile("fx20/$name/pay.zdl", payZdl)
        val zfl = writeTestFile("fx20/$name/order.zfl", qualifiedFlow)
        return server().opened(zfl, qualifiedFlow) to zfl
    }

    private suspend fun opened(name: String): Pair<ZenwaveLanguageServer, String> {
        val stock = writeTestFile("fx20/$name/stock.zdl", stockZdl)
        val pay = writeTestFile("fx20/$name/pay.zdl", payZdl)
        val text = flow(stock.substringAfterLast('/'), pay.substringAfterLast('/'))
        val zfl = writeTestFile("fx20/$name/order.zfl", text)
        return server().opened(zfl, text) to zfl
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun everySwitchOfTheExplorerIsAParameter() = runTest {
        val (server, zfl) = opened("switches")
        val switches = mapOf(
            "unlessRace" to "true", "ruleChoice" to "perStep", "crossContextRead" to "stale",
            "joinOrdered" to "true", "joinFires" to "perPair", "joinEventAlsoSingle" to "false", "halfJoinAtRest" to "alwaysWarn",
            "afterAsyncCall" to "sameStep",
        )

        val result = json(server.flowExploration(zfl, semantics = switches))

        val used = result["semantics"]!!.jsonObject
        switches.forEach { (name, value) ->
            assertEquals(value, used[name]!!.jsonPrimitive.content, name)
        }
    }

    @Test
    fun anUnknownValueOfTheNewSwitchesIsInvalidParams() = runTest {
        val (server, zfl) = opened("invalid")

        // asyncCall has one value (FX-S3), so it is fixed: a switch the explorer cannot change is not a parameter
        listOf("asyncCall" to "ownStep", "unlessRace" to "maybe", "ruleChoice" to "never", "crossContextRead" to "fresh", "joinOrdered" to "2", "afterAsyncCall" to "later").forEach { (name, value) ->
            val failure = assertFailsWith<InvalidRequestParamsException>(name) { server.flowExploration(zfl, semantics = mapOf(name to value)) }
            assertTrue(failure.message!!.startsWith("semantics: "), failure.message)
        }
    }

    @Test
    fun theStateGraphCarriesTheMembersAndTheWholeStateOfEveryStepAndNode() = runTest {
        val (server, zfl) = opened("graph")

        val graph = json(server.flowStateGraph(zfl))

        val members = graph["members"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Reservation", "Payment"), members.map { it["name"]!!.jsonPrimitive.content })
        assertEquals(listOf("RESERVED", "RELEASED"), members[0]["states"]!!.jsonArray.map { it.jsonPrimitive.content }.takeLast(2))
        val edges = graph["edges"]!!.jsonArray.map { it.jsonObject }
        assertTrue(edges.all { "diff" in it && "flowNodes" in it && "flowEdges" in it })
        val noop = edges.firstOrNull { "noop" in it }
        assertEquals("payment owns the end", noop?.get("noop")?.jsonObject?.get("reason")?.jsonPrimitive?.content)
        assertTrue(graph["nodes"]!!.jsonArray.all { "members" in it.jsonObject && "atRest" in it.jsonObject })
    }

    @Test
    fun unlessRaceIsOffByDefaultAndListedWhenTurnedOn() = runTest {
        val (server, zfl) = opened("race")

        assertEquals(null, json(server.flowStateGraph(zfl))["semantics"]!!.jsonObject["unlessRace"])
        assertEquals("true", json(server.flowStateGraph(zfl, semantics = mapOf("unlessRace" to "true")))["semantics"]!!.jsonObject["unlessRace"]!!.jsonPrimitive.content)
        assertEquals(null, json(server.flowExploration(zfl, semantics = mapOf("unlessRace" to "false")))["semantics"]!!.jsonObject["unlessRace"])
    }

    @Test
    fun aDiagnosticShowsWhatHappensAndTheRestIsRelatedInformation() = runTest {
        val (server, zfl) = opened("story")
        val finding = json(server.flowExploration(zfl))["starts"]!!.jsonArray.flatMap { it.jsonObject["findings"]?.jsonArray.orEmpty() }
            .map { it.jsonObject }.first { it["story"] != null && it["trace"] != null }
        val story = finding["story"]!!.jsonObject

        val diagnostic = server.diagnosticsWithLinks(zfl).orEmpty().first { it.code == "zfl.explore.${finding["check"]!!.jsonPrimitive.content}" }

        assertTrue(diagnostic.message.startsWith(story["what"]!!.jsonPrimitive.content), diagnostic.message)
        assertTrue(diagnostic.relatedInformation.any { it.message == "how: ${story["how"]!!.jsonPrimitive.content}" })
        assertTrue(diagnostic.relatedInformation.any { it.message == "expected: ${story["expected"]!!.jsonPrimitive.content}" })
    }

    @Test
    fun aCallThatReturnsHasAMayFailHintAtTheEndOfItsLine() = runTest {
        val (server, zfl) = opened("hints")
        val lines = flowText(zfl).lines()
        val callLine = lines.indexOfFirst { "call getPayment returns Payment" in it }

        val hints = server.inlayHints(zfl)

        val hint = hints.single()
        assertEquals("may fail: PaymentLookupFailed, PaymentGone", hint.label)
        assertEquals(callLine, hint.position.line)
        assertEquals(lines[callLine].trimEnd().length, hint.position.character)
        assertEquals(emptyList(), server.inlayHints(zfl, io.zenwave360.lsp.core.contracts.Range(io.zenwave360.lsp.core.contracts.Position(0, 0), io.zenwave360.lsp.core.contracts.Position(callLine - 1, 0))))
    }

    private fun flowText(uri: String): String = flow("stock.zdl", "pay.zdl").also { check(uri.isNotEmpty()) }

    @Test
    fun aQualifiedCallResolvesWithoutFalseDiagnosticsAndTheUnhandledFailuresAreAnInformation() = runTest {
        val (server, zfl) = openedQualified("qualified")

        val diagnostics = server.diagnosticsWithLinks(zfl).orEmpty()

        assertEquals(emptyList(), diagnostics.filter { it.severity == io.zenwave360.lsp.core.contracts.DiagnosticSeverity.ERROR }.map { it.message })
        assertEquals(emptyList(), diagnostics.filter { "unknown action" in it.message || "has no service" in it.message || "which the flow declares" in it.message }.map { it.message })
        val info = diagnostics.single { "which may fail" in it.message }
        assertEquals(io.zenwave360.lsp.core.contracts.DiagnosticSeverity.INFO, info.severity)
        assertTrue("'expire' calls 'Pay.PayService.getPayment', which may fail: PaymentLookupFailed, PaymentGone, and no 'on' of the call handles it." in info.message, info.message)
        assertEquals("may fail: PaymentLookupFailed, PaymentGone", server.inlayHints(zfl).single().label)
        assertEquals("F", json(server.flowExploration(zfl))["flow"]!!.jsonPrimitive.content)
    }

    @Test
    fun theUnqualifiedFlowAlsoGetsTheInformation() = runTest {
        val (server, zfl) = opened("unhandled")

        assertTrue(server.diagnosticsWithLinks(zfl).orEmpty().any { "which may fail: PaymentLookupFailed, PaymentGone" in it.message && it.severity == io.zenwave360.lsp.core.contracts.DiagnosticSeverity.INFO })
    }

    @Test
    fun theVariantIdsOfTheWalkAreThoseOfTheEventFlowViews() = runTest {
        val (server, zfl) = opened("variants")

        val viewIds = server.eventFlowViews(zfl).variants.map { it.id }
        val walkIds = json(server.flowWalk(zfl))["variants"]!!.jsonArray.map { it.jsonObject["variantId"]!!.jsonPrimitive.content }

        assertEquals(viewIds.size, viewIds.toSet().size, "ids are unique: $viewIds")
        assertTrue(walkIds.all { it in viewIds }, "walk $walkIds, views $viewIds")
    }

    private suspend fun opened(name: String, text: String, payText: String = payZdl): Pair<ZenwaveLanguageServer, String> {
        writeTestFile("fx20/$name/stock.zdl", stockZdl)
        writeTestFile("fx20/$name/pay.zdl", payText)
        val zfl = writeTestFile("fx20/$name/order.zfl", text)
        return server().opened(zfl, text) to zfl
    }

    private val adminZdl = payZdl + "\n" + """
        @aggregate
        entity Audit { orderId String }
        service AdminService for (Audit) {
            getPayment(PayInput) Payment? | AdminOnly
        }
    """.trimIndent()

    @Test
    fun theHintOfAnUnqualifiedCallIsOfTheServiceItsCommandDeclares() = runTest {
        val text = flow("stock.zdl", "pay.zdl").replace(Regex("""(do getPayment \{\s*service Pay\.)PayService"""), "$1AdminService")
        val (server, zfl) = opened("service", text, adminZdl)

        assertEquals(listOf("may fail: AdminOnly"), server.inlayHints(zfl).map { it.label })
    }

    @Test
    fun aMethodMissingFromItsOwnSystemIsNotLookedForInAnother() = runTest {
        val text = flow("stock.zdl", "pay.zdl").replace(Regex("""(do getPayment \{\s*service )Pay\.PayService"""), "$1Stock.StockService")
        val (server, zfl) = opened("othersystem", text)

        assertEquals(emptyList(), server.inlayHints(zfl).map { it.label })
    }

    private val undeclaredFlow = flow("stock.zdl", "pay.zdl").replace(Regex("""\s*do getPayment \{[^}]*\}"""), "")

    @Test
    fun anUnqualifiedCallToACommandTheFlowDoesNotDeclareIsOneErrorWithoutHint() = runTest {
        val (server, zfl) = opened("undeclared", undeclaredFlow)

        val error = server.diagnosticsWithLinks(zfl).orEmpty().single { it.severity == DiagnosticSeverity.ERROR }

        assertEquals("Action 'expire' calls unknown action 'getPayment'.", error.message)
        assertEquals("zfl.semantic", error.code)
        val callLine = undeclaredFlow.lines().indexOfFirst { "call getPayment" in it }
        val start = undeclaredFlow.lines()[callLine].indexOf("getPayment")
        assertEquals(Range(Position(callLine, start), Position(callLine, start + "getPayment".length)), error.range)
        assertEquals(emptyList(), server.inlayHints(zfl).map { it.label })
    }

    @Test
    fun aFlowWithAnUnknownActionCanStillBeExploredAndOrganized() = runTest {
        val (server, zfl) = opened("undeclaredserved", undeclaredFlow)

        assertEquals("F", json(server.flowExploration(zfl))["flow"]!!.jsonPrimitive.content)
        assertTrue(server.organizeZflServices(zfl) != null)
    }

    @Test
    fun aMissingZdlThatOnlyAQualifiedCallUsesMakesTheExplorationIncomplete() = runTest {
        val text = qualifiedFlow.replace(Regex("""\s*when Reserved do pay \{[^}]*\}"""), "").replace("pay.zdl", "missing.zdl")
            .replace("paid: Paid", "paid: Reserved")
        val (server, zfl) = opened("qualifiedmissing", text)

        val incomplete = server.diagnosticsWithLinks(zfl).orEmpty().single { it.code == "zfl.explore.incomplete" }

        assertTrue("system Pay has no readable ZDL" in incomplete.message, incomplete.message)
    }

    @Test
    fun anAsyncCallHasNoMayFailHint() = runTest {
        val (server, zfl) = opened("async", flow("stock.zdl", "pay.zdl").replace("call getPayment", "async call getPayment"))

        assertEquals(emptyList(), server.inlayHints(zfl).map { it.label })
    }

    @Test
    fun twoCallsOnOneLineShareAHintWithTheFailuresOfBoth() = runTest {
        val call = "call getPayment returns Payment"
        val (server, zfl) = opened("oneline", flow("stock.zdl", "pay.zdl").replace(call, "call release returns Reservation $call").replace("do getPayment {", "do release {\n        service Stock.StockService\n    }\n    do getPayment {"))
        assertEquals(listOf("may fail: PaymentLookupFailed, PaymentGone"), server.inlayHints(zfl).map { it.label })

        val (both, bothZfl) = opened("onelineboth", flow("stock.zdl", "pay.zdl").replace(call, "$call call pay returns Payment"), payZdl.replace("pay(PayInput) Payment", "pay(PayInput) Payment | PaymentGone | CardRefused"))
        assertEquals(listOf("may fail: PaymentLookupFailed, PaymentGone, CardRefused"), both.inlayHints(bothZfl).map { it.label })
    }

    private val flowWithoutService = flow("stock.zdl", "pay.zdl").replace(Regex("""do getPayment \{[^}]*\}"""), "do getPayment {\n    }")

    @Test
    fun theHintOfACommandWithoutAServiceIsOfTheOnlyMethodWithItsNameAsTheLinterSays() = runTest {
        val (server, zfl) = opened("noservice", flowWithoutService)

        assertTrue(server.diagnosticsWithLinks(zfl).orEmpty().any { "which may fail: PaymentLookupFailed, PaymentGone," in it.message })
        assertEquals(listOf("may fail: PaymentLookupFailed, PaymentGone"), server.inlayHints(zfl).map { it.label })
    }

    @Test
    fun aCommandWithoutAServiceThatTwoServicesHaveGetsNoHint() = runTest {
        val (server, zfl) = opened("noservicetwo", flowWithoutService, adminZdl)

        assertEquals(emptyList(), server.inlayHints(zfl).map { it.label })
    }

    @Test
    fun theHintListsTheErrorsOfTheFailureOutcomesTooAsTheLinterDoes() = runTest {
        val failing = payZdl.replace("getPayment(PayInput)", "@failure(error: PaymentHeld)\n    getPayment(PayInput)")
        val (server, zfl) = opened("failure", flow("stock.zdl", "pay.zdl"), failing)

        assertTrue(server.diagnosticsWithLinks(zfl).orEmpty().any { "which may fail: PaymentLookupFailed, PaymentGone, PaymentHeld," in it.message })
        assertEquals(listOf("may fail: PaymentLookupFailed, PaymentGone, PaymentHeld"), server.inlayHints(zfl).map { it.label })
    }
}
