package io.zenwave360.lsp.core.eventmodel

import io.zenwave360.lsp.core.contracts.CodeAction
import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.Range
import io.zenwave360.lsp.core.index.BackgroundIndexSettings
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.WatchedFileChange
import io.zenwave360.lsp.core.platform.WatchedFileChangeKind
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

/** As VS Code writes it. */
private const val WS = "file:///c%3A/my%20work/dise%C3%B1o"
private const val MODEL = "$WS/em/a%20model.md"
private const val ZDL = "$WS/models/shop%20one.zdl"

/** Its command goes to the detail by default, and with [ui] to where it says. */
private fun zdl(ui: String = "", id: String = "urn:acme:shop") = """
config { id "$id" }
@aggregate entity Order { sku String }
@ui("/orders")
service OrderService for (Order) {
    @get listOrders() Order[]
    @get("/{id}") getOrder(id) Order
    /** ${"\uD83D\uDE80"} */ ${ui}placeOrder(Order) Order withEvents OrderPlaced
}
event OrderPlaced { sku String }
"""

/** After the command there is the list, or the view that it is given. */
private fun fence(view: String = "listOrders", screen: String = "Orders") =
    "# Order\n\n```mermaid\neventmodeling\n\ntf 01 ui Customer.Form\ntf 02 cmd Shop.placeOrder\ntf 03 evt Shop.OrderPlaced\ntf 04 rmo Shop.$view\ntf 05 ui Customer.$screen\n```\n"

/** The spec of what they say of a ZDL is spec:flows/navigation-map#nav-r17. */
class DestinationConflictTest {
    private fun TestScope.server(disk: Disk, vararg folders: String = arrayOf(WS), clock: () -> Double = { 0.0 }) = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule(), ZflLanguageModule()),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
        documentReader = disk,
        workspaceDirectories = disk,
        indexScope = backgroundScope,
        indexSettings = BackgroundIndexSettings(clock = clock, yielder = { yield() }),
    ).also {
        it.startBackgroundIndex(folders.toList())
        testScheduler.runCurrent()
        disk.read.clear()
    }

    private fun ZenwaveLanguageServer.open(uri: String, text: String, languageId: String = "zdl") = open(DocumentSnapshot(DocumentRef(uri, languageId, 1), text))

    private suspend fun ZenwaveLanguageServer.conflicts(uri: String = ZDL): List<Diagnostic> = assertNotNull(diagnosticsWithLinks(uri)).filter { it.code == "nav.destination-conflict" }

    private fun ZenwaveLanguageServer.fixes(): List<CodeAction> = codeActions(ZDL, Range(Position(0, 0), Position(100, 0)))

    private fun CodeAction.on(text: String): String = edits.sortedByDescending { it.range.start.line * 1000 + it.range.start.character }.fold(text) { done, edit ->
        val starts = done.lines().runningFold(0) { at, line -> at + line.length + 1 }
        done.replaceRange(starts[edit.range.start.line] + edit.range.start.character, starts[edit.range.end.line] + edit.range.end.character, edit.newText)
    }

    @Test
    fun aCommandThatGoesToAnotherScreenIsAtItsNameWithTheFixThatCorrectsIt() = runTest {
        val server = server(Disk(MODEL to fence(), ZDL to zdl("(")))
        server.open(ZDL, zdl())
        assertTrue(server.hasLinkCheck(ZDL))
        assertEquals(emptyList(), server.fixes(), "before the check")

        val conflict = server.conflicts().single()

        val lines = zdl().lines()
        assertEquals("placeOrder", lines[conflict.range.start.line].substring(conflict.range.start.character, conflict.range.end.character))
        assertEquals(listOf("zenwave", DiagnosticSeverity.WARNING, ZDL), listOf(conflict.source, conflict.severity, conflict.uri))
        val related = conflict.relatedInformation.single()
        assertEquals(FileUris.key(MODEL), related.uri)
        assertEquals("Shop.placeOrder", fence().lines()[related.range.start.line].substring(related.range.start.character, related.range.end.character))

        val fix = server.fixes().single()
        assertEquals(listOf(conflict), fix.diagnostics)
        assertEquals("quickfix" to false, fix.kind to fix.isPreferred)
        assertEquals(setOf(ZDL), fix.edits.map { it.uri }.toSet())
        assertEquals(emptyList(), server.codeActions(ZDL, Range(Position(0, 0), Position(1, 0))), "only at the command")
        val corrected = fix.on(zdl())
        assertEquals(zdl("@ui(onSuccess: \"redirect:ordersList\") "), corrected)
        server.change(ZDL, corrected, 2)
        assertEquals(emptyList(), server.conflicts())
        assertEquals(emptyList(), server.fixes())
    }

    /** spec:flows/project-spec#ps-r5 */
    @Test
    fun theEventModelsOfItsProjectCountFromARepositoryThatIsNotOpen() = runTest {
        val near = "file:///c%3A/my%20work/domain/em/order.md"
        fun disk(models: String) = Disk(near to fence(), ZDL to zdl(), "$WS/docs/project.md" to "---\nspec:\n  - from: ../domain\n    eventModels: $models\n  - zdl: models/*.zdl\n---\n")
        val disk = disk("em/*.md")
        val server = server(disk)
        server.open(ZDL, zdl())
        assertEquals(FileUris.key(near), server.conflicts().single().relatedInformation.single().uri)
        // Nobody tells of what changes there.
        disk.texts[FileUris.key(near)] = fence("getOrder", "Order")
        assertEquals(emptyList(), server.conflicts())

        val other = server(disk("em/other.md"))
        other.open(ZDL, zdl())
        assertEquals(emptyList(), other.conflicts())
    }

    @Test
    fun aFixOfAnOlderTextIsNotOffered() = runTest {
        val server = server(Disk(MODEL to fence()))
        server.open(ZDL, zdl())
        server.conflicts()

        server.change(ZDL, "\n" + zdl(), 2)

        assertEquals(1, server.diagnosticsAtOnce(ZDL)!!.count { it.code == "nav.destination-conflict" }, "it moves with its line")
        assertEquals(emptyList(), server.fixes())
        server.conflicts()
        assertEquals("\n" + zdl("@ui(onSuccess: \"redirect:ordersList\") "), server.fixes().single().on("\n" + zdl()))
        server.close(ZDL)
        server.open(ZDL, "\n" + zdl())
        assertEquals(emptyList(), server.fixes())
    }

    @Test
    fun itStaysWhileTheZdlIsBeingTypedWithAnError() = runTest {
        val server = server(Disk(MODEL to fence()))
        server.open(ZDL, zdl())
        server.conflicts()
        val broken = zdl().replace("event OrderPlaced {", "event {")

        server.change(ZDL, broken, 2)

        val atOnce = server.diagnosticsAtOnce(ZDL)!!
        assertEquals(1, atOnce.count { it.code == "nav.destination-conflict" })
        assertTrue(atOnce.any { it.severity == DiagnosticSeverity.ERROR })
        assertNull(server.diagnosticsWithLinks(ZDL), "nothing is published")
        assertEquals(emptyList(), server.fixes())
        server.change(ZDL, zdl(), 3)
        assertEquals(1, server.conflicts().size)
    }

    @Test
    fun itGoesAndComesWithTheEventModelsAndTheZflsOpenOrOnDisk() = runTest {
        val disk = Disk(MODEL to fence())
        val server = server(disk)
        server.open(ZDL, zdl())
        assertEquals(1, server.conflicts().size)
        fun onDisk(uri: String, text: String?, kind: WatchedFileChangeKind): List<String> {
            if (text == null) disk.texts.remove(FileUris.key(uri)) else disk.texts[FileUris.key(uri)] = text
            return server.workspaceFilesChanged(listOf(WatchedFileChange(uri, kind)))
        }

        server.open(MODEL, fence("getOrder", "Order"), "markdown")
        assertEquals(listOf(ZDL), server.openDocumentsLinking(MODEL))
        assertEquals(emptyList(), server.conflicts())
        server.change(MODEL, fence(), 2)
        assertEquals(MODEL, server.conflicts().single().relatedInformation.single().uri)
        // The last fence goes: it was an event model.
        server.change(MODEL, "# Order\n", 3)
        assertEquals(listOf(ZDL), server.openDocumentsLinking(MODEL))
        assertEquals(emptyList(), server.conflicts())
        server.change(MODEL, "# Orders\n", 4)
        assertEquals(emptyList(), server.openDocumentsLinking(MODEL), "any other Markdown")
        server.close(MODEL)
        assertEquals(1, server.conflicts().size)

        assertEquals(listOf(ZDL), onDisk(MODEL, null, WatchedFileChangeKind.DELETED))
        assertEquals(emptyList(), server.conflicts())
        assertEquals(listOf(ZDL), onDisk("$WS/other/b.mmd", fence().lines().filterNot { "```" in it || it.startsWith("#") }.joinToString("\n").trim(), WatchedFileChangeKind.CREATED))
        assertEquals(1, server.conflicts().size)
        assertEquals(listOf(ZDL), onDisk("$WS/flows/a.zfl", "", WatchedFileChangeKind.CREATED))
    }

    @Test
    fun onlyTheEventModelsThatUseTheZdlSaySomething() = runTest {
        val copy = "$WS/.worktrees/a"
        val disk = Disk(
            MODEL to fence("getOrder", "Order"), "$copy/em/a.md" to fence(), "$copy/shop.zdl" to zdl(), "$WS/target/em/a.md" to fence(),
            "$WS/bank/em/a.md" to fence().replace("Shop.", "Bank."), "$WS/bank/bank.zdl" to zdl(id = "urn:acme:bank"),
        )
        val server = server(disk)
        server.open(ZDL, zdl())
        assertEquals(emptyList(), server.conflicts())
        server.open("$copy/shop.zdl", zdl())
        assertEquals(1, server.conflicts("$copy/shop.zdl").size)
        server.open("$WS/bank/bank.zdl", zdl(id = "urn:acme:bank"))
        assertEquals(1, server.conflicts("$WS/bank/bank.zdl").size)
    }

    @Test
    fun whatSeveralEventModelsSayOfACommandIsSaidOnce() = runTest {
        val server = server(Disk(MODEL to fence(), "$WS/em/copy/b.md" to fence(), "$WS/em/copy/c.md" to fence().replace("Customer.Form", "Clerk.Form").replace("Customer.Orders", "Clerk.Orders")))
        server.open(ZDL, zdl())

        assertEquals(listOf(MODEL, "$WS/em/copy/b.md", "$WS/em/copy/c.md").map(FileUris::key), server.conflicts().single().relatedInformation.map { it.uri })
        assertEquals(1, server.fixes().size)
    }

    @Test
    fun thereIsNoFixWhenTheEventModelsOfAnotherFolderDoNotAgree() = runTest {
        val other = "$WS/em/other/c%20d.md"
        suspend fun ZenwaveLanguageServer.disagreeing() = conflicts().also {
            assertEquals(emptyList(), fixes())
            it.forEach { conflict -> assertTrue("One page cannot be both" in conflict.message, conflict.message) }
        }

        // It is right with the ZDL as it is.
        val right = server(Disk(MODEL to fence(), other to fence("getOrder", "Order"), "$WS/em/copy/b.md" to fence()))
        right.open(ZDL, zdl())
        val conflict = right.disagreeing().single()
        assertTrue("'Order' at c d.md:7." in conflict.message, conflict.message)
        assertEquals(listOf(MODEL, "$WS/em/copy/b.md").map(FileUris::key), conflict.relatedInformation.map { it.uri }.sortedDescending().sortedBy { "copy" in it })

        // The two of them are wrong, each with its own page.
        val clients = "\n```mermaid\neventmodeling\n\ntf 01 rmo Shop.listClients\ntf 02 ui Customer.Clients\n```\n"
        val details = "\n```mermaid\neventmodeling\n\ntf 01 rmo Shop.getOrder\ntf 02 ui Customer.Order\n```\n"
        val wrong = server(Disk(MODEL to fence() + details, other to fence("listClients", "Clients") + clients + details))
        wrong.open(ZDL, zdl() + "@aggregate entity Client { name String }\n@ui(\"/clients\") service ClientService for (Client) { @get listClients() Client[] }\n")
        assertEquals(2, wrong.disagreeing().size)

        // The one that says nothing of the command, or not where it leads, is not against it.
        val silent = server(Disk(MODEL to fence(), other to "```mermaid\neventmodeling\n\ntf 01 ui Customer.Form\ntf 02 cmd Shop.placeOrder\ntf 03 evt Shop.OrderPlaced\n```\n"))
        silent.open(ZDL, zdl())
        silent.conflicts()
        assertEquals(1, silent.fixes().size)
    }

    @Test
    fun aZdlWithALoneCarriageReturnHasNoFix() = runTest {
        val server = server(Disk(MODEL to fence()))
        server.open(ZDL, zdl().replace("\n", "\r\n"))
        server.conflicts()
        assertEquals(1, server.fixes().size)

        server.change(ZDL, "/* a\rb */" + zdl(), 2)

        assertEquals(1, server.conflicts().size)
        assertEquals(emptyList(), server.fixes())
    }

    @Test
    fun thousandsOfChangesAtOnceAreAttendedInAMoment() = runTest {
        val notes = (1..4000).map { "$WS/docs/$it.md" }
        val server = server(Disk(MODEL to fence(), *notes.map { it to "# Note\n" }.toTypedArray()))
        server.open(ZDL, zdl())
        assertEquals(1, server.conflicts().size)

        val start = TimeSource.Monotonic.markNow()
        val linking = server.workspaceFilesChanged(notes.map { WatchedFileChange(it, WatchedFileChangeKind.CHANGED) })
        val elapsed = start.elapsedNow()

        assertEquals(listOf(ZDL), linking)
        assertTrue(elapsed < 5.seconds, "$elapsed")
    }

    @Test
    fun aChangeToldWithAnotherCaseIsOfTheSameFile() = runTest {
        val disk = Disk(MODEL to fence())
        val server = server(disk)
        server.open(ZDL, zdl())
        assertEquals(1, server.conflicts().size)
        disk.texts[FileUris.key(MODEL)] = fence("getOrder", "Order")
        server.workspaceFilesChanged(listOf(WatchedFileChange(MODEL.uppercase().replace("FILE:", "file:"), WatchedFileChangeKind.CHANGED)))
        assertEquals(emptyList(), server.conflicts())
    }

    @Test
    fun othersHaveTheirTurnWhileTheFilesAreRead() = runTest {
        var time = 0.0
        val disk = Disk(MODEL to fence(), *(1..20).map { "$WS/docs/$it.md" to "# Note $it\n" }.toTypedArray())
        val server = server(disk) { time }
        disk.onRead = { time += 10 }
        server.open(ZDL, zdl())
        val check = launch { server.conflicts() }
        val seen = mutableSetOf<Int>()
        while (check.isActive) {
            seen += disk.read.size
            yield()
        }
        assertTrue(seen.size > 15, "$seen")
    }

    @Test
    fun nothingIsSaidWhenSomeFilesAreNotKnown() = runTest {
        val disk = Disk(MODEL to fence(), "$WS/em/locked.md" to "")
        disk.onRead = { if ("locked" in it) throw IllegalStateException("EBUSY: resource busy or locked") }
        val locked = server(disk)
        locked.open(ZDL, zdl())
        assertEquals(emptyList(), locked.conflicts())

        val mixed = server(Disk(MODEL to fence()), WS, "vscode-vfs://github/acme")
        mixed.open(ZDL, zdl())
        assertEquals(emptyList(), mixed.conflicts())

        val root = "vscode-vfs://github/acme"
        val web = server(Disk(), root)
        web.open("$root/a.md", fence(), "markdown")
        web.open("$root/shop.zdl", zdl())
        assertEquals(false, web.hasLinkCheck("$root/shop.zdl"))
    }

    @Test
    fun theFilesAreReadOnceAndNothingIsPublishedThatTheClientHas() = runTest {
        val notes = (1..20).map { "$WS/docs/$it.md" to "# Note $it\n" }
        val disk = Disk(MODEL to fence("getOrder", "Order"), ZDL to zdl(), *notes.toTypedArray())
        val server = server(disk)
        server.open(ZDL, zdl())
        val published = mutableListOf<List<Diagnostic>>()
        server.publishDiagnosticsWithLinks(ZDL) { published += it }
        assertEquals(21, disk.read.size)
        disk.read.clear()
        val listed = disk.listed

        server.change(ZDL, zdl() + "\n", 2)
        server.publishDiagnosticsWithLinks(ZDL) { published += it }
        assertEquals(emptyList(), published)
        server.workspaceFilesChanged(listOf(WatchedFileChange(notes[3].first, WatchedFileChangeKind.CHANGED)))
        server.publishDiagnosticsWithLinks(ZDL) { published += it }
        assertEquals(listOf(FileUris.key(notes[3].first)), disk.read)
        assertEquals(listed, disk.listed)

        server.open(MODEL, fence(), "markdown")
        server.publishDiagnosticsWithLinks(ZDL) { published += it }
        server.change(MODEL, fence("getOrder", "Order"), 2)
        server.publishDiagnosticsWithLinks(ZDL) { published += it }
        assertEquals(listOf(1, 0), published.map { it.size }, "it comes, and it is cleared")
    }
}
