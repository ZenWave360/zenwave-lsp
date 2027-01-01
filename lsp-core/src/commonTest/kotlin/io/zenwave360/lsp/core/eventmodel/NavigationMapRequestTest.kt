package io.zenwave360.lsp.core.eventmodel

import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.index.BackgroundIndexSettings
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.WatchedFileChange
import io.zenwave360.lsp.core.platform.WatchedFileChangeKind
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.visualization.DocumentFailureKind
import io.zenwave360.lsp.core.visualization.DocumentRequestException
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** As VS Code writes it, and as the answer does. */
private const val WS = "file:///c%3A/my%20work/dise%C3%B1o"
private const val KEY = "file:///c:/my%20work/dise%C3%B1o"
private const val MODEL = "$WS/em/a%20model.md"
private const val ZDL = "$WS/models/shop%20one.zdl"

private fun zdl(command: String = "placeOrder", id: String = "urn:acme:shop") = """
config { id "$id" }
@aggregate entity Order { sku String }
service OrderService for (Order) {
    $command(Order) Order withEvents OrderPlaced
}
event OrderPlaced { sku String }
"""

private fun model(screen: String, command: String = "Shop.placeOrder") = "eventmodeling\n\ntf 01 ui $screen\ntf 02 cmd $command\ntf 03 evt Shop.OrderPlaced\n"

private fun fence(screen: String, command: String = "Shop.placeOrder") = "# Order\n\n```mermaid\n${model(screen, command)}```\n"

class NavigationMapRequestTest {
    private fun TestScope.server(disk: Disk, vararg folders: String = arrayOf(WS)) = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule(), ZflLanguageModule()),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
        documentReader = disk,
        workspaceDirectories = disk,
        indexScope = backgroundScope,
        indexSettings = BackgroundIndexSettings(clock = { 0.0 }, yielder = { yield() }),
    ).also {
        it.startBackgroundIndex(folders.toList())
        // The index reads the ZDLs too: what is read after this is for the requests.
        testScheduler.runCurrent()
        disk.read.clear()
    }

    private fun ZenwaveLanguageServer.open(uri: String, text: String, languageId: String = "markdown") = open(DocumentSnapshot(DocumentRef(uri, languageId, 1), text))

    private fun params(uri: String, candidates: List<String>?, only: Boolean = false) = buildJsonObject {
        if (only) put("only", JsonPrimitive(true))
        put("textDocument", buildJsonObject { put("uri", JsonPrimitive(uri)) })
        candidates?.let { put("candidates", buildJsonArray { it.forEach { add(JsonPrimitive(it)) } }) }
    }.toString()

    private suspend fun ZenwaveLanguageServer.map(uri: String = MODEL, candidates: List<String>? = null, only: Boolean = false): JsonObject =
        Json.parseToJsonElement(navigationMap(params(uri, candidates, only))).jsonObject

    private fun JsonObject.list(name: String): List<JsonObject> = (getValue("graph").jsonObject.getValue(name) as JsonArray).map { it.jsonObject }

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    private fun JsonObject.screens() = list("screens").map { it.text("id") }

    private fun JsonObject.files() = list("files").map { it.text("file") }

    private fun JsonObject.problems() = getValue("problems").jsonArray.map { it.jsonObject.text("file") }

    private fun JsonObject.inZdl() = list("actions").filter { it.text("isInZdl") == "true" }.map { it.text("name") }

    @Test
    fun theMapHasTheEventModelsOfTheFolderAndNotThoseBelowIt() = runTest {
        val disk = Disk(
            MODEL to fence("Customer.Form"), "$WS/em/b.mmd" to "\uFEFF" + model("Clerk.Desk"), "$WS/em/README.md" to "# Nothing\n", "$WS/em/notes.txt" to model("No.Text"),
            "$WS/em/mermaid/a.md" to fence("No.Below"), "$WS/a.md" to fence("No.Above"), ZDL to zdl(), "$WS/target/shop.zdl" to zdl("buy"),
        )
        val server = server(disk)

        val answer = server.map()

        assertEquals(listOf("graph", "mermaid", "problems"), answer.keys.toList())
        assertEquals(listOf("Customer.Form", "Clerk.Desk"), answer.screens())
        assertEquals(listOf("$KEY/em/a%20model.md", "$KEY/em/b.mmd"), answer.files())
        assertEquals(emptyList(), answer.problems())
        assertEquals(listOf("placeOrder", "placeOrder"), answer.inZdl())
        val action = answer.list("actions").first()
        assertEquals(listOf("$KEY/models/shop%20one.zdl", "$KEY/em/a%20model.md"), listOf(action.getValue("zdl").jsonObject, action.getValue("sources").jsonArray[0].jsonObject).map { it.text("file") })
        assertEquals(JsonNull, action["description"], "what is not known is null")
        assertTrue(answer.text("mermaid").startsWith("flowchart LR\n"))
        assertEquals(setOf("em/a%20model.md", "em/b.mmd", "em/README.md", "models/shop%20one.zdl"), disk.read.map { it.removePrefix("$KEY/") }.toSet(), "no other file is read")
        assertEquals(answer, server.map("$WS/em/b.mmd"), "it is the same from any of them")
    }

    /** spec:flows/navigation-map#nav-r22 */
    @Test
    fun oneFileHasAMapOfItsOwn() = runTest {
        val server = server(Disk(MODEL to fence("Customer.Form"), "$WS/em/b.mmd" to model("Clerk.Desk"), ZDL to zdl()))
        val answer = server.map(only = true)
        assertEquals(listOf("Customer.Form"), answer.screens())
        assertEquals(listOf("$KEY/em/a%20model.md"), answer.files())
        assertEquals(listOf("Customer.Form", "Clerk.Desk"), server.map().screens())
    }

    /** spec:flows/navigation-map#nav-r22 */
    @Test
    fun theMapOfAProjectHasTheEventModelsOfItsSpecBlock() = runTest {
        val project = "---\nspec:\n  - eventModels: [docs/one/*.md, docs/two/b.md, docs/gone.md]\n  - from: [../api]\n    zdl: shop.zdl\n---\n\n# Shop\n"
        val disk = Disk(
            "$WS/docs/project.md" to project, "$WS/docs/one/a.md" to fence("Customer.Form"), "$WS/docs/two/b.md" to fence("Clerk.Desk"), "$WS/docs/two/c.md" to fence("No.Listed"),
            "$WS/../api/shop.zdl".replace("dise%C3%B1o/../", "") to zdl(), ZDL to zdl("buy"),
        )
        val answer = server(disk).map("$WS/docs/project.md")
        assertEquals(listOf("Customer.Form", "Clerk.Desk"), answer.screens())
        assertEquals(listOf("placeOrder", "placeOrder"), answer.inZdl(), "the ZDL is the one that the project says")
        assertEquals(listOf("$KEY/docs/project.md"), answer.problems())

        val none = assertFailsWith<DocumentRequestException> { server(Disk("$WS/docs/project.md" to "# Shop\n", MODEL to fence("Customer.Form"))).map("$WS/docs/project.md") }
        assertEquals(DocumentFailureKind.UNSUPPORTED_DOCUMENT, none.kind)
    }

    /** spec:flows/project-spec#ps-r5 */
    @Test
    fun theMapOfAFileHasTheZdlsOfTheSpecBlockOfItsProject() = runTest {
        val near = WS.replace("/dise%C3%B1o", "")
        val project = "---\nspec:\n  - eventModels: em/*.md\n    zfl: flows/billing.zfl\n  - from: [../gone, ../api]\n    zdl: shop.zdl\n---\n\n# Shop\n"
        // The flow names another copy of the module, nearer than the one of the block.
        val zfl = "systems { @zdl(\"copy.zdl\") Shop { service OrderService { commands: buy } } }\nflow Billing { start Purchase { sku String } when Purchase do buy { service Shop.OrderService emits OrderPlaced } }"
        val disk = Disk(
            "$WS/docs/project.md" to project, MODEL to fence("Customer.Form"), "$WS/flows/billing.zfl" to zfl, "$WS/flows/copy.zdl" to zdl("buy"), "$near/api/shop.zdl" to zdl(),
            "$WS/em/models/shop.zdl" to zdl("buy"),
        )
        val server = server(disk).also { it.watchesFiles = true }
        for (only in listOf(true, false)) {
            val answer = server.map(only = only)
            assertEquals(listOf("placeOrder"), answer.inZdl())
            assertEquals(emptyList(), answer.problems())
        }
        // Nobody tells of what is out of the workspace folders.
        disk.texts[FileUris.key("$near/api/shop.zdl")] = zdl("other")
        assertEquals(emptyList(), server.map().inZdl())
        disk.texts.remove(FileUris.key("$near/api/shop.zdl"))
        assertEquals(listOf("$KEY/docs/project.md"), server.map().problems().distinct())
        // What the editor has of project.md goes first.
        server.open("$WS/docs/project.md", "# Shop\n")
        assertEquals(emptyList(), server.map().problems())
    }

    @Test
    fun theMapHasWhatIsBehindItsScreensAndWhatTheFlowsDoWithAnEvent() = runTest {
        val zfl = """
            systems { @zdl("../models/shop one.zdl") Shop { service OrderService { commands: placeOrder } } }
            flow Billing {
                start Purchase { sku String }
                when Purchase do placeOrder { service Shop.OrderService emits OrderPlaced }
                when OrderPlaced do bill { service Shop.OrderService emits Billed }
            }
        """.trimIndent()
        val answer = server(Disk(MODEL to fence("Customer.Form"), ZDL to zdl(), "$WS/flows/billing.zfl" to zfl)).map()

        val command = answer.list("commands").single()
        assertEquals(command["id"], answer.list("actions").single()["command"])
        assertTrue("classDiagram" in command.text("diagram"))
        val event = answer.list("events").single()
        assertEquals("$KEY/models/shop%20one.zdl", event.getValue("zdl").jsonObject.text("file"))
        assertEquals("$KEY/flows/billing.zfl", event.getValue("reactions").jsonArray.single().jsonObject.getValue("place").jsonObject.text("file"))
        assertEquals(listOf("publishes"), answer.list("flows").map { it.text("kind") })
    }

    @Test
    fun theTextOfTheEditorGoesBeforeTheOneOnDisk() = runTest {
        val server = server(Disk(MODEL to fence("Customer.Form"), ZDL to zdl()))
        server.open(MODEL, fence("Customer.Basket", "Shop.buy"))
        server.open(ZDL, zdl("buy"), "zdl")
        server.open("$WS/em/never saved.mmd", model("Clerk.Desk"), "mermaid")
        server.open("$WS/em/below/c.mmd", model("No.Below"), "mermaid")

        val answer = server.map()

        assertEquals(listOf("Customer.Basket", "Clerk.Desk"), answer.screens())
        assertEquals(listOf("buy"), answer.inZdl())
    }

    @Test
    fun aFileThatCannotBeReadIsNamedAndTheOthersGiveTheMap() = runTest {
        val disk = Disk(MODEL to fence("Customer.Form"), "$WS/em/locked.mmd" to "", ZDL to zdl(), "$WS/models/locked.zdl" to "", "$WS/em/broken.em.yaml" to "slices: [")
        disk.onRead = { if ("locked" in it) throw IllegalStateException("EBUSY: resource busy or locked") }
        val server = server(disk)

        assertEquals(listOf("$KEY/em/broken.em.yaml", "$KEY/em/locked.mmd", "$KEY/models/locked.zdl"), server.map().problems())
        val answer = server.map("$WS/em/locked.mmd")
        assertEquals(listOf("Customer.Form"), answer.screens())
        assertEquals("The file is not open and cannot be read", answer.getValue("problems").jsonArray[1].jsonObject.text("message"))
    }

    @Test
    fun aBrokenZdlOrZflIsNamedOnceByItsUri() = runTest {
        val disk = Disk(
            MODEL to fence("Customer.Form"), "$WS/em/b.mmd" to model("Clerk.Desk"), ZDL to zdl(),
            "$WS/models/a%20broken.zdl" to zdl(id = "urn:acme:stock").replace("service OrderService for (Order) {", "service {"),
            "$WS/flows/a%20broken.zfl" to "flow { placeOrder", "$WS/flows/of-others.zfl" to "flow { bakeBread", "$WS/models/locked.zdl" to "",
        )
        disk.onRead = { if ("locked" in it) throw IllegalStateException("EBUSY: resource busy or locked") }
        val server = server(disk)
        val broken = listOf("$KEY/flows/a%20broken.zfl", "$KEY/models/a%20broken.zdl", "$KEY/models/locked.zdl")
        assertEquals(broken, server.map().problems())

        // The one of the event models, and as the editor has it.
        server.open(ZDL, zdl().replace("service OrderService for (Order) {", "service {"), "zdl")
        assertEquals(broken + "$KEY/models/shop%20one.zdl", server.map().problems())
    }

    private val withFields = "eventmodeling\n\ntf 01 ui Customer.Form\ntf 02 cmd Shop.placeOrder { sku: String }\ntf 03 evt Shop.OrderPlaced\n"

    @Test
    fun aFolderWithoutAnyZdlHasItsMapAndNoProblem() = runTest {
        val sketch = "eventmodeling\n\ntf 01 ui Customer.Form\ntf 02 cmd PlaceOrder\ntf 03 evt OrderPlaced\n"
        val server = server(Disk("$WS/em/a.mmd" to withFields, "$WS/sketches/a.mmd" to sketch))

        val alone = server.map("$WS/em/a.mmd")
        assertEquals(emptyList(), alone.problems())
        val action = alone.list("actions").single()
        assertEquals("model" to "sku", action.text("fieldsFrom") to action.getValue("input").jsonArray.single().jsonObject.text("name"))
        val sketches = server.map("$WS/sketches/a.mmd")
        assertEquals(emptyList(), sketches.problems())
        assertEquals(listOf("Customer.Form"), sketches.screens())
    }

    @Test
    fun thePlaceInTheZdlAndTheFixOfAFindingAreUris() = runTest {
        val shop = """
            config { id "urn:acme:shop" }
            @aggregate entity Order { sku String }
            @ui("/orders") service OrderService for (Order) {
                @get listOrders() Order[]
                @get("/{id}") getOrder(id) Order
                placeOrder(Order) Order withEvents OrderPlaced
            }
            event OrderPlaced { sku String }
        """
        val server = server(Disk("$WS/em/a.mmd" to withFields + "tf 04 rmo Shop.listOrders\ntf 05 ui Customer.Orders\n", ZDL to shop))

        val answer = server.map("$WS/em/a.mmd")

        val finding = answer.list("findings").single { it.text("ruleId") == "nav.destination-conflict" }
        assertEquals(List(2) { "$KEY/models/shop%20one.zdl" }, listOf("zdl", "fix").map { finding.getValue(it).jsonObject.text("file") })
        assertEquals("zdl", answer.list("actions").single().text("fieldsFrom"))
    }

    @Test
    fun aDocumentThatIsNoEventModelIsAnErrorWithItsReason() = runTest {
        val server = server(Disk("$WS/README.md" to "# Nothing\n", ZDL to zdl()))
        suspend fun failure(uri: String) = assertFailsWith<DocumentRequestException> { server.map(uri) }.let { it.kind to it.message!!.removePrefix(uri) }

        assertEquals(DocumentFailureKind.UNSUPPORTED_DOCUMENT to " has no event model, and no other file of its folder has an event model", failure("$WS/README.md"))
        assertEquals(DocumentFailureKind.UNSUPPORTED_DOCUMENT to " is not a file of an event model", failure(ZDL))
        assertEquals(DocumentFailureKind.UNSUPPORTED_DOCUMENT to " is not a file of an event model", failure("zenwave://shop/order.md"))
        assertEquals(DocumentFailureKind.DOCUMENT_NOT_FOUND to " does not exist, and no other file of its folder has an event model", failure("$WS/gone.mmd"))
        for (params in listOf("null", "{}", """{"textDocument":{"uri":1}}""", """{"textDocument":{"uri":"$MODEL"},"candidates":[1]}""")) {
            assertFailsWith<InvalidRequestParamsException>(params) { server.navigationMap(params) }
        }
    }

    @Test
    fun theMapIsThereWhileAnEventModelOfTheFolderIsLeft() = runTest {
        val other = "$WS/em/b.mmd"
        val disk = Disk(MODEL to fence("Customer.Form"), other to model("Clerk.Desk"), "$WS/em/README.md" to "# Nothing\n", "$WS/em/below/c.mmd" to model("No.Below"), ZDL to zdl())
        val server = server(disk)
        suspend fun failure() = assertFailsWith<DocumentRequestException> { server.map() }.kind
        assertEquals(listOf("Customer.Form", "Clerk.Desk"), server.map().screens())

        server.open(MODEL, "# Order\n")
        val lost = server.map()
        assertEquals(listOf("Clerk.Desk"), lost.screens())
        assertEquals(listOf("placeOrder"), lost.inZdl())
        assertEquals(emptyList(), lost.problems())
        server.close(MODEL)
        disk.texts.remove(FileUris.key(MODEL))
        assertEquals(lost, server.map(), "deleted")

        disk.texts.remove(FileUris.key(other))
        assertEquals(DocumentFailureKind.DOCUMENT_NOT_FOUND, failure())
        server.open(MODEL, "# Order\n")
        assertEquals(DocumentFailureKind.UNSUPPORTED_DOCUMENT, failure())
    }

    @Test
    fun whereNothingCanBeListedTheFilesAreTheCandidatesAndTheOpenOnes() = runTest {
        val root = "vscode-vfs://github/acme/my%20shop"
        val server = server(Disk(), root)
        server.open("$root/em/a.md", fence("Customer.Form"))
        assertEquals(listOf("$root/em"), server.map("$root/em/a.md").problems())
        server.open("$root/em/b.mmd", model("Clerk.Desk"), "mermaid")
        server.open("$root/shop.zdl", zdl(), "zdl")

        val answer = server.map("$root/em/a.md", listOf("$root/em/a.md", "$root/em/below/c.md", "$root/a.md", "$root/shop.zdl", "$root/build/shop.zdl", "$root/logo.png"))

        assertEquals(listOf("Customer.Form", "Clerk.Desk"), answer.screens())
        assertEquals(listOf("$root/em/a.md", "$root/em/b.mmd"), answer.files())
        assertEquals("$root/shop.zdl", answer.list("actions").first().getValue("zdl").jsonObject.text("file"))
        assertEquals(emptyList(), answer.problems())
    }

    @Test
    fun candidatesGoInsteadOfListingTheFolders() = runTest {
        val disk = Disk(MODEL to fence("Customer.Form"), "$WS/em/b.mmd" to model("Clerk.Desk"), ZDL to zdl(), "$WS/other.zdl" to zdl(id = "urn:acme:other"))
        val server = server(disk)
        disk.listed = 0

        assertEquals(listOf("Customer.Form"), server.map(candidates = listOf(ZDL)).screens())
        assertEquals(0, disk.listed)
        assertEquals(setOf("$KEY/em/a%20model.md", "$KEY/models/shop%20one.zdl"), disk.read.toSet())
    }

    @Test
    fun theZdlsAreReadOnceWhileSomebodyTellsOfTheirChanges() = runTest {
        val outside = "file:///d%3A/loose/a.mmd"
        val disk = Disk(MODEL to fence("Customer.Form"), ZDL to zdl(), "$WS/other.zdl" to zdl(id = "urn:acme:other"), outside to model("Clerk.Desk"))
        val server = server(disk)
        suspend fun read(uri: String = MODEL): Int {
            disk.read.clear()
            server.map(uri)
            return disk.read.count { it.endsWith(".zdl") }
        }
        // Nobody watches the files and no event model is open.
        assertEquals(listOf(2, 2), listOf(read(), read()))

        // Nor does an open ZDL keep them, whatever it has to do with the map.
        val unrelated = "file:///d%3A/other/unrelated.zdl"
        server.open(unrelated, zdl(id = "urn:acme:unrelated"), "zdl")
        server.diagnosticsWithLinks(unrelated)
        assertEquals(listOf(2, 2), listOf(read(), read()))

        server.watchesFiles = true
        read()
        assertEquals(0, read())
        disk.texts[FileUris.key(ZDL)] = zdl("buy")
        server.workspaceFilesChanged(listOf(WatchedFileChange(ZDL, WatchedFileChangeKind.CHANGED)))
        testScheduler.runCurrent()
        assertEquals(1, read())
        assertEquals(emptyList(), server.map().inZdl())
        // What is outside the workspace folders is not watched.
        read(outside)
        assertEquals(2, read(outside))
        disk.texts["file:///d:/loose/shop.zdl"] = zdl()
        assertEquals(3, read(outside), "a new one is found")
        server.close(unrelated)

        // The diagnostics use what a request read.
        server.map()
        server.open(MODEL, fence("Customer.Form"))
        disk.read.clear()
        assertEquals(1, server.diagnosticsWithLinks(MODEL)!!.count { it.code == "em.command-missing" })
        assertEquals(emptyList(), disk.read)
    }
}
