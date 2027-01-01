package io.zenwave360.lsp.core.dossier

import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.index.DirectoryEntry
import io.zenwave360.lsp.core.index.WorkspaceDirectories
import io.zenwave360.lsp.core.platform.DocumentReader
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.LoaderDocumentReader
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.visualization.DocumentRequestException
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

private const val DOCS = "file:///ws/shop/docs"

/** `zenwave/specTour`, spec:flows/spec-walkthrough#walk-r14. */
class SpecTourRequestTest {
    private class Disk(val texts: Map<String, String>) : WorkspaceDirectories, DocumentReader {
        override suspend fun realPath(path: String): String? = null

        override suspend fun entries(path: String): List<DirectoryEntry>? {
            val prefix = path.trimEnd('/') + "/"
            val below = texts.keys.map(LoaderDocumentReader::loaderLocation).filter { it.startsWith(prefix) }.map { it.drop(prefix.length) }
            return below.map { it.substringBefore('/') }.distinct().map { name -> DirectoryEntry(name, below.any { it.startsWith("$name/") }) }.ifEmpty { null }
        }

        override suspend fun read(uri: String): String = texts[uri] ?: throw IllegalStateException("$uri does not exist")
    }

    private val useCase = "$DOCS/use-cases/01-book.md"
    private fun story(title: String) = "---\nlanguage: es\n---\n# $title\n\n## 1. A\n- at: Person.NewBooking\n- source: brief.md, models/bookings.zdl#1-2\n\nText\n"

    private val files = mapOf(
        "$DOCS/project.md" to "---\nspec:\n  - useCases: docs/use-cases/*.md\n    eventModels: docs/em/*.md\n    zdl: docs/models/*.zdl\n---\n# Shop\n",
        useCase to "# Book\n\n- **Actor:** Person\n- **Goal:** Play\n- **Outcomes:**\n  - booked\n- **Model:** [Book](../em/person.md#book)\n",
        "$DOCS/use-cases/02-other.md" to "# Other\n",
        "$DOCS/em/person.md" to "# Person\n\n## Book\n\n```mermaid\neventmodeling\n\ntf 01 ui Person.NewBooking\ntf 02 cmd Booking.book\ntf 03 evt Booking.BookingConfirmed\n```\n",
        "$DOCS/models/bookings.zdl" to "@aggregate\nentity Booking { seats Integer }\nservice BookingService for (Booking) {\n    book(Booking) Booking withEvents BookingConfirmed\n}\nevent BookingConfirmed { seats Integer }\n",
        "$DOCS/brief.md" to "# Brief\n",
        "$DOCS/scope.md" to "# Scope\n",
        "$DOCS/adr/0001-one.md" to "# One\n",
        "$DOCS/iterations/01-first/verification-contract.md" to "# C\n\n## G1 One\n\n[Book](../../use-cases/01-book.md)\n",
        "$DOCS/iterations/01-first/tour/01-book.stakeholder.md" to story("First"),
        "$DOCS/iterations/02-second/iteration.md" to "# Second\n",
        "$DOCS/iterations/02-second/tour/01-book.stakeholder.md" to story("Second"),
        "$DOCS/iterations/02-second/tour/01-book.doubts.md" to "# D\n\n## Twice\n- kind: unsaid\n- for: both\n- at: Person.NewBooking\n- source: brief.md\n\nx\n",
        "$DOCS/iterations/02-second/tour/02-other.architect.md" to story("Other"),
    )

    private fun TestScope.server(files: Map<String, String> = this@SpecTourRequestTest.files) = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule(), ZflLanguageModule()),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
        documentReader = Disk(files),
        workspaceDirectories = Disk(files),
        indexScope = backgroundScope,
    ).also { it.startBackgroundIndex(listOf("file:///ws/shop")) }

    private suspend fun ZenwaveLanguageServer.ask(uri: String = useCase, more: String = ""): JsonObject =
        Json.parseToJsonElement(specTour("""{"textDocument":{"uri":"$uri"}$more}""")).jsonObject

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private val JsonObject.tour get() = getValue("tour").jsonObject
    private val JsonObject.titles get() = tour.getValue("stories").jsonArray.map { it.jsonObject.text("title") }

    @Test
    fun aUseCaseHasTheTourOfTheLastIteration() = runTest {
        val answer = server().ask()
        assertEquals("$DOCS/project.md", answer.text("project"))
        assertEquals("$DOCS/iterations/02-second/tour", answer.text("folder"))
        assertEquals(listOf("Second"), answer.titles)
        assertEquals("[]", answer.tour.getValue("problems").toString())
        val slides = answer.tour.getValue("stories").jsonArray.single().jsonObject.getValue("slides").jsonArray.map { it.jsonObject }
        assertEquals(listOf("[0]", "[0]"), slides.map { it.getValue("doubts").toString() })
        val places = answer.getValue("sources").jsonArray.map { it.jsonObject }.associate { it.text("path") to it.text("uri") }
        assertEquals("$DOCS/brief.md", places["brief.md"])
        assertEquals("$DOCS/models/bookings.zdl", places["models/bookings.zdl"])
        assertEquals("$DOCS/iterations/02-second/tour/01-book.doubts.md", places["iterations/02-second/tour/01-book.doubts.md"])
        assertFalse("context" in answer)
    }

    @Test
    fun useCasesMayBeBesideDocs() = runTest {
        val shop = "file:///ws/shop"
        val beside = mapOf(
            "$DOCS/project.md" to "---\nspec:\n  - useCases: use-cases/*.md\n    eventModels: em/*.md\n---\n# Shop\n",
            "$DOCS/brief.md" to "# Brief\n",
            "$shop/use-cases/01-book.md" to files.getValue(useCase),
            "$shop/em/person.md" to files.getValue("$DOCS/em/person.md"),
            "$DOCS/tour/01-book.stakeholder.md" to "# Book\n\n## 1. A\n- at: Person.NewBooking\n- source: ../use-cases/01-book.md#3, brief.md, ../em/person.md#8\n\nText\n",
        )
        val answer = server(beside).ask("$shop/use-cases/01-book.md")
        assertEquals("[]", answer.tour.getValue("problems").toString())
        assertEquals(listOf("Book"), answer.titles)
        // At the root of what the editor shows, as on the web.
        val web = beside.mapKeys { it.key.replace(shop, "vscode-vfs://mount") }
        val candidates = web.keys.joinToString(",") { "\"$it\"" }
        assertEquals(listOf("Book"), server(web).ask("vscode-vfs://mount/use-cases/01-book.md", ",\"candidates\":[$candidates]").titles)
        assertEquals(listOf("../use-cases/01-book.md", "../em/person.md", "brief.md", "tour/01-book.stakeholder.md"), answer.getValue("sources").jsonArray.map { it.jsonObject.text("path") })
    }

    @Test
    fun aFileOfATourHasThatTour() = runTest {
        assertEquals(listOf("First"), server().ask("$DOCS/iterations/01-first/tour/01-book.stakeholder.md").titles)
    }

    @Test
    fun withoutATourItSaysWhereItGoesAndGivesTheContext() = runTest {
        val answer = server(files.filterKeys { "/tour/" !in it }).ask(more = ""","context":true""")
        assertEquals(emptyList(), answer.titles)
        assertEquals("$DOCS/iterations/02-second/tour", answer.text("folder"))
        val context = answer.getValue("context").jsonObject.text("text")
        for (part in listOf("- Person.NewBooking\n", "### use-cases/01-book.md\n", "### brief.md\n", "### scope.md\n", "### adr/0001-one.md\n", "verification-contract.md#3-5\n")) assertContains(context, part)
        assertEquals("$DOCS/tour", server(files.filterKeys { "/iterations/" !in it }).ask().text("folder"))
    }

    /** spec:flows/project-spec#ps-r13 */
    @Test
    fun theIterationsAreTheOnesOfTheBlock() = runTest {
        val own = files.filterKeys { "/iterations/" !in it } + mapOf(
            "$DOCS/project.md" to files.getValue("$DOCS/project.md").replace("spec:\n", "spec:\n  - iterations: {files: plan/*/it.md, contract: evc.md}\n"),
            "${DOCS.removeSuffix("/docs")}/plan/9/it.md" to "# 9", "${DOCS.removeSuffix("/docs")}/plan/10/it.md" to "# 10",
            "${DOCS.removeSuffix("/docs")}/plan/9/tour/01-book.stakeholder.md" to story("Ninth"), "${DOCS.removeSuffix("/docs")}/plan/10/evc.md" to "# C\n\n## G1 One\n\n[Book](../../docs/use-cases/01-book.md)\n",
        )
        val answer = server(own).ask()
        assertEquals(listOf("Ninth"), answer.titles)
        assertContains(answer.getValue("sources").toString(), "/plan/10/evc.md")
        assertEquals("${DOCS.removeSuffix("/docs")}/plan/10/tour", server(own.filterKeys { "/tour/" !in it }).ask().text("folder"))
    }

    @Test
    fun whatIsOpenGoesBeforeTheDiskAndTheClientMayGiveTheFiles() = runTest {
        val server = server()
        val uri = "$DOCS/iterations/02-second/tour/01-book.stakeholder.md"
        server.open(DocumentSnapshot(DocumentRef(uri, "", 1), story("Edited")))
        assertEquals(listOf("Edited"), server.ask().titles)
        val candidates = files.keys.filter { "02-second" !in it }.joinToString(",") { "\"$it\"" }
        assertEquals("$DOCS/iterations/01-first/tour", server().ask(more = ""","candidates":[$candidates]""").text("folder"))
    }

    @Test
    fun whatIsNoUseCaseOfAProjectIsRefused() = runTest {
        for (uri in listOf("$DOCS/brief.md", "file:///ws/other/01-book.md", "$DOCS/tour/09-gone.architect.md")) assertFailsWith<DocumentRequestException>(uri) { server().ask(uri) }
        for (params in listOf("null", "{}", """{"textDocument":{"uri":"$useCase"},"context":"yes"}""")) assertFailsWith<InvalidRequestParamsException>(params) { server().specTour(params) }
    }
}
