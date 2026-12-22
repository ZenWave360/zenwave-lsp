package io.zenwave360.lsp.core

import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.LanguageModule
import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.RelatedDocuments
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.resource.AbsoluteHttpExchange
import io.zenwave360.lsp.core.resource.AbsoluteHttpFetch
import io.zenwave360.lsp.core.resource.ZenwaveResourceSettings
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * The diagnostics and the requests about a flow share what they work out (spec:dsl-kotlin/flow-explorer#fx-r9, #fx-r14), never past a
 * change of what they read (spec:dsl-kotlin/state-machines#fv-r2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ZflSharedChecksTest {

    private val http = object : AbsoluteHttpFetch {
        override suspend fun exchange(url: String) =
            if (url == "https://models.example/shop.zdl") AbsoluteHttpExchange(200, null, zdl) else AbsoluteHttpExchange(404, null, "")
    }

    private fun server(zfl: LanguageModule = ZflLanguageModule(), time: TimeSource = TimeSource.Monotonic) = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule(), zfl),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
        absoluteHttp = http,
        timeSource = time,
    )

    private fun snapshot(uri: String, text: String, version: Int = 1) = DocumentSnapshot(DocumentRef(uri, uri.substringAfterLast('.'), version), text)

    private val zdl = """
        @aggregate
        @lifecycle(field: status, initial: CREATED)
        entity Order {
            orderId String required unique
            status OrderStatus
        }
        enum OrderStatus { CREATED, CONFIRMED, CANCELLED }
        input OrderInput { orderId String }
        service OrderService for (Order) {
            @transition(to: CREATED)
            placeOrder(OrderInput) Order withEvents OrderPlaced
            @transition(from: CREATED, to: CONFIRMED)
            confirmOrder(OrderInput) Order withEvents OrderConfirmed
        }
        event OrderPlaced { orderId String }
        event OrderConfirmed { orderId String }
    """.trimIndent()

    /** The order can no longer be confirmed from the state it is in. */
    private val changedZdl = zdl.replace("from: CREATED, to: CONFIRMED", "from: CANCELLED, to: CONFIRMED")

    private fun flow(zdl: String = "shop.zdl", end: String = "CONFIRMED") = """
        systems {
            @zdl("$zdl")
            Shop { service OrderService { commands: placeOrder, confirmOrder } }
        }
        flow OrderFlow {
            view OrderView by Order.orderId { Order }
            start PlaceOrder { orderId String }
            when PlaceOrder do placeOrder {
                service Shop.OrderService
                emits OrderPlaced
            }
            when OrderPlaced do confirmOrder {
                service Shop.OrderService
                emits OrderConfirmed
            }
            end { completed: OrderConfirmed { Order: $end } }
        }
    """.trimIndent()

    private class Answers(val exploration: String, val graph: String, val walk: String, val diagnostics: List<Diagnostic>)

    private suspend fun answers(server: ZenwaveLanguageServer, uri: String) = Answers(
        server.flowExploration(uri), server.flowStateGraph(uri), server.flowWalk(uri), assertNotNull(server.diagnosticsWithLinks(uri)),
    )

    /** What [server], which has checked the flow before, answers now is what one that never did answers. */
    private suspend fun assertAsNew(server: ZenwaveLanguageServer, new: ZenwaveLanguageServer, uri: String): Answers {
        val now = answers(server, uri)
        val expected = answers(new, uri)
        assertEquals(expected.exploration, now.exploration)
        assertEquals(expected.graph, now.graph)
        assertEquals(expected.walk, now.walk)
        assertEquals(expected.diagnostics, now.diagnostics)
        return now
    }

    private fun assertAllChanged(before: Answers, after: Answers) {
        assertNotEquals(before.exploration, after.exploration)
        assertNotEquals(before.graph, after.graph)
        assertNotEquals(before.walk, after.walk)
        assertNotEquals(before.diagnostics, after.diagnostics)
    }

    @Test
    fun theDiagnosticsAndTheRequestsShareOneExplorationAndOneWalk() {
        val module = ZflLanguageModule()
        val document = snapshot("file:///w/order.zfl", flow())
        val model = module.parse(document).model
        fun related() = RelatedDocuments(mapOf("file:///w/shop.zdl" to snapshot("file:///w/shop.zdl", zdl)))
        fun explored(semantics: Map<String, String>? = null, checks: List<String>? = null) =
            module.explore(document, model, related(), null, semantics, checks).exploration

        val first = explored()
        val walk = assertNotNull(module.walk(document, model, related(), null).walk)
        module.linkDiagnostics(document, model, related())

        assertSame(first, explored())
        assertSame(first, explored(semantics = mapOf("retryBound" to "2")), "a switch asked for at its default")
        assertSame(first, explored(checks = listOf("E8", "E7", "E6", "E5", "E4", "E3", "E2", "E1")), "every check by name")
        assertSame(walk, module.walk(document, model, related(), "OrderFlow").walk)
        assertTrue(first !== explored(semantics = mapOf("retryBound" to "3")))
        assertTrue(first !== explored(checks = emptyList()))
    }

    @Test
    fun anEditOfTheFlowDropsWhatWasShared() = runTest {
        writeTestFile("shared/zfl/shop.zdl", zdl)
        val uri = writeTestFile("shared/zfl/order.zfl", flow())
        val server = server().apply { open(snapshot(uri, flow())) }
        val before = answers(server, uri)

        val edited = "\n" + flow(end = "CANCELLED")
        server.change(uri, edited, 2)

        assertAllChanged(before, assertAsNew(server, server().apply { open(snapshot(uri, edited)) }, uri))
    }

    @Test
    fun aChangeOfALinkedZdlInTheEditorOrOnDiskDropsWhatWasShared() = runTest {
        val zdlUri = writeTestFile("shared/zdl/shop.zdl", zdl)
        val uri = writeTestFile("shared/zdl/order.zfl", flow())
        val server = server().apply { open(snapshot(uri, flow())) }
        val before = answers(server, uri)

        writeTestFile("shared/zdl/shop.zdl", changedZdl)
        val onDisk = assertAsNew(server, server().apply { open(snapshot(uri, flow())) }, uri)
        assertAllChanged(before, onDisk)

        server.open(snapshot(zdlUri, zdl))
        assertEquals(before.exploration, answers(server, uri).exploration, "the editor's text wins over the file")
        server.change(zdlUri, changedZdl, 2)
        assertAllChanged(before, assertAsNew(server, server().apply { open(snapshot(uri, flow())) }, uri))
        server.change(zdlUri, zdl, 3)
        server.close(zdlUri)
        assertEquals(onDisk.exploration, answers(server, uri).exploration, "what was not saved is gone")
    }

    @Test
    fun aChangeOfTheConfigurationThatReachesAnotherZdlDropsWhatWasShared() = runTest {
        val text = flow(zdl = "https://models.example/shop.zdl")
        val uri = writeTestFile("shared/config/order.zfl", text)
        val server = server().apply { open(snapshot(uri, text)) }
        val before = answers(server, uri)

        val allowed = ZenwaveResourceSettings(allowedDomains = listOf("models.example"))
        server.applyResourceSettings(allowed)
        val new = server().apply { applyResourceSettings(allowed); open(snapshot(uri, text)) }
        assertAllChanged(before, assertAsNew(server, new, uri))

        server.applyResourceSettings(ZenwaveResourceSettings())
        val again = answers(server, uri)
        assertEquals(before.exploration, again.exploration)
        assertEquals(before.diagnostics, again.diagnostics)
    }

    // ---- which check is published, and when

    /** A server with the flow and its ZDL open: with nothing to read, the time of these tests is only that of their pauses. */
    private fun TestScope.opened(uri: String, module: LanguageModule = ZflLanguageModule()) = server(module, testTimeSource).apply {
        open(snapshot("file:///order/shop.zdl", zdl))
        open(snapshot(uri, flow()))
    }

    /** A check as the servers make it after an edit. */
    private suspend fun ZenwaveLanguageServer.checkedAfterPause(uri: String, check: Int): List<Diagnostic>? {
        var result: List<Diagnostic>? = null
        publishDiagnosticsWithLinks(uri, check, 250.milliseconds) { result = it }
        return result
    }

    @Test
    fun aCheckFromBeforeACloseSaysNothingAboutTheDocumentOpenedAgain() = runTest {
        val uri = "file:///order/order.zfl"
        val server = opened(uri)
        val older = async { server.checkedAfterPause(uri, server.beginLinkCheck(uri)) }
        delay(120)

        server.close(uri)
        server.open(snapshot(uri, flow(end = "CANCELLED")))
        val newer = async { server.diagnosticsWithLinks(uri) }

        assertNull(older.await())
        assertTrue(assertNotNull(newer.await()).any { "CANCELLED" in it.message })
    }

    @Test
    fun aCheckFromBeforeACloseSaysNothingHoweverLongTheDocumentOpenedAgainWaits() = runTest {
        val uri = "file:///order/order.zfl"
        val time = TestTimeSource()
        lateinit var server: ZenwaveLanguageServer
        val zfl = ZflLanguageModule()
        var newer = 0
        // while the walk runs, the flow is closed, fixed and opened again, and waits for its own check
        server = server(object : LanguageModule by zfl {
            override fun linkDiagnostics(snapshot: DocumentSnapshot, parsedArtifact: Any?, related: RelatedDocuments): List<Diagnostic> =
                zfl.linkDiagnostics(snapshot, parsedArtifact, related).also {
                    if (newer == 0) {
                        server.close(uri)
                        server.open(snapshot(uri, flow()))
                        newer = server.beginLinkCheck(uri)
                        time += 3.seconds
                    }
                }
        }, time)
        server.open(snapshot("file:///order/shop.zdl", zdl))
        server.open(snapshot(uri, flow(end = "CANCELLED")))

        assertNull(server.diagnosticsWithLinks(uri))
        assertTrue(assertNotNull(server.diagnosticsWithLinks(uri, newer)).none { it.code == "zfl.walk" })
    }

    @Test
    fun aCheckOfAClosedDocumentPublishesNothing() = runTest {
        val uri = "file:///order/order.zfl"
        val server = opened(uri)
        val check = server.beginLinkCheck(uri)
        val waiting = async { server.checkedAfterPause(uri, check) }
        delay(100)
        server.close(uri)

        assertNull(waiting.await())
        assertTrue(server.beginLinkCheck(uri) > check, "a number is not given twice")
    }

    /** When what the ZDLs say is published while someone edits every [every] ms for [total], asking for the exploration 300 ms after an edit. */
    private suspend fun TestScope.publishedWhileTyping(every: Long, total: Long): List<Long> {
        val uri = "file:///order/order.zfl"
        val server = opened(uri)
        val published = mutableListOf(currentTime)
        for (edit in 1..(total / every).toInt()) {
            server.change(uri, flow() + "\n".repeat(edit), edit + 1)
            val check = server.beginLinkCheck(uri)
            launch { if (server.checkedAfterPause(uri, check) != null) published += currentTime }
            launch { delay(300); server.flowExploration(uri) }
            delay(every)
        }
        published += currentTime
        return published
    }

    @Test
    fun someoneWhoKeepsTypingWithTheStateGraphOpenStillGetsWhatTheZdlsSay() = runTest {
        val published = publishedWhileTyping(every = 400, total = 8_000)

        assertTrue(published.zipWithNext { a, b -> b - a }.all { it <= 400 }, "every pause is long enough for a check: $published")
    }

    @Test
    fun someoneWhoTypesFasterThanTheChecksWaitStillGetsWhatTheZdlsSay() = runTest {
        val published = publishedWhileTyping(every = 100, total = 8_000)

        assertTrue(published.zipWithNext { a, b -> b - a }.all { it <= 2_200 }, "published at $published")
        assertTrue(published.size in 5..7, "and a burst is not checked at every key: $published")
    }

    @Test
    fun aCheckThatTakesLongerThanThePauseBetweenEditsIsPublishedOnTheLinesOfTheTextItIsNow() = runTest {
        val uri = "file:///order/order.zfl"
        val text = flow(end = "CANCELLED")
        var typing = true
        lateinit var server: ZenwaveLanguageServer
        val zfl = ZflLanguageModule()
        var version = 1
        // someone types while the walk runs
        server = opened(uri, object : LanguageModule by zfl {
            override fun linkDiagnostics(snapshot: DocumentSnapshot, parsedArtifact: Any?, related: RelatedDocuments): List<Diagnostic> =
                zfl.linkDiagnostics(snapshot, parsedArtifact, related).also {
                    if (typing) { server.change(uri, "\n".repeat(version) + text, ++version); server.beginLinkCheck(uri) }
                }
        })
        server.change(uri, text, 1)
        val early = server.beginLinkCheck(uri)
        assertNull(server.diagnosticsWithLinks(uri, early), "the next check comes soon")
        delay(3_000)
        val late = assertNotNull(server.diagnosticsWithLinks(uri, server.beginLinkCheck(uri)), "it has been away for too long")

        val now = "\n".repeat(version - 1) + text
        typing = false
        val again = assertNotNull(server.diagnosticsWithLinks(uri))
        assertTrue(late.any { it.code == "zfl.walk" })
        assertEquals(again.filter { it.code == "zfl.walk" }.map { it.range }, late.filter { it.code == "zfl.walk" }.map { it.range })
        assertTrue(late.filter { it.code == "zfl.walk" }.all { "CANCELLED" in now.lines()[it.range.start.line] })
    }

    @Test
    fun whatTheZdlsSaidStaysOnItsLinesUntilTheNextCheck() = runTest {
        val uri = "file:///order/order.zfl"
        val text = flow(end = "CANCELLED")
        val server = opened(uri)
        server.change(uri, text, 2)
        fun shown() = server.diagnosticsBeforeLinkCheck(uri)
        assertTrue(shown().none { it.code == "zfl.walk" }, "nothing was found yet")
        val found = assertNotNull(server.diagnosticsWithLinks(uri)).filter { it.code == "zfl.walk" }
        assertTrue(found.isNotEmpty())

        server.change(uri, "// a\n// b\n$text", 3)
        val moved = shown().filter { it.code == "zfl.walk" }
        assertEquals(found.map { it.message to it.range.start.line + 2 }, moved.map { it.message to it.range.start.line })
        assertEquals(moved.map { it.range }, server.diagnosticsWithLinks(uri)!!.filter { it.code == "zfl.walk" }.map { it.range })

        server.change(uri, "// a\n// b\n" + text.replace("Order: CANCELLED", "Order:  CANCELLED") + "\n// c", 4)
        assertTrue(shown().none { it.code == "zfl.walk" }, "its line changed")

        server.diagnosticsWithLinks(uri)
        server.close(uri)
        server.open(snapshot(uri, text))
        assertTrue(shown().none { it.code == "zfl.walk" }, "it was closed")
    }

    @Test
    fun aMissingZdlStaysReportedWhileSomeoneTypesElsewhere() = runTest {
        val text = flow(zdl = "nowhere.zdl")
        val uri = writeTestFile("shared/missing/order.zfl", text)
        val server = server().apply { open(snapshot(uri, text)) }
        val missing = assertNotNull(server.diagnosticsWithLinks(uri)).single { it.code == "zfl.zdl-not-found" }

        server.change(uri, "$text\n// typing", 2)

        assertEquals(missing, server.diagnosticsBeforeLinkCheck(uri).single { it.code == "zfl.zdl-not-found" })
    }

    @Test
    fun closingADocumentDropsWhatWasWorkedOutForItAndKeepsWhatAnotherOneShares() = runTest {
        val module = ZflLanguageModule()
        val first = "file:///order/order.zfl"
        val second = "file:///order/other.zfl"
        val server = opened(first, module)
        server.open(snapshot(second, flow() + "\n"))
        answers(server, second)
        val alone = module.explorations.size()
        answers(server, first)
        assertTrue(module.explorations.size() > alone)

        server.close(first)
        assertEquals(alone, module.explorations.size())
        val shared = module.explorations.zdl(second, zdl)
        assertSame(shared, module.explorations.zdl(second, zdl))

        server.close(second)
        assertEquals(0, module.explorations.size())
    }

    @Test
    fun aRequestThatEndsAfterItsDocumentClosedLeavesNothing() = runTest {
        val zfl = ZflLanguageModule()
        val uri = "file:///order/order.zfl"
        lateinit var server: ZenwaveLanguageServer
        server = opened(uri, object : LanguageModule by zfl {
            override fun linkDiagnostics(snapshot: DocumentSnapshot, parsedArtifact: Any?, related: RelatedDocuments): List<Diagnostic> {
                server.close(uri)
                return zfl.linkDiagnostics(snapshot, parsedArtifact, related)
            }
        })

        assertNull(server.diagnosticsWithLinks(uri))
        assertEquals(0, zfl.explorations.size())
    }
}
