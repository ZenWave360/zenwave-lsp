package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.DossierSince
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.DirectoryEntry
import io.zenwave360.lsp.core.index.WorkspaceDirectories
import io.zenwave360.lsp.core.platform.DocumentReader
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.LoaderDocumentReader
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.resource.AbsoluteHttpExchange
import io.zenwave360.lsp.core.resource.ZenwaveResourceSettings
import io.zenwave360.lsp.core.visualization.DocumentFailureKind
import io.zenwave360.lsp.core.visualization.DocumentRequestException
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import io.zenwave360.lsp.core.zfl.resolveZdlUri
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val WS = "file:///ws/architecture"
/** Of a project without a `spec` block: the files are found by convention. */
private const val PROJECT = "$WS/project.md"

/** `zenwave/dossier`, spec:flows/dossier#dos-r23 #dos-r41 #dos-r42. */
class DossierRequestTest {

    private class Disk(vararg files: Pair<String, String>) : WorkspaceDirectories, DocumentReader {
        val texts = files.toMap(mutableMapOf())
        val reads = mutableListOf<String>()
        val unreadable = mutableSetOf<String>()

        /** Folders of the workspace folder with nothing in them. */
        var empty = 0

        /** `A` and `a` are the same file, as on Windows. */
        var ignoresCase = false

        override suspend fun realPath(path: String): String? {
            val files = texts.keys.map(LoaderDocumentReader::loaderLocation)
            return files.firstOrNull { it.equals(path, ignoresCase) } ?: files.firstOrNull { it.startsWith("$path/", ignoresCase) }?.take(path.length)
        }

        override suspend fun entries(path: String): List<DirectoryEntry>? {
            val prefix = path.trimEnd('/') + "/"
            if (path.trimEnd('/') in unreadable) return null
            if ("/empty" in path) return emptyList()
            val below = texts.keys.map(LoaderDocumentReader::loaderLocation).filter { it.startsWith(prefix, ignoreCase = true) }.map { it.drop(prefix.length) }
            if (below.isEmpty()) return null
            return below.map { it.substringBefore('/') }.distinct().map { name -> DirectoryEntry(name, below.any { it.startsWith("$name/") }) } +
                if (path.trimEnd('/').endsWith("/architecture")) List(empty) { DirectoryEntry("empty$it", true) } else emptyList()
        }

        override suspend fun read(uri: String): String {
            reads += uri
            if (uri in unreadable) throw IllegalStateException("access denied")
            return texts.entries.firstOrNull { FileUris.key(it.key).equals(FileUris.key(uri), ignoresCase) }?.value ?: throw IllegalStateException("$uri does not exist")
        }
    }

    private fun TestScope.server(disk: Disk, vararg folders: String = arrayOf(WS), http: (String) -> String = { error("fetched $it") }) = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule(), ZflLanguageModule()),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
        documentReader = disk,
        absoluteHttp = { url -> AbsoluteHttpExchange(200, null, http(url)) },
        workspaceDirectories = disk,
        indexScope = backgroundScope,
    ).also { it.startBackgroundIndex(folders.toList()) }

    private fun ZenwaveLanguageServer.open(uri: String, text: String) = open(DocumentSnapshot(DocumentRef(uri, "", 1), text))

    private suspend fun ZenwaveLanguageServer.ask(more: String = "", uri: String = PROJECT): JsonObject =
        Json.parseToJsonElement(dossier("""{"textDocument":{"uri":"$uri"}$more}""")).jsonObject

    /** The paths of a [kind], or of everything that is around the project.md. */
    private fun JsonObject.paths(kind: String? = null) =
        getValue("sources").jsonArray.map { it.jsonObject }.filter { if (kind == null) it.text("kind") != "PROJECT" else it.text("kind") == kind }.map { it.text("path") }

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    private fun JsonObject.uriOf(path: String) = getValue("sources").jsonArray.map { it.jsonObject }.single { it.text("path") == path }.text("uri")

    private val JsonObject.content get() = getValue("document").jsonObject.text("content")

    private val JsonObject.problems: List<String>
        get() = getValue("document").jsonObject.getValue("problems").jsonArray.map { p -> p.jsonObject.let { "${it["source"]?.jsonPrimitive?.content}: ${it.text("message")}" } }

    private fun zdl(entity: String) = """
        @aggregate entity $entity { code String }
        service ${entity}Service for ($entity) { create$entity($entity) $entity withEvents ${entity}Created }
        event ${entity}Created { code String }
    """.trimIndent()

    private fun zfl(zdl: String, name: String = "BuyFlow", entity: String = "Order") = """
        systems {
            @zdl($zdl) Shop { service ${entity}Service for ($entity) { commands: create$entity } }
        }
        flow $name {
            @actor(Customer) start Buy { code String }
            when Buy do create$entity { service Shop.${entity}Service emits ${entity}Created }
            end { completed: ${entity}Created }
        }
    """.trimIndent()

    private fun useCase(vararg links: String, title: String = "Buy") =
        "# $title\n\n- **Actor:** Customer\n- **Goal:** get it\n- **Outcomes:**\n  - it is bought\n- **Model:** ${links.joinToString { "[it]($it)" }}\n"

    private fun shop() = Disk(
        PROJECT to "# The shop\n",
        "$WS/business-flows/buy.zfl" to zfl("\"../../orders/orders.zdl\""),
        "$WS/use-cases/buy.md" to useCase("../business-flows/buy.zfl#BuyFlow"),
        "file:///ws/orders/orders.zdl" to zdl("Order"),
    )

    private val order = "../orders/orders.zdl"

    private val eventModel = "# Customer\n\n## Buy\n\n```mermaid\neventmodeling\n\ntf 01 ui Customer.Cart\ntf 02 cmd Order.createOrder\ntf 03 evt Order.OrderCreated\n```\n"

    /** The files with a limit of [maxFiles]. The text of a flow is the path of its model. */
    private suspend fun find(disk: Disk, maxFiles: Int, since: DossierSince? = null): DossierFiles {
        val host = object : DossierHost {
            override val directories = disk
            override fun openDocuments() = emptyList<String>()
            override suspend fun read(uri: String) = ClosedRead.Text(disk.read(uri))
            override fun zdlAlternatives(uri: String, text: String) = listOf(listOf(resolveZdlUri(uri, text)))
        }
        return DossierFinder(PROJECT, WS, host, FileSpellings(disk), maxFiles).find(null, since)
    }

    // ---- finding the files -------------------------------------------------------------------

    /** spec:flows/dossier#dos-r26. */
    @Test
    fun theEventModelsOfTheUseCasesBringTheZdlsTheyName() = runTest {
        val disk = Disk(
            PROJECT to "# Shop",
            "$WS/flows/other.zfl" to zfl("\"other.zdl\"", "OtherFlow", "Other"), "$WS/flows/other.zdl" to zdl("Other"),
            "$WS/use-cases/buy.md" to useCase("../eventmodeling/customer.md#buy", "../notes.md"),
            "$WS/eventmodeling/customer.md" to eventModel, "$WS/eventmodeling/unlinked.md" to eventModel, "$WS/notes.md" to "# Notes",
            "$WS/models/orders.zdl" to zdl("Order"), "$WS/models/unused.zdl" to zdl("Unused"),
        )
        val answer = server(disk).ask()

        assertEquals(listOf("eventmodeling/customer.md"), answer.paths("EVENT_MODEL"))
        assertEquals(listOf("flows/other.zdl", "models/orders.zdl"), answer.paths("ZDL"))
        assertEquals(listOf("use-cases/buy.md"), answer.paths("USE_CASE"))
        val content = answer.content
        assertContains(content, "\"Command OrderService.createOrder\"")
        assertContains(content, "tf 02 cmd Order.createOrder")
        assertContains(content, "(eventmodeling/customer.md#buy)")
        assertEquals(emptyList(), answer.problems.filter { "notes" !in it && "no use case reaches" !in it })
    }

    /** spec:flows/dossier#dos-r30, #dos-r41. */
    @Test
    fun aDossierOfAnIterationHasItsUseCasesAndItsContract() = runTest {
        val iteration = "$WS/docs/iterations/01-first/iteration.md"
        val disk = shop().also {
            it.texts["$WS/use-cases/other.md"] = useCase("../../orders/orders.zdl", title = "Other")
            it.texts["file:///ws/more/return.md"] = useCase("../orders/orders.zdl#OrderService.createOrder", title = "Return")
            it.texts["$WS/scope.md"] = "# Scope"
            it.texts[iteration] = "# 01-first\n\n- **Goal:** sell\n\n## Use cases\n\n- [Return](../../../../more/return.md)\n- [Buy](../../../use-cases/buy.md)\n- [Gone](gone.md)\n\n## Left out\n\n- Gifts: [scope](../../../scope.md)\n"
            it.texts["$WS/docs/iterations/01-first/verification-contract.md"] = "# 01-first\n\napproved:\n\n## G1 Paid once\n\n**Guarantee.** Never twice.\n"
        }
        val answer = server(disk).ask(uri = iteration)

        assertEquals(listOf("iteration.md"), answer.paths("ITERATION"))
        assertEquals(listOf("verification-contract.md"), answer.paths("VERIFICATION_CONTRACT"))
        assertEquals(listOf("../../../../more/return.md", "../../../use-cases/buy.md"), answer.paths("USE_CASE"))
        assertContains(answer.content, "### G1 Paid once")
        // Without a slash before it, it is how the document names it: from the root of the repository.
        assertContains(answer.content, "[`docs/iterations/01-first/iteration.md`](iteration.md)")
        assertEquals(1, answer.problems.size, answer.problems.toString())
        assertContains(answer.problems.single(), "gone.md is not among the files")
    }

    /** spec:flows/dossier#dos-r41, spec:flows/project-spec#ps-r14 and #ps-r16. */
    @Test
    fun aDossierOfAnIterationHasTheFilesThatTheBlockNames() = runTest {
        val iteration = "$WS/plan/01/goal.md"
        fun project(iterations: String) = "---\nspec:\n  - useCases: cases/*.md\n    eventModels: em/*.md\n    zdl: models/*.zdl\n    glossary: words.md\n    adrs: decisions/*.md\n    iterations:\n      files: $iterations\n      contract: checks.md\n---\n"
        val disk = Disk(
            "$WS/docs/project.md" to project("plan/*/goal.md"),
            "$WS/cases/buy.md" to useCase("../em/customer.md#buy"), "$WS/cases/other.md" to useCase("../models/loans.zdl", title = "Other"),
            "$WS/em/customer.md" to eventModel, "$WS/em/unlinked.md" to eventModel,
            "$WS/models/orders.zdl" to zdl("Order"), "$WS/models/loans.zdl" to zdl("Loan"),
            "$WS/words.md" to "| Identifier | Term | Definition |\n|---|---|---|\n| Order | Order | A purchase |\n| Loan | Loan | For a time |\n",
            "$WS/GLOSSARY.md" to "# No", "$WS/decisions/1.md" to "# One", "$WS/decisions/2.md" to "# Two", "$WS/docs/adr/3.md" to "# Three",
            iteration to "# 01\n\n- **Goal:** sell, see [two](../../decisions/2.md)\n\n## Use cases\n\n- [Buy](../../cases/buy.md)\n",
            "$WS/plan/01/checks.md" to "# 01\n\n## G1 Paid once\n\n**Guarantee.** Never twice.\n", "$WS/plan/01/verification-contract.md" to "# No",
        )
        val answer = server(disk).ask(uri = iteration)
        assertEquals(
            listOf("goal.md", "../../cases/buy.md", "checks.md", "../../em/customer.md", "../../models/orders.zdl", "../../models/loans.zdl", "../../decisions/1.md", "../../decisions/2.md", "../../words.md").sorted(),
            answer.paths().sorted(),
        )
        assertEquals(listOf("checks.md"), answer.paths("VERIFICATION_CONTRACT"))
        assertEquals(emptyList(), answer.problems)
        assertContains(answer.content, "### G1 Paid once")
        // Only what it links to, and the words of what it reaches.
        assertTrue("decisions/2.md" in answer.content && "decisions/1.md" !in answer.content)
        assertTrue("A purchase" in answer.content && "For a time" !in answer.content)

        // On the web the client finds the files.
        val web = server(disk.also { it.unreadable += listOf("/ws/architecture/plan", "/ws/architecture/models", "/ws/architecture/decisions") })
        assertEquals(listOf("checks.md", "../../models/orders.zdl"), web.ask(""","candidates":["$WS/models/orders.zdl"]""", iteration).let { it.paths("VERIFICATION_CONTRACT") + it.paths("ZDL") })
        disk.unreadable.clear()

        // In a folder with others nobody knows whose the contract is.
        disk.texts["$WS/plan/01/next.md"] = "# 02"
        disk.texts["$WS/docs/project.md"] = project("plan/*/*.md")
        assertEquals(emptyList(), server(disk).ask(uri = iteration).paths("VERIFICATION_CONTRACT"))

        // One of another repository is told its project.
        disk.texts["$WS/docs/project.md"] = project("'*/goal.md'").replace("    iterations:", "  - from: ../plans\n    iterations:")
        val away = "file:///ws/plans/01/goal.md"
        disk.texts += mapOf(away to "# 01\n\n## Use cases\n\n- [Buy](../../architecture/cases/buy.md)\n", "file:///ws/plans/01/checks.md" to "# 01")
        assertEquals(emptyList(), server(disk).ask(uri = away).paths("VERIFICATION_CONTRACT"))
        val told = server(disk).ask(""","project":"$WS/docs/project.md"""", away)
        assertEquals(listOf("checks.md"), told.paths("VERIFICATION_CONTRACT"))
        assertEquals(listOf("../../architecture/words.md"), told.paths("GLOSSARY"))
    }

    /** spec:flows/dossier#dos-r30, spec:flows/project-spec#ps-r3 and #ps-r5. */
    @Test
    fun aDossierOfAProjectHasTheFilesOfItsSpecBlock() = runTest {
        fun project(vararg lines: String) = "---\nspec:\n" + lines.joinToString("\n") + "\n---\n\n# Shop\n"
        val disk = Disk(
            "$WS/docs/project.md" to project(
                "  - useCases: docs/cases/*-*.md", "    eventModels: [docs/em/*.md, docs/cases/README.md]",
                "  - from: [../api, ../other]", "    zdl: [models/orders.zdl, models/gone.zdl]", "    zfl: flows/*.zfl", "    models: x",
            ),
            "$WS/docs/cases/02-back.md" to useCase("../../../other/flows/buy.zfl#BuyFlow", title = "Back"),
            "$WS/docs/cases/01-buy.md" to useCase("../em/customer.md#buy"),
            "$WS/docs/cases/README.md" to "# Index", "$WS/docs/em/customer.md" to eventModel,
            "$WS/docs/adr/1.md" to "# One",
            // By convention these would be in it.
            "$WS/use-cases/old.md" to useCase("../business-flows/old.zfl"), "$WS/business-flows/old.zfl" to zfl("\"old.zdl\"", "OldFlow"), "$WS/business-flows/old.zdl" to zdl("Old"),
            "file:///ws/api/models/orders.zdl" to zdl("Order"), "file:///ws/other/models/orders.zdl" to zdl("Other"),
            "file:///ws/other/flows/buy.zfl" to zfl("\"../../api/models/orders.zdl\""),
        )
        val project = "$WS/docs/project.md"
        val answer = server(disk).ask(uri = project)

        assertEquals(listOf("project.md"), answer.paths("PROJECT"))
        assertEquals(listOf("cases/01-buy.md", "cases/02-back.md"), answer.paths("USE_CASE"))
        assertEquals(listOf("em/customer.md"), answer.paths("EVENT_MODEL"))
        assertEquals(listOf("../../other/flows/buy.zfl"), answer.paths("ZFL"))
        assertEquals(listOf("../../api/models/orders.zdl"), answer.paths("ZDL"))
        assertEquals(listOf("adr/1.md"), answer.paths("ADR"))
        assertEquals(
            listOf(
                "project.md: line 8: Unknown key models: an entry of spec has from, useCases, eventModels, zdl, zfl, openapi, asyncapi, iterations, glossary, adrs",
                "project.md: line 4: cases/README.md is not an event model of a known format",
                "project.md: line 6: there is no models/gone.zdl in ../api, ../other",
            ),
            answer.problems,
        )
        // Without the folder next door the file comes from the address.
        val away = Disk("$WS/docs/project.md" to project("  - from: [../gone, \"https://example.com/api\"]", "    zdl: orders.zdl"))
        val remote = server(away, http = { if (it == "https://example.com/api/orders.zdl") zdl("Order") else error("fetched $it") })
        remote.applyResourceSettings(ZenwaveResourceSettings(allowedDomains = listOf("example.com")))
        remote.ask(uri = project).let {
            assertEquals(listOf("https://example.com/api/orders.zdl"), it.paths("ZDL"))
            assertEquals(emptyList(), it.problems)
        }
        // On the web the client finds the files, and the server cannot list them.
        val web = server(disk.also { it.unreadable += listOf("/ws/architecture/docs/cases", "/ws/architecture/docs/em") }).ask(""","candidates":["$WS/docs/cases/01-buy.md","$WS/docs/em/customer.md"]""", project)
        assertEquals(listOf("cases/01-buy.md"), web.paths("USE_CASE"))
        assertEquals(listOf("em/customer.md"), web.paths("EVENT_MODEL"))
        // Without the block the files are the ones by convention.
        disk.texts["$WS/docs/project.md"] = "# Shop\n"
        assertEquals(listOf("../use-cases/old.md"), server(disk).ask(uri = project).paths("USE_CASE"))
    }

    /** spec:flows/project-spec#ps-r2 */
    @Test
    fun useCasesCanBeNested() = runTest {
        val disk = Disk(
            "$WS/docs/project.md" to "---\nspec:\n  - useCases: docs/use-cases/**/*-*.md\n---\n\n# Shop\n",
            "$WS/docs/use-cases/01-buy.md" to "# Buy", "$WS/docs/use-cases/citizen/02-pay.md" to "# Pay", "$WS/docs/use-cases/citizen/vip/03-skip.md" to "# Skip",
            "$WS/docs/use-cases/citizen/README.md" to "# Index", "$WS/docs/use-cases/.old/04-gone.md" to "# Gone", "$WS/docs/use-cases/node_modules/05-other.md" to "# Other",
        )
        suspend fun paths(more: String = "") = Json.parseToJsonElement(server(disk).projectFiles("""{"textDocument":{"uri":"$WS/docs/project.md"}$more}""")).jsonObject
            .getValue("files").jsonArray.map { it.jsonObject.text("path") }
        assertEquals(listOf("docs/use-cases/01-buy.md", "docs/use-cases/citizen/02-pay.md", "docs/use-cases/citizen/vip/03-skip.md"), paths().sorted())
        // On the web the client finds them.
        disk.unreadable += listOf("/ws/architecture/docs/use-cases", "/ws/architecture/docs/use-cases/citizen")
        assertEquals(listOf("docs/use-cases/citizen/02-pay.md"), paths(""","candidates":["$WS/docs/use-cases/citizen/02-pay.md","$WS/docs/use-cases/.old/04-gone.md"]"""))
    }

    /** spec:flows/project-spec#ps-r7, #ps-r9 */
    @Test
    fun theFilesOfAProjectHaveTheirTitleAndTheirPlace() = runTest {
        val disk = Disk(
            "$WS/docs/project.md" to """
                ---
                spec:
                  - useCases: docs/use-cases/*-*.md
                    eventModels: [docs/em/*.md, docs/em/shop.mmd]
                    zfl: docs/flows/gone.zfl
                    other: x
                  - from: [../nowhere, "../orders", "https://e.org/orders/main"]
                    zdl: orders.zdl
                    zfl: buy.zfl
                    openapi: api/openapi.yml
                    asyncapi: [api/asyncapi.json, api/none.yml]
                ---

                # The *Shop* #

                What we [sell](x.md), and
                `how`.

                More.
            """.trimIndent(),
            "$WS/docs/use-cases/02-pay.md" to "---\ntitle: no\n---\n# Pay an order\n",
            "$WS/docs/use-cases/01-buy.md" to "no heading",
            "$WS/docs/use-cases/README.md" to "# Index",
            "$WS/docs/em/customer.md" to eventModel,
            "$WS/docs/em/notes.md" to "# Notes",
            "$WS/docs/em/shop.mmd" to "eventmodeling\n\ntf 01 ui Customer.Cart\n",
            "file:///ws/orders/orders.zdl" to "config {\n    id \"urn:orders\"\n    title \"Orders - Checkout\"\n}\nentity Order {",
            "file:///ws/orders/buy.zfl" to "flow BuyFlow {\n}\nflow ReturnFlow {\n}",
            "file:///ws/orders/api/openapi.yml" to "openapi: 3.0.0\ninfo:\n  version: 1\n  title: \"Orders API\" # the one\npaths: {}",
        )
        val server = server(disk) { if (it.endsWith("asyncapi.json")) """{"asyncapi":"3.0.0","info":{"title":"Orders events"}}""" else error("404") }
        server.applyResourceSettings(ZenwaveResourceSettings(allowedDomains = listOf("e.org")))
        val answer = Json.parseToJsonElement(server.projectFiles("""{"textDocument":{"uri":"$WS/docs/project.md"}}""")).jsonObject
        assertEquals(listOf("The Shop", "What we sell, and how."), listOf(answer.text("title"), answer.text("summary")))
        assertEquals(
            listOf(
                "useCases docs/use-cases/01-buy.md 01-buy.md null", "useCases docs/use-cases/02-pay.md Pay an order null",
                "eventModels docs/em/customer.md Customer null", "eventModels docs/em/shop.mmd shop.mmd null",
                "zdl ../orders/orders.zdl Orders - Checkout ../orders", "zfl ../orders/buy.zfl BuyFlow, ReturnFlow ../orders",
                "openapi ../orders/api/openapi.yml Orders API ../orders", "asyncapi https://e.org/orders/main/api/asyncapi.json Orders events https://e.org/orders/main",
            ).sorted(),
            answer.getValue("files").jsonArray.map { it.jsonObject }.map { "${it.text("kind")} ${it.text("path")} ${it.text("title")} ${it["from"]?.jsonPrimitive?.content}" }.sorted(),
        )
        assertEquals(
            listOf("zfl docs/flows/gone.zfl 5 []", """asyncapi api/none.yml 11 ["../nowhere","../orders","https://e.org/orders/main"]"""),
            answer.getValue("missing").jsonArray.map { it.jsonObject }.map { "${it.text("kind")} ${it.text("path")} ${it.text("line")} ${it.getValue("tried")}" },
        )
        val problems = answer.getValue("problems").jsonArray.map { it.jsonObject.text("line") + " " + it.jsonObject.text("message") }
        assertTrue(problems.size == 2 && problems[0] == "4 docs/em/notes.md is not an event model of a known format" && problems[1].startsWith("6 Unknown key other"), problems.toString())

        // The client finds them where the server cannot list; the text of the editor goes first.
        disk.unreadable += "/ws/architecture/docs/use-cases"
        server.open("$WS/docs/use-cases/02-pay.md", "# Pay now")
        val found = Json.parseToJsonElement(server.projectFiles("""{"textDocument":{"uri":"$WS/docs/project.md"},"candidates":["$WS/docs/use-cases/01-buy.md"]}""")).jsonObject
        assertEquals(listOf("01-buy.md", "Pay now"), found.getValue("files").jsonArray.map { it.jsonObject }.filter { it.text("kind") == "useCases" }.map { it.text("title") })

        disk.texts["$WS/docs/project.md"] = "# Shop\n\n| a | b |\n"
        val plain = Json.parseToJsonElement(server.projectFiles("""{"textDocument":{"uri":"$WS/docs/project.md"}}""")).jsonObject
        assertEquals("false [] null", "${plain.text("hasSpec")} ${plain["files"]} ${plain["summary"]}")
        assertFailsWith<DocumentRequestException> { server.projectFiles("""{"textDocument":{"uri":"$WS/docs/other.md"}}""") }
        assertFailsWith<InvalidRequestParamsException> { server.projectFiles("""{"textDocument":{"uri":"$WS/docs/project.md"},"candidates":"a"}""") }
    }

    /** spec:flows/project-spec#ps-r13, ps-r14, ps-r15, ps-r16. */
    @Test
    fun theIterationsOfAProjectHaveWhatIsBesideThem() = runTest {
        val it = "$WS/docs/iterations"
        val disk = Disk(
            "$WS/docs/project.md" to "---\nspec:\n  - useCases: docs/use-cases/*.md\n---\n\n# Shop\n",
            "$WS/docs/use-cases/buy.md" to "# Buy\n\n- **Actor:** Buyer, or staff\n", "$WS/docs/use-cases/pay.md" to "# Pay",
            "$it/9-first/iteration.md" to "# First\n\n## Use cases\n\n- [Pay](../../use-cases/pay.md)\n- [Buy](../../use-cases/buy.md) outcomes 1\n- [Gone](../../use-cases/gone.md)\n\n## Left out\n\n[Scope](../../scope.md)\n",
            "$it/9-first/verification-contract.md" to "# C\n\napproved: 2026-12-28\n", "$it/9-first/evc.md" to "# The checks\n",
            "$it/9-first/assurance-report.md" to "# R\n\n- **Result:** 1 of 2 *guarantees* demonstrated\n\n## Decision\n\nreleased: no, it is slow\n",
            "$it/10-next/iteration.md" to "no title", "$it/10-next/verification-contract.md" to "# C\n\napproved:\n", "$it/10-next/tour/buy.architect.md" to "# T",
            "$WS/docs/tasks.md" to "# Tasks", "$WS/GLOSSARY.md" to "# Words", "$WS/docs/adr/1.md" to "# One decision",
        )
        suspend fun answer() = Json.parseToJsonElement(server(disk).projectFiles("""{"textDocument":{"uri":"$WS/docs/project.md"}}""")).jsonObject
        val usual = answer()
        assertEquals(listOf("useCases Buy Buyer, or staff", "useCases Pay null", "glossary Words null", "adrs One decision null"), usual.getValue("files").jsonArray.map { it.jsonObject }.map { "${it.text("kind")} ${it.text("title")} ${it["actor"]?.jsonPrimitive?.content}" })
        fun short(json: kotlinx.serialization.json.JsonElement?) = json.toString().replace("$WS/docs/", "").replace("\"", "")
        assertEquals(
            listOf(
                "{path:docs/iterations/10-next/iteration.md,uri:iterations/10-next/iteration.md,title:iteration.md,shared:false,useCases:[],contract:{uri:iterations/10-next/verification-contract.md,approved:},others:[]}",
                "{path:docs/iterations/9-first/iteration.md,uri:iterations/9-first/iteration.md,title:First,shared:false,useCases:[use-cases/pay.md,use-cases/buy.md],contract:{uri:iterations/9-first/verification-contract.md,approved:2026-12-28}," +
                    "report:{uri:iterations/9-first/assurance-report.md,result:1 of 2 guarantees demonstrated,released:no},others:[{uri:iterations/9-first/evc.md,title:The checks}]}",
            ),
            usual.getValue("iterations").jsonArray.map { short(it) },
        )
        assertEquals("[{path:docs/tasks.md,uri:tasks.md}] []", "${short(usual["boards"])} ${usual["missing"]}")

        // In a shared folder there is neither; the names are the ones of the block, and the board is of this repository.
        disk.texts["$WS/docs/project.md"] = "---\nspec:\n  - useCases: docs/use-cases/*.md\n  - from: ../plans\n    iterations:\n      files: [v/*.md, one/it.md]\n      contract: evc.md\n      board: plan/board.md\n" +
            "  - iterations: {files: docs/none.md, board: https://e.org/b}\n    glossary: words.md\n---\n\n# Shop\n"
        disk.texts += mapOf(
            "file:///ws/plans/v/1.md" to "# V1\n\n[Buy](../../architecture/docs/use-cases/buy.md)", "file:///ws/plans/v/2.md" to "# V2", "file:///ws/plans/v/evc.md" to "# Not one",
            "file:///ws/plans/one/it.md" to "# One", "file:///ws/plans/one/evc.md" to "# C\n\napproved: soon", "$WS/plan/board.md" to "# B",
        )
        val own = answer()
        assertEquals(
            listOf("V1 true [use-cases/buy.md] null ../plans", "Not one true [] null ../plans", "V2 true [] null ../plans", "One false [] {uri:file:///ws/plans/one/evc.md} ../plans").sorted(),
            own.getValue("iterations").jsonArray.map { it.jsonObject }.map { "${it.text("title")} ${it.text("shared")} ${short(it["useCases"])} ${short(it["contract"])} ${it.text("from")}" }.sorted(),
        )
        assertEquals("[{path:plan/board.md,uri:$WS/plan/board.md}]", short(own["boards"]))
        assertEquals(listOf("iterations docs/none.md", "glossary words.md"), own.getValue("missing").jsonArray.map { it.jsonObject }.map { "${it.text("kind")} ${it.text("path")}" })
        assertEquals(listOf("a/2", "a/9-b", "a/10-a", "b"), listOf("b", "a/10-a", "a/2", "a/9-b").sortedWith(NaturalOrder))
    }

    @Test
    fun theOpenQuestionsSayWhichIterationsTheyStop() = runTest {
        val q = "$WS/docs/questions"
        fun iteration(vararg useCases: String) = "# One\n\n" + useCases.joinToString("\n") { "- [x](../../use-cases/$it.md)" }
        val disk = Disk(
            "$WS/docs/project.md" to "---\nspec:\n  - useCases: docs/use-cases/*.md\n---\n\n# Shop\n",
            "$WS/docs/use-cases/buy.md" to "# Buy", "$WS/docs/use-cases/pay.md" to "# Pay", "$WS/docs/use-cases/old.md" to "# Old", "$WS/docs/use-cases/later.md" to "# Later",
            "$WS/docs/iterations/1/iteration.md" to iteration("old", "buy"), "$WS/docs/iterations/1/assurance-report.md" to "# R\n\nreleased: 2026-12-28\n",
            "$WS/docs/iterations/2/iteration.md" to iteration("buy", "pay"), "$WS/docs/iterations/2/assurance-report.md" to "# R\n\nreleased: no\n",
            "$WS/docs/iterations/3/iteration.md" to iteration("buy"),
        )
        suspend fun answer() = Json.parseToJsonElement(server(disk).projectFiles("""{"textDocument":{"uri":"$WS/docs/project.md"}}""")).jsonObject.getValue("questions").jsonArray.map { it.jsonObject }
        assertEquals(emptyList(), answer())

        fun question(number: String, blocks: String) = "$q/Q-$number.md" to "# Q-$number One\n\nstatus: open\n$blocks\n\n## Problem\n"
        disk.texts += mapOf(
            question("10-two", "blocks: [Pay](../use-cases/pay.md), T-08"), question("1", "blocks: [Buy](../use-cases/buy.md)"), question("2", "blocks: [Old](../use-cases/old.md)"),
            question("3", "blocks: [Later](../use-cases/later.md)"), question("4", "blocks: T-08, T-09"), question("5", "blocks: all"), question("6", "blocks: nothing"),
            question("7", "iteration: all"), question("8", "blocks: nothing yet"), question("9", "blocks: [Pay](../use-cases/pay.md), [Scope](../scope.md)"),
            "$q/README.md" to "# The questions", "$WS/docs/use-cases/Q-11.md" to "# Not one",
        )
        fun short(json: kotlinx.serialization.json.JsonElement?) = json!!.jsonArray.joinToString(",") { it.jsonPrimitive.content.removePrefix("$WS/docs/").removeSuffix(".md").removeSuffix("/iteration") }
        assertEquals(
            listOf(
                "Q-1 One | false | use-cases/buy |  | iterations/3,iterations/2 | null",
                "Q-2 One | false | use-cases/old |  |  | null",
                "Q-3 One | false | use-cases/later |  |  | null",
                "Q-4 One | false |  | T-08,T-09 |  | null",
                "Q-5 One | true |  |  | iterations/3,iterations/2 | null",
                "Q-6 One | false |  |  |  | null",
                "Q-7 One | false |  |  |  | It does not say what it blocks",
                "Q-8 One | false |  |  |  | What it blocks cannot be read: nothing yet",
                "Q-9 One | false | use-cases/pay |  | iterations/2 | It blocks ../scope.md, which is no use case of the project",
                "Q-10-two One | false | use-cases/pay | T-08 | iterations/2 | null",
            ),
            answer().map { "${it.text("title")} | ${it.text("all")} | ${short(it["useCases"])} | ${short(it["tasks"])} | ${short(it["iterations"])} | ${it["problem"]?.jsonPrimitive?.content}" },
        )
        assertEquals("docs/questions/Q-1.md", answer().first().text("path"))
    }

    @Test
    fun aFileOfAnotherVersionHasTheKindItHasNow() = runTest {
        val disk = shop().also { it.texts["$WS/em/customer.md"] = eventModel }
        fun old(path: String, text: String = eventModel) = DocsSource(SourceKind.USE_CASE, path, text)
        val since = find(disk, 100, DossierSince("v1", listOf(old("em/customer.md"), old("use-cases/buy.md"), old("project.md", "# Shop")))).since!!
        assertEquals(mapOf("em/customer.md" to SourceKind.EVENT_MODEL, "use-cases/buy.md" to SourceKind.USE_CASE, "project.md" to SourceKind.PROJECT), since.sources.associate { it.path to it.kind })
    }

    @Test
    fun theFilesAreFoundByConventionAndByTheirLinks() = runTest {
        val disk = shop()
        disk.texts += mapOf(
            "$WS/use-cases/sell.md" to useCase("../../catalog/products.zdl#Product", title = "Sell"),
            "$WS/use-cases/drafts/idea.md" to "# Not a use case",
            "$WS/notes/use-cases/other.md" to "# No flows beside it",
            "$WS/README.md" to "# Readme",
            "$WS/GLOSSARY.md" to "| Identifier | Term | Definition |\n|---|---|---|\n| Order | Order | A purchase |\n",
            "$WS/docs/adr/0001-one.md" to "# One",
            "$WS/docs/guide.md" to "# Guide",
            "$WS/more/flows/pay.zfl" to zfl("\"pay.zdl\"", "PayFlow", "Payment"),
            "$WS/more/flows/pay.zdl" to zdl("Payment"),
            "$WS/more/unused.zdl" to zdl("Unused"),
            "file:///ws/catalog/products.zdl" to zdl("Product"),
        )
        for (skipped in listOf("node_modules/a", "build", "target", "dist", ".git")) disk.texts["$WS/$skipped/flows/no.zfl"] = zfl("\"no.zdl\"")

        val answer = server(disk).ask()

        assertEquals(
            listOf(
                "PROJECT project.md",
                "USE_CASE use-cases/buy.md", "USE_CASE use-cases/sell.md",
                "ZFL business-flows/buy.zfl", "ZFL more/flows/pay.zfl",
                "ZDL $order", "ZDL more/flows/pay.zdl", "ZDL ../catalog/products.zdl",
                "ADR docs/adr/0001-one.md", "GLOSSARY GLOSSARY.md",
            ),
            answer.getValue("sources").jsonArray.map { it.jsonObject }.map { "${it.text("kind")} ${it.text("path")}" },
        )
        assertEquals("file:///ws/orders/orders.zdl", answer.uriOf(order))
        assertEquals(emptyList(), answer.problems)
        assertContains(answer.content, "createOrder")
    }

    /** spec:flows/dossier#dos-r32, and not from the folder of the document. */
    @Test
    fun theSourcesAreSaidFromTheRootOfTheRepository() = runTest {
        suspend fun sources(disk: Disk) = Regex("""\[`([^`:]+)(?::\d+)?`\]\((?!#)[^)" ]*\)""").findAll(server(disk).ask().content).map { it.groupValues[1] }.toSet()
        // without git it is the one of the project
        assertEquals(setOf("use-cases/buy.md", "business-flows/buy.zfl"), sources(shop()))
        val mono = shop().also { it.texts["file:///ws/.git/HEAD"] = "" }
        assertEquals(setOf("architecture/use-cases/buy.md", "architecture/business-flows/buy.zfl"), sources(mono))
    }

    @Test
    fun windowsAndPercentEncodedAddressesGiveTheSamePathsAsOnLinux() = runTest {
        fun disk(root: String) = Disk(
            "$root/arquitectura espa\u00f1ola/flujos de negocio/comprar ya.zfl" to zfl("\"../../\u00f3rdenes api/\u00f3rdenes.zdl\""),
            "$root/arquitectura espa\u00f1ola/use-cases/comprar.md" to useCase(
                "../flujos%20de%20negocio/comprar%20ya.zfl#BuyFlow", "../../%C3%B3rdenes%20api/%C3%B3rdenes.zdl#Order", "../../\u00f3rdenes%20api/\u00f3rdenes.zdl#Order",
            ),
            "$root/\u00f3rdenes api/\u00f3rdenes.zdl" to zdl("Order"), "$root/arquitectura espa\u00f1ola/project.md" to "# Shop",
        )
        val folder = "arquitectura%20espa%C3%B1ola"
        val linux = server(disk("file:///ws"), "file:///ws/$folder").ask(uri = "file:///ws/$folder/project.md")
        assertEquals(listOf("use-cases/comprar.md", "flujos de negocio/comprar ya.zfl", "../\u00f3rdenes api/\u00f3rdenes.zdl"), linux.paths())
        assertEquals(emptyList(), linux.problems)
        assertEquals("file:///ws/%C3%B3rdenes%20api/%C3%B3rdenes.zdl", linux.uriOf("../\u00f3rdenes api/\u00f3rdenes.zdl"))

        for ((sent, opened) in listOf("file:///c%3A/ws" to "file:///c%3A/ws", "file:///C:/ws" to "file:///c%3A/ws")) {
            val windows = server(disk("file:///c:/ws"), "$opened/$folder").ask(uri = "$sent/$folder/project.md")
            assertEquals(linux.paths(), windows.paths())
            assertEquals(linux["document"], windows["document"])
            assertEquals("file:///c:/ws/%C3%B3rdenes%20api/%C3%B3rdenes.zdl", windows.uriOf("../\u00f3rdenes api/\u00f3rdenes.zdl"))
        }
    }

    @Test
    fun onlyTheWorkspaceFolderOfTheProjectIsListed() = runTest {
        val disk = shop()
        disk.texts["file:///ws/other/flows/other.zfl"] = zfl("\"other.zdl\"")
        assertEquals(listOf("business-flows/buy.zfl"), server(disk, "file:///ws/other", WS).ask().paths("ZFL"))
        assertEquals(listOf("business-flows/buy.zfl"), server(disk, "file:///ws", WS).ask().paths("ZFL"), "the innermost one")
        assertEquals(listOf("../other/flows/other.zfl", "business-flows/buy.zfl"), server(disk, "file:///ws").ask().paths("ZFL"))
            }

    @Test
    fun outsideTheWorkspaceOnlyWhatTheDocumentLinksToIsLookedAt() = runTest {
        val disk = shop()
        disk.texts["$WS/01/iteration.md"] = "# 01\n\n## Use cases\n\n- [Buy](../use-cases/buy.md)\n"
        disk.texts["$WS/use-cases/more.md"] = useCase("../business-flows/buy.zfl", title = "More")
        val server = server(disk, "file:///elsewhere")
        server.open("$WS/business-flows/new.zfl", zfl("\"../../orders/orders.zdl\"", "NewFlow"))
        val near = server.ask(uri = "$WS/01/iteration.md")
        assertEquals(listOf("iteration.md", "../use-cases/buy.md", "../business-flows/buy.zfl", "../../orders/orders.zdl"), near.paths())
        val outside = "it is outside every workspace folder, so only what it links to was found: open the folder of the project"
        assertEquals(listOf("iteration.md: $outside"), near.problems)
        assertEquals(listOf("project.md: $outside"), server.ask().let { assertEquals(emptyList(), it.paths()); it.problems })
        assertEquals(emptyList(), server(Disk(PROJECT to "# Shop")).ask().problems, "inside a workspace folder")
        // The block names its files.
        disk.texts[PROJECT] = "---\nspec:\n  - zfl: business-flows/buy.zfl\n---\n"
        assertEquals(listOf("business-flows/buy.zfl", order), server.ask().paths())
        assertEquals(emptyList(), server.ask().problems)
    }

    @Test
    fun aSearchHasALimitOfFoldersAndOfFilesAndSaysIt() = runTest {
        val folders = shop()
        folders.empty = DossierFinder.MAX_FOLDERS
        folders.texts["$WS/a/flows/deep.zfl"] = zfl("\"deep.zdl\"")
        val first = server(folders).ask()
        assertEquals(listOf("only the first 2000 folders of the workspace folder were looked at"), first.problems.map { it.substringAfter(": ").substringBefore(':') })
        assertEquals(listOf("business-flows/buy.zfl"), first.paths("ZFL"), "the nearest first")

        val files = shop()
        repeat(DossierFinder.MAX_FILES + 5) { files.texts["$WS/docs/adr/$it.md"] = "# $it" }
        val answer = server(files).ask()
        assertEquals(DossierFinder.MAX_FILES - 1, answer.paths().size)
        assertEquals(listOf("use-cases/buy.md", "business-flows/buy.zfl", order), answer.paths().take(3))
        assertEquals(1, answer.problems.size, answer.problems.toString())
        assertContains(answer.problems.single(), Regex("only 500 files were read and 9 \\(docs/adr/\\d+.md, docs/adr/\\d+.md, docs/adr/\\d+.md, …\\) were left out"))
        assertEquals(DossierFinder.MAX_FILES - 4, files.reads.count { "/adr/" in it })
    }

    @Test
    fun withTooManyFilesEachFlowWithItsModelsGoesFirst() = runTest {
        val disk = shop()
        for (i in 1..5) disk.texts += mapOf("$WS/a/f$i.zfl" to "f$i.zdl", "$WS/a/f$i.zdl" to "")
        disk.texts["$WS/business-flows/buy.zfl"] = "../../orders/orders.zdl"
        val found = find(disk, 8)
        assertEquals(listOf("project.md", "use-cases/buy.md", "a/f1.zfl", "a/f2.zfl", "business-flows/buy.zfl", "a/f1.zdl", "a/f2.zdl", order), found.files.map { it.source.path })
        assertEquals(listOf("only 8 files were read and 3 (a/f3.zfl, a/f4.zfl, a/f5.zfl) were left out"), found.problems.map { it.message })
        assertEquals(emptyList(), find(disk, 14).problems)
    }

    @Test
    fun aFileHasOneIdWhateverTheCaseOfItsLinksWhereTheFileSystemIgnoresIt() = runTest {
        fun disk() = shop().also {
            it.texts["$WS/business-flows/more (1).zfl"] = zfl("\"../../Orders/ORDERS.zdl\"", "MoreFlow")
            it.texts["$WS/use-cases/buy.md"] = useCase("../Business-Flows/BUY.zfl#BuyFlow", "../business-flows/More%20%281%29.zfl#MoreFlow", "../../ORDERS/orders.zdl")
        }
        val windows = disk().apply { ignoresCase = true }
        val server = server(windows)
        for (step in listOf("closed", "open with another case")) {
            val answer = server.ask()
            assertEquals(listOf("use-cases/buy.md", "business-flows/buy.zfl", "business-flows/more (1).zfl", order), answer.paths(), step)
            assertEquals(emptyList(), answer.problems, step)
            assertEquals("file:///ws/orders/orders.zdl", answer.uriOf(order))
            assertEquals(step != "closed", "Aggregate Lost" in answer.content)
            server.open("file:///ws/Orders/ORDERS.zdl", zdl("Order") + "\n@aggregate entity Lost { code String }")
        }

        // Only a reference of a `@zdl`, whatever is before it.
        val path = "../../Orders/ORDERS.zdl"
        val odd = disk().apply { ignoresCase = true }
        odd.texts["$WS/business-flows/more (1).zfl"] = "// the shop's flow\n" + zfl("'../../none (1).zdl', \"$path\"", "MoreFlow")
            .replace("flow MoreFlow", "/** It's in \"$path\" and '$path' */\nflow MoreFlow")
        val described = server(odd).ask()
        assertEquals(emptyList(), described.problems)
        assertEquals(listOf(order), described.paths("ZDL"))

        val linux = server(disk()).ask()
        assertEquals(listOf("use-cases/buy.md", "business-flows/buy.zfl", "business-flows/more (1).zfl", order), linux.paths())
        assertEquals(1, linux.problems.count { it.startsWith("business-flows/more (1).zfl: ") && "ORDERS.zdl" in it }, linux.problems.toString())
        assertEquals(3, linux.problems.count { it.startsWith("use-cases/buy.md: ") }, linux.problems.toString())
    }

    @Test
    fun anAddressWithAnotherCaseIsInItsWorkspaceFolder() = runTest {
        val disk = shop().apply { ignoresCase = true }
        val answer = server(disk, "file:///WS/architecture").ask(uri = "file:///ws/Architecture/project.md")
        assertEquals(listOf("use-cases/buy.md", "business-flows/buy.zfl", order), answer.paths())
        assertEquals("$WS/use-cases/buy.md", answer.uriOf("use-cases/buy.md"))
        assertEquals(emptyList(), answer.problems)
        disk.ignoresCase = false
        assertFailsWith<DocumentRequestException> { server(disk).ask(uri = "file:///ws/Architecture/project.md") }
    }

    @Test
    fun theFirstZdlOfAListThatIsThereIsTheOneRead() = runTest {
        val disk = shop()
        disk.texts["$WS/business-flows/buy.zfl"] = zfl("\"../../missing/orders.zdl\", \"../../orders/orders.zdl\", \"https://example.com/orders.zdl\"")
        val answer = server(disk).ask()
        assertEquals(listOf(order), answer.paths("ZDL"))
        assertEquals(emptyList(), answer.problems)
    }

    @Test
    fun eachFlowReadsTheFirstZdlOfItsOwnListThatIsThere() = runTest {
        val disk = shop()
        disk.texts["$WS/business-flows/buy.zfl"] = zfl("\"../../orders/orders.zdl\", \"../../orders/old.zdl\"")
        disk.texts["$WS/business-flows/rebuy.zfl"] = zfl("\"../../orders/old.zdl\", \"../../orders/orders.zdl\"", "RebuyFlow")
        disk.texts["file:///ws/orders/old.zdl"] = zdl("Order")
        disk.texts["$WS/use-cases/buy.md"] = useCase("../business-flows/rebuy.zfl#RebuyFlow")
        val answer = server(disk).ask()
        assertEquals(listOf(order, "../orders/old.zdl"), answer.paths("ZDL"))
        assertEquals(emptyList(), answer.problems)
        val design = answer.content.substringAfter("### Buy").substringBefore("\n#")
        assertTrue("(../orders/old.zdl#" in design && "($order#" !in design, design)
    }

    @Test
    fun aRemoteZdlOfAnAllowedDomainIsReadAndJoinedToItsFlow() = runTest {
        val disk = shop()
        disk.texts["$WS/business-flows/buy.zfl"] = zfl("\"https://example.com/orders.zdl\"")
        val server = server(disk, http = { zdl("Order") })
        server.applyResourceSettings(ZenwaveResourceSettings(allowedDomains = listOf("example.com")))
        val answer = server.ask()
        assertEquals(listOf("https://example.com/orders.zdl"), answer.paths("ZDL"))
        assertEquals(emptyList(), answer.problems)
        assertContains(answer.content, Regex("\\(https://example.com/orders.zdl#L\\d+ \"Command OrderService.createOrder\"\\)"))
    }

    @Test
    fun aRemoteZdlOutsideTheAllowedDomainsIsNotFetched() = runTest {
        val disk = shop()
        disk.texts["$WS/business-flows/buy.zfl"] = zfl("\"https://example.com/orders.zdl\"")
        val answer = server(disk).ask()
        assertEquals(emptyList(), answer.paths("ZDL"))
        assertEquals(1, answer.problems.count { "https://example.com/orders.zdl" in it }, answer.problems.toString())
    }

    @Test
    fun aModelOfAMissingSiblingRepositoryIsOneWarning() = runTest {
        val disk = shop()
        disk.texts -= "file:///ws/orders/orders.zdl"
        val answer = server(disk).ask()
        assertEquals(listOf("use-cases/buy.md", "business-flows/buy.zfl"), answer.paths())
        assertEquals(listOf("business-flows/buy.zfl"), answer.problems.filter { "orders.zdl" in it }.map { it.substringBefore(':') })
    }

    @Test
    fun aFlowThatAUseCaseLinksInAnotherRepositoryBringsItsZdl() = runTest {
        val disk = shop()
        disk.texts["$WS/use-cases/buy.md"] = useCase("../../payments/flows/pay.zfl#PayFlow")
        disk.texts["file:///ws/payments/flows/pay.zfl"] = zfl("\"../pay.zdl\"", "PayFlow", "Payment")
        disk.texts["file:///ws/payments/pay.zdl"] = zdl("Payment")
        val answer = server(disk).ask()
        assertEquals(listOf("business-flows/buy.zfl", "../payments/flows/pay.zfl"), answer.paths("ZFL"))
        assertEquals(listOf(order, "../payments/pay.zdl"), answer.paths("ZDL"))
        assertEquals(emptyList(), answer.problems)
    }

    @Test
    fun noOtherKindOfFileIsEverRead() = runTest {
        val disk = shop()
        val secrets = listOf("file:///ws/secret.pem", "file:///ws/.env", "file:///ws/api.yml")
        secrets.forEach { disk.texts[it] = "secret" }
        disk.texts["$WS/business-flows/buy.zfl"] = zfl("\"../../secret.pem#.zdl\", \"../../.env\"")
        disk.texts["$WS/use-cases/buy.md"] = useCase("../../secret.pem", "../../secret.pem?.zdl", "../../api.yml#x.zdl", "file:///ws/secret.pem")
        val server = server(disk)
        server.ask()
        disk.texts[PROJECT] = "---\nspec:\n  - zdl: [../secret.pem, \"../secret.pem#.zdl\"]\n    zfl: ../.env\n---\n"
        server.ask()
        assertEquals(emptyList(), disk.reads.filter { uri -> LoaderDocumentReader.loaderLocation(uri).let { path -> listOf(".zfl", ".zdl", ".md").none(path::endsWith) } })
    }

    @Test
    fun aFileThatCannotBeReadIsAProblem() = runTest {
        val disk = shop()
        disk.unreadable += "$WS/use-cases/buy.md"
        assertContains(server(disk).ask().problems, "use-cases/buy.md: the file cannot be read")
    }

    // ---- the editor --------------------------------------------------------------------------

    @Test
    fun theTextOfTheEditorGoesBeforeTheOneOnDisk() = runTest {
        val server = server(shop())
        server.open("file:///ws/orders/orders.zdl", zdl("Order") + "\n@aggregate entity Lost { code String }")
        server.open("$WS/use-cases/return.md", useCase("../business-flows/buy.zfl#BuyFlow", title = "Return it"))
        server.open("$WS/business-flows/new.zfl", zfl("\"new.zdl\"", "NewFlow"))
        server.open("$WS/build/flows/no.zfl", zfl("\"new.zdl\"", "NoFlow"))
        val answer = server.ask()
        assertContains(server.ask(""","design":{}""").content, "#### `Lost`")
        assertEquals(listOf("use-cases/buy.md", "use-cases/return.md"), answer.paths("USE_CASE"), "one that was never saved")
        assertEquals(listOf("business-flows/buy.zfl", "business-flows/new.zfl"), answer.paths("ZFL"))
        assertContains(answer.content, "Return it")

        server.close("$WS/use-cases/return.md")
        assertEquals(listOf("use-cases/buy.md"), server.ask().paths("USE_CASE"))
    }

    @Test
    fun withoutFoldersToListTheOpenDocumentsAndTheCandidatesAreFound() = runTest {
        val web = "vscode-vfs://github/shop/architecture"
        val server = server(Disk(), web)
        val project = "$web/project.md"
        val unlisted = "null: the folders cannot be listed here, so only the files that are open or that others name are found"
        assertEquals(DocumentFailureKind.DOCUMENT_UNREADABLE, assertFailsWith<DocumentRequestException> { server.ask(uri = project) }.kind)
        server.open(project, "# Shop")
        assertEquals(listOf(unlisted), server.ask(uri = project).problems)

        server.open("$web/flows/buy.zfl", zfl("\"../orders.zdl\""))
        server.open("$web/orders.zdl", zdl("Order"))
        server.open("$web/use-cases/buy.md", useCase("../flows/buy.zfl#BuyFlow"))
        val answer = server.ask(uri = project)
        assertEquals(listOf("use-cases/buy.md", "flows/buy.zfl", "orders.zdl"), answer.paths())
        assertEquals("$web/orders.zdl", answer.uriOf("orders.zdl"))
        assertEquals(listOf(unlisted), answer.problems)

        val candidates = """["$web/flows/buy.zfl","$web/use-cases/buy.md","$web/use-cases/closed.md","$web/node_modules/flows/a.zfl","$web/README.md"]"""
        val found = server.ask(""","candidates":$candidates""", project)
        assertEquals(answer.paths(), found.paths())
        assertEquals(listOf("use-cases/closed.md: the file cannot be read"), found.problems)
    }

    @Test
    fun theCandidatesGoInsteadOfListingTheFolders() = runTest {
        val disk = shop()
        assertEquals(listOf("business-flows/buy.zfl", order), server(disk).ask(""","candidates":["$WS/business-flows/buy.zfl"]""").paths())
        assertEquals(emptyList(), server(disk).ask(""","candidates":[]""").problems)
    }

    // ---- the request -------------------------------------------------------------------------

    /** spec:flows/dossier#dos-r37. */
    @Test
    fun theAnnexHasWhatTheExportAsksFor() = runTest {
        val server = server(shop())
        assertFalse("## Design" in server.ask().content)
        fun titles(answer: JsonObject) = Regex("^### (.+)$", RegexOption.MULTILINE).findAll(answer.content.substringAfter("\n## Design\n")).map { it.groupValues[1] }.toList()
        assertEquals(listOf("Aggregates"), titles(server.ask(""","design":{}""")))
        assertEquals(listOf("Commands", "Events"), titles(server.ask(""","design":{"aggregates":false,"commands":true,"events":true,"apis":true}""")))
    }

    private fun file(path: String, text: String) = buildJsonObject { put("path", path); put("text", text) }

    /** The answer compared with [files], and what its document says of the changes. */
    private suspend fun ZenwaveLanguageServer.since(vararg files: JsonObject, missing: String = "[]"): Pair<JsonObject, String> {
        val answer = ask(""","since":{"label":"v1","files":${JsonArray(files.toList())},"missing":$missing}""")
        return answer to answer.content.substringAfter("## Changes since `v1`").substringBefore("\n## ").trim()
    }

    @Test
    fun aDossierSaysWhatChangedSinceAnotherVersion() = runTest {
        val disk = shop()
        disk.texts["$WS/docs/adr/0001.md"] = "# One"
        val useCase = file("use-cases/buy.md", disk.texts.getValue("$WS/use-cases/buy.md"))
        val flow = file("business-flows/buy.zfl", disk.texts.getValue("$WS/business-flows/buy.zfl"))
        val adr = file("docs/adr/0001.md", "# Another one")
        fun model(text: String, path: String = order) = file(path, text)
        val server = server(disk)

        val (_, nothing) = server.since(useCase, flow, adr, model(zdl("Order")))
        assertEquals("No changes in the use cases, the flows and the models.", nothing)
        assertEquals(nothing, server.since(useCase, flow, model("\uFEFF" + zdl("Order").replace("\n", "\r\n"), """./docs\..\../orders/./orders.zdl""")).second, "however it is written")

        val before = zdl("Order").replace("event OrderCreated { code String }", "event OrderCreated { }") + "\nevent OrderLost { code String }"
        val (changed, changes) = server.since(useCase, flow, model(before))
        assertContains(changed.content, Regex("\"Event OrderCreated\"\\) \\(\\*\\*Changed\\*\\*\\)"))
        assertContains(changes, "OrderLost")
        assertContains(server.since(flow, model(before)).first.content, "### Buy\n\n**New**\n")
        // The comparison is of what the editor has, and the server keeps nothing of it.
        server.open("file:///ws/orders/orders.zdl", before)
        assertEquals("No changes in the use cases, the flows and the models.", server.since(useCase, flow, model(before)).second)
        assertFalse("Changes since" in server.ask().content)
        server.close("file:///ws/orders/orders.zdl")

        val (unknown, missing) = server.since(useCase, flow, missing = """["../orders/../orders/orders.zdl"]""")
        assertFalse("**Changed**" in unknown.content)
        assertContains(missing, "Not compared, there is no `v1` for: `$order`")
        assertEquals(1, unknown.problems.count { "there is no v1" in it }, unknown.problems.toString())
    }

    @Test
    fun theOtherVersionHasTheLimitOfTheSources() = runTest {
        val disk = shop().also { it.texts["$WS/business-flows/buy.zfl"] = "../../orders/orders.zdl" }
        fun old(path: String) = DocsSource(SourceKind.ZDL, path, "")
        val since = DossierSince("v1", listOf(old("old/a.zdl"), old("old/b.zdl"), old("old/c.zdl"), old("old/d.zdl"), old(order)), listOf("./gone.zdl"))
        val found = find(disk, 4, since)
        assertEquals(listOf(order, "old/a.zdl", "old/b.zdl", "old/c.zdl"), found.since!!.sources.map { it.path })
        assertEquals(listOf("gone.zdl", "old/d.zdl"), found.since.missing)
        assertEquals(listOf("only 4 files of v1 were compared and 1 (old/d.zdl) was left out"), found.problems.map { it.message })
        assertEquals(emptyList(), find(disk, 5, since).problems)
    }

    @Test
    fun theOtherVersionHasThePathsOfTheSourcesWhateverTheirCase() = runTest {
        val disk = shop().apply { ignoresCase = true }
        val then = zfl("\"../../Orders/orders.ZDL\"")
        val (_, changes) = server(disk).since(
            file("Use-Cases/buy.md", disk.texts.getValue("$WS/use-cases/buy.md").replace("buy.zfl", "BUY.zfl")), file("business-flows/BUY.zfl", then), file("../ORDERS/orders.zdl", zdl("Order")),
        )
        assertEquals("No changes in the use cases, the flows and the models.", changes)
    }

    @Test
    fun theTitleTheDateAndTheVersionsAreInTheDocument() = runTest {
        val versions = """[{"repository":"architecture","commit":"a38d14e","uncommitted":true,"later":1}]"""
        val content = server(shop()).ask(""","title":"The shop","date":"2026-12-24","versions":$versions""").content
        for (text in listOf("The shop", "2026-12-24", "a38d14e", "Draft")) assertContains(content, text)
    }

    @Test
    fun malformedParamsAreRefusedWithAReason() = runTest {
        val server = server(shop())
        val cases = mapOf(
            ""","design":true""" to "design cannot be read",
            ""","design":{"apis":"some"}""" to "design cannot be read",
            ""","project":7""" to "project must be a string",
            ""","candidates":${"[".repeat(3000)}${"]".repeat(3000)}""" to "the params have more than 200 levels",
            ""","title":7""" to "title must be a string",
            ""","versions":[{}]""" to "versions cannot be read",
            ""","since":"v1"""" to "since must be an object",
            ""","since":{"files":[]}""" to "since.label is required",
            ""","since":{"label":"v1"}""" to "since.files must be an array",
            ""","since":{"label":"v1","files":[7]}""" to "since.files[0] must be an object",
            ""","since":{"label":"v1","files":[{"text":""}]}""" to "since.files[0].path is required",
            ""","since":{"label":"v1","files":[{"path":"a.zdl"}]}""" to "since.files[0].text is required",
            ""","since":{"label":"v1","files":[{"path":"a.yml","text":""}]}""" to "since.files[0].path must be the path of a .zfl, .zdl or .md file",
            ""","since":{"label":"v1","files":[],"missing":[7]}""" to "since.missing must be an array of strings",
            ""","candidates":[7]""" to "candidates must be an array of strings",
        )
        for ((params, reason) in cases) assertContains(assertFailsWith<InvalidRequestParamsException>(params) { server.ask(params) }.message!!, reason)
        for (params in listOf("null", "[]", "{}", """{"textDocument":{"uri":7}}""")) assertFailsWith<InvalidRequestParamsException>(params) { server.dossier(params) }
        server.ask(""","project":null,"design":null,"title":null,"date":null,"versions":null,"candidates":null,"since":null""")
    }

    @Test
    fun aByteOrderMarkIsNotPartOfAFile() = runTest {
        val disk = shop()
        disk.texts.keys.toList().forEach { disk.texts[it] = "\uFEFF" + disk.texts[it] }
        val answer = server(disk).ask()
        assertEquals(listOf("use-cases/buy.md", "business-flows/buy.zfl", order), answer.paths())
        assertEquals(emptyList(), answer.problems)
        assertFalse('\uFEFF' in answer.content)
    }

    @Test
    fun aDocumentThatCannotBeReadIsAnError() = runTest {
        val disk = shop()
        val server = server(disk)
        suspend fun failure(uri: String) = assertFailsWith<DocumentRequestException> { server.ask(uri = uri) }.kind
        assertEquals(DocumentFailureKind.DOCUMENT_NOT_FOUND, failure("$WS/docs/iterations/02/iteration.md"))
        assertEquals(DocumentFailureKind.UNSUPPORTED_DOCUMENT, failure("$WS/package.json"))
        disk.unreadable += PROJECT
        assertEquals(DocumentFailureKind.DOCUMENT_UNREADABLE, failure(PROJECT))
    }
}
