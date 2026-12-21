package io.zenwave360.lsp.core

import io.zenwave360.lsp.core.contracts.Diagnostic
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The diagnostics and the requests about a flow share what they work out (spec:dsl-kotlin/flow-explorer#fx-r9, #fx-r14), never past a
 * change of what they read (spec:dsl-kotlin/state-machines#fv-r2), and the requests are answered before the walk.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ZflSharedChecksTest {

    private val http = object : AbsoluteHttpFetch {
        override suspend fun exchange(url: String) =
            if (url == "https://models.example/shop.zdl") AbsoluteHttpExchange(200, null, zdl) else AbsoluteHttpExchange(404, null, "")
    }

    private fun server() = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule(), ZflLanguageModule()),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
        absoluteHttp = http,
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

        assertTrue(module.prepareLinkDiagnostics(document, model, related()))
        val first = explored()
        val walk = assertNotNull(module.walk(document, model, related(), null).walk)
        module.linkDiagnostics(document, model, related())
        assertFalse(module.prepareLinkDiagnostics(document, model, related()), "the walk is done")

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

    // ---- the order of the answers

    /** A server with the flow and its ZDL open: with nothing to read, the time of these tests is only that of their waits. */
    private fun opened(uri: String) = server().apply {
        open(snapshot("file:///order/shop.zdl", zdl))
        open(snapshot(uri, flow()))
    }

    private suspend fun TestScope.checked(server: ZenwaveLanguageServer, uri: String): Long {
        assertNotNull(server.diagnosticsWithLinks(uri))
        return currentTime
    }

    @Test
    fun theCheckOfAFlowWaitsForTheRequestsThatFollowAnEditOnlyWhenSomeoneAsks() = runTest {
        val uri = "file:///order/order.zfl"
        val server = opened(uri)
        val opened = checked(server, uri)
        assertTrue(opened >= 300, "a client that opens the flow may ask next: $opened ms")
        server.change(uri, flow() + "\n", 2)
        val unasked = checked(server, uri)
        assertTrue(unasked - opened <= 50, "no one asked: the diagnostics do not wait")
        server.flowExploration(uri)
        assertEquals(unasked, checked(server, uri), "nothing changed: there is nothing to wait for, nor a sign that no one asks")

        val edited = currentTime
        server.change(uri, flow() + "\n\n", 3)
        val published = async { checked(server, uri) }
        delay(300) // the client asks after its own pause, one request after the other
        server.flowExploration(uri)
        delay(100)
        server.flowStateGraph(uri)
        delay(100)
        server.flowTrace(uri, stateId = "s0")
        val answered = currentTime

        assertTrue(published.await() > answered, "the walk came before the last answer")
        assertTrue(currentTime - edited < 1_000, "and soon after it: ${currentTime - edited} ms")
    }

    @Test
    fun aCheckThatWaitsForRequestsEndsWhenANewerOneStarts() = runTest {
        val uri = "file:///order/order.zfl"
        val server = opened(uri)
        server.flowExploration(uri)
        val older = async { server.diagnosticsWithLinks(uri) }
        delay(100)
        assertTrue(older.isActive)

        server.change(uri, flow() + "\n", 2)
        val newer = async { server.diagnosticsWithLinks(uri) }

        assertNull(older.await())
        assertNotNull(newer.await())
    }

    @Test
    fun aClientThatNeverStopsAskingStillGetsTheDiagnostics() = runTest {
        val uri = "file:///order/order.zfl"
        val server = opened(uri)
        val asking = async { while (true) { server.flowExploration(uri); delay(100) } }

        assertNotNull(server.diagnosticsWithLinks(uri))
        asking.cancel()
    }
}
