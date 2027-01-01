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
import kotlinx.serialization.json.boolean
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WS = "file:///ws/architecture"
private const val DOSSIER = "$WS/shop.dossier.json"

/** `zenwave/dossier`, spec:flows/dossier#dos-r4 #dos-r23 #dos-r24. */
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

    private suspend fun ZenwaveLanguageServer.ask(more: String = "", uri: String = DOSSIER): JsonObject =
        Json.parseToJsonElement(dossier("""{"textDocument":{"uri":"$uri"}$more}""")).jsonObject

    private fun JsonObject.paths(kind: String? = null) =
        getValue("sources").jsonArray.map { it.jsonObject }.filter { kind == null || it.text("kind") == kind }.map { it.text("path") }

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    private val JsonObject.problems: List<String>
        get() = getValue("outline").jsonObject.getValue("problems").jsonArray.map { p -> p.jsonObject.let { "${it["source"]?.jsonPrimitive?.content}: ${it.text("message")}" } }

    private fun JsonObject.node(id: String): JsonObject? {
        fun find(nodes: JsonArray): JsonObject? = nodes.map { it.jsonObject }.firstNotNullOfOrNull { if (it.text("id") == id) it else find(it.getValue("children").jsonArray) }
        return find(getValue("outline").jsonObject.getValue("parts").jsonArray)
    }

    private val JsonObject.usedBy get() = getValue("usedBy").jsonArray.map { it.jsonPrimitive.content }

    private fun JsonObject.isChecked(id: String) = node(id)!!.getValue("checked").jsonPrimitive.boolean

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
        "$WS/business-flows/buy.zfl" to zfl("\"../../orders/orders.zdl\""),
        "$WS/use-cases/buy.md" to useCase("../business-flows/buy.zfl#BuyFlow"),
        "file:///ws/orders/orders.zdl" to zdl("Order"),
    )

    private val order = "../orders/orders.zdl"

    private val eventModel = "# Customer\n\n## Buy\n\n```mermaid\neventmodeling\n\ntf 01 ui Customer.Cart\ntf 02 cmd Order.createOrder\ntf 03 evt Order.OrderCreated\n```\n"

    /** The files with a limit of [maxFiles]. The text of a flow is the path of its model. */
    private suspend fun find(disk: Disk, maxFiles: Int, added: List<String> = emptyList(), since: DossierSince? = null): DossierFiles {
        val host = object : DossierHost {
            override val directories = disk
            override fun openDocuments() = emptyList<String>()
            override suspend fun read(uri: String) = ClosedRead.Text(disk.read(uri))
            override fun zdlAlternatives(uri: String, text: String) = listOf(listOf(resolveZdlUri(uri, text)))
        }
        return DossierFinder(DOSSIER, WS, host, FileSpellings(disk), maxFiles).find(added, null, since)
    }

    // ---- finding the files -------------------------------------------------------------------

    /** spec:flows/dossier#dos-r26. */
    @Test
    fun theEventModelsOfTheUseCasesBringTheZdlsTheyName() = runTest {
        val disk = Disk(
            "$WS/flows/other.zfl" to zfl("\"other.zdl\"", "OtherFlow", "Other"), "$WS/flows/other.zdl" to zdl("Other"),
            "$WS/use-cases/buy.md" to useCase("../eventmodeling/customer.md#buy", "../notes.md"),
            "$WS/eventmodeling/customer.md" to eventModel, "$WS/eventmodeling/unlinked.md" to eventModel, "$WS/notes.md" to "# Notes",
            "$WS/models/orders.zdl" to zdl("Order"), "$WS/models/unused.zdl" to zdl("Unused"),
        )
        val answer = server(disk).ask()

        assertEquals(listOf("eventmodeling/customer.md"), answer.paths("EVENT_MODEL"))
        assertEquals(listOf("flows/other.zdl", "models/orders.zdl"), answer.paths("ZDL"))
        assertEquals(listOf("use-cases/buy.md"), answer.paths("USE_CASE"))
        assertTrue(answer.isChecked("models/orders.zdl#commands.OrderService.createOrder"))
        val content = answer.getValue("document").jsonObject.text("content")
        assertContains(content, "tf 02 cmd Order.createOrder")
        assertContains(content, "(eventmodeling/customer.md#buy)")
        assertEquals(emptyList(), answer.problems.filter { "notes" !in it && "no use case reaches" !in it })
    }

    /** spec:flows/dossier#dos-r30. */
    @Test
    fun aDossierFromAnIterationHasItsUseCasesAndItsContract() = runTest {
        val disk = shop().also {
            it.texts["$WS/use-cases/other.md"] = useCase("../../orders/orders.zdl", title = "Other")
            it.texts["file:///ws/more/return.md"] = useCase("../orders/orders.zdl#OrderService.createOrder", title = "Return")
            it.texts["$WS/scope.md"] = "# Scope"
            it.texts["$WS/docs/iterations/01-first/iteration.md"] = "# 01-first\n\n- **Goal:** sell\n\n## Use cases\n\n- [Return](../../../../more/return.md)\n- [Buy](../../../use-cases/buy.md)\n- [Gone](gone.md)\n\n## Left out\n\n- Gifts: [scope](../../../scope.md)\n"
            it.texts["$WS/docs/iterations/01-first/verification-contract.md"] = "# 01-first\n\napproved:\n\n## G1 Paid once\n\n**Guarantee.** Never twice.\n"
        }
        val answer = server(disk).ask(""","selection":{"from":"docs/iterations/01-first/iteration.md"}""")

        assertEquals(listOf("docs/iterations/01-first/iteration.md"), answer.paths("ITERATION"))
        assertEquals(listOf("docs/iterations/01-first/verification-contract.md"), answer.paths("VERIFICATION_CONTRACT"))
        assertEquals(listOf("../more/return.md", "use-cases/buy.md"), answer.paths("USE_CASE"))
        assertEquals("docs/iterations/01-first/iteration.md", answer.getValue("selection").jsonObject.text("from"))
        assertContains(answer.getValue("document").jsonObject.text("content"), "### G1 Paid once")
        assertEquals(listOf("docs/iterations/01-first/iteration.md: the use case docs/iterations/01-first/gone.md is not among the files"), answer.problems)
        // Without that file all the use cases by convention are there, and it is said.
        val gone = server(disk).ask(""","selection":{"from":"docs/iterations/02/iteration.md"}""")
        assertEquals(listOf("use-cases/buy.md", "use-cases/other.md"), gone.paths("USE_CASE"))
        assertContains(gone.problems, "docs/iterations/02/iteration.md: the file does not exist")
    }

    /** spec:flows/dossier#dos-r30, spec:flows/project-spec#ps-r3 and #ps-r5. */
    @Test
    fun aDossierFromAProjectHasTheFilesOfItsSpecBlock() = runTest {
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
        val made = ""","selection":{"from":"docs/project.md"}"""
        val answer = server(disk).ask(made)

        assertEquals(listOf("docs/project.md"), answer.paths("PROJECT"))
        assertEquals(listOf("docs/cases/01-buy.md", "docs/cases/02-back.md"), answer.paths("USE_CASE"))
        assertEquals(listOf("docs/em/customer.md"), answer.paths("EVENT_MODEL"))
        assertEquals(listOf("../other/flows/buy.zfl"), answer.paths("ZFL"))
        assertEquals(listOf("../api/models/orders.zdl"), answer.paths("ZDL"))
        assertEquals(listOf("docs/adr/1.md"), answer.paths("ADR"))
        assertEquals(
            listOf(
                "docs/project.md: line 8: Unknown key models: an entry of spec has from, useCases, eventModels, zdl, zfl, openapi, asyncapi, iterations, glossary, adrs",
                "docs/project.md: line 4: docs/cases/README.md is not an event model of a known format",
                "docs/project.md: line 6: there is no models/gone.zdl in ../api, ../other",
            ),
            answer.problems,
        )
        // Without the folder next door the file comes from the address.
        val away = Disk("$WS/docs/project.md" to project("  - from: [../gone, \"https://example.com/api\"]", "    zdl: orders.zdl"))
        val remote = server(away, http = { if (it == "https://example.com/api/orders.zdl") zdl("Order") else error("fetched $it") })
        remote.applyResourceSettings(ZenwaveResourceSettings(allowedDomains = listOf("example.com")))
        remote.ask(made).let {
            assertEquals(listOf("https://example.com/api/orders.zdl"), it.paths("ZDL"))
            assertEquals(emptyList(), it.problems)
        }
        // On the web the client finds the files, and the server cannot list them.
        val web = server(disk.also { it.unreadable += listOf("/ws/architecture/docs/cases", "/ws/architecture/docs/em") }).ask(made + ""","candidates":["$WS/docs/cases/01-buy.md","$WS/docs/em/customer.md"]""")
        assertEquals(listOf("docs/cases/01-buy.md"), web.paths("USE_CASE"))
        assertEquals(listOf("docs/em/customer.md"), web.paths("EVENT_MODEL"))
        // Without the block the files are the ones by convention.
        disk.texts["$WS/docs/project.md"] = "# Shop\n"
        assertEquals(listOf("use-cases/old.md"), server(disk).ask(made).paths("USE_CASE"))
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
    fun anEventModelAddedByHandOrOfAnotherVersionIsOne() = runTest {
        val disk = shop().also { it.texts["$WS/em/customer.md"] = eventModel }
        val added = server(disk).ask(""","selection":{"preset":"architects","files":["em/customer.md"]}""")
        assertEquals(listOf("em/customer.md"), added.paths("EVENT_MODEL"))
        val since = find(disk, 100, since = DossierSince("v1", listOf(DocsSource(SourceKind.USE_CASE, "em/customer.md", eventModel), DocsSource(SourceKind.USE_CASE, "use-cases/buy.md", eventModel)))).since!!
        assertEquals(listOf(SourceKind.EVENT_MODEL, SourceKind.USE_CASE), since.sources.sortedBy { it.path }.map { it.kind })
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
                "USE_CASE use-cases/buy.md", "USE_CASE use-cases/sell.md",
                "ZFL business-flows/buy.zfl", "ZFL more/flows/pay.zfl",
                "ZDL $order", "ZDL more/flows/pay.zdl", "ZDL ../catalog/products.zdl",
                "ADR docs/adr/0001-one.md", "GLOSSARY GLOSSARY.md",
            ),
            answer.getValue("sources").jsonArray.map { it.jsonObject }.map { "${it.text("kind")} ${it.text("path")}" },
        )
        assertEquals("file:///ws/orders/orders.zdl", answer.getValue("sources").jsonArray[4].jsonObject.text("uri"))
        assertEquals(emptyList(), answer.problems)
        assertTrue(answer.isChecked("use-cases/buy.md"))
        assertEquals(listOf("use-cases/buy.md"), answer.node("business-flows/buy.zfl#BuyFlow")!!.usedBy)
        assertContains(answer.getValue("document").jsonObject.text("content"), "createOrder")
    }

    @Test
    fun thePathsAreRelativeToTheFolderOfTheDossierFile() = runTest {
        val answer = server(shop()).ask(uri = "$WS/docs/dossiers/a.dossier.json")
        assertEquals(listOf("../../use-cases/buy.md", "../../business-flows/buy.zfl", "../../../orders/orders.zdl"), answer.paths())
        assertEquals(emptyList(), answer.problems)
    }

    /** spec:flows/dossier#dos-r32, and not from the folder of the dossier file. */
    @Test
    fun theSourcesAreSaidFromTheRootOfTheRepository() = runTest {
        suspend fun sources(disk: Disk, uri: String = "$WS/docs/a.dossier.json") = Regex("""\[`([^`]+?)(?::\d+)?`\]\(""").findAll(server(disk).ask(uri = uri).getValue("document").jsonObject.text("content")).map { it.groupValues[1] }.toSet()
        // without git it is the folder of the workspace
        assertEquals(setOf("use-cases/buy.md", "business-flows/buy.zfl"), sources(shop()))
        val mono = shop().also { it.texts["file:///ws/.git/HEAD"] = "" }
        assertEquals(setOf("architecture/use-cases/buy.md", "architecture/business-flows/buy.zfl"), sources(mono))
    }

    @Test
    fun aLinkBackIntoTheFolderOfTheDossierFileIsFollowed() = runTest {
        val disk = shop()
        val near = server(disk).ask(uri = "$WS/business-flows/a.dossier.json")
        assertEquals(listOf("../use-cases/buy.md", "buy.zfl", "../../orders/orders.zdl"), near.paths())
        assertEquals(emptyList(), near.problems)
        assertEquals(listOf("../use-cases/buy.md"), near.node("buy.zfl#BuyFlow")!!.usedBy)

        disk.texts["file:///ws/orders/use-cases/pay.md"] = useCase("../orders.zdl#Order", title = "Pay")
        val across = server(disk).ask(""","selection":{"files":["../architecture/business-flows/buy.zfl","use-cases/pay.md"]}""", "file:///ws/orders/a.dossier.json")
        assertEquals(listOf("use-cases/pay.md", "../architecture/business-flows/buy.zfl", "orders.zdl"), across.paths())
        assertEquals(emptyList(), across.problems)
    }

    @Test
    fun windowsAndPercentEncodedAddressesGiveTheSamePathsAsOnLinux() = runTest {
        fun disk(root: String) = Disk(
            "$root/arquitectura espa\u00f1ola/flujos de negocio/comprar ya.zfl" to zfl("\"../../\u00f3rdenes api/\u00f3rdenes.zdl\""),
            "$root/arquitectura espa\u00f1ola/use-cases/comprar.md" to useCase(
                "../flujos%20de%20negocio/comprar%20ya.zfl#BuyFlow", "../../%C3%B3rdenes%20api/%C3%B3rdenes.zdl#Order", "../../\u00f3rdenes%20api/\u00f3rdenes.zdl#Order",
            ),
            "$root/\u00f3rdenes api/\u00f3rdenes.zdl" to zdl("Order"),
        )
        val folder = "arquitectura%20espa%C3%B1ola"
        val linux = server(disk("file:///ws"), "file:///ws/$folder").ask(uri = "file:///ws/$folder/a.dossier.json")
        assertEquals(listOf("use-cases/comprar.md", "flujos de negocio/comprar ya.zfl", "../\u00f3rdenes api/\u00f3rdenes.zdl"), linux.paths())
        assertEquals(emptyList(), linux.problems)
        assertEquals("file:///ws/%C3%B3rdenes%20api/%C3%B3rdenes.zdl", linux.getValue("sources").jsonArray[2].jsonObject.text("uri"))

        for ((sent, opened) in listOf("file:///c%3A/ws" to "file:///c%3A/ws", "file:///C:/ws" to "file:///c%3A/ws")) {
            val windows = server(disk("file:///c:/ws"), "$opened/$folder").ask(uri = "$sent/$folder/a.dossier.json")
            assertEquals(linux.paths(), windows.paths())
            assertEquals(linux["outline"], windows["outline"])
            assertEquals(linux["document"], windows["document"])
            assertEquals("file:///c:/ws/%C3%B3rdenes%20api/%C3%B3rdenes.zdl", windows.getValue("sources").jsonArray[2].jsonObject.text("uri"))
        }
    }

    @Test
    fun onlyTheWorkspaceFolderOfTheDossierFileIsListed() = runTest {
        val disk = shop()
        disk.texts["file:///ws/other/flows/other.zfl"] = zfl("\"other.zdl\"")
        assertEquals(listOf("business-flows/buy.zfl"), server(disk, "file:///ws/other", WS).ask().paths("ZFL"))
        assertEquals(listOf("business-flows/buy.zfl"), server(disk, "file:///ws", WS).ask().paths("ZFL"), "the innermost one")
        assertEquals(listOf("../other/flows/other.zfl", "business-flows/buy.zfl"), server(disk, "file:///ws").ask().paths("ZFL"))
            }

    @Test
    fun outsideTheWorkspaceOnlyTheFolderOfTheDossierFileIsLookedAt() = runTest {
        val disk = shop()
        disk.texts += mapOf(
            "$WS/business-flows/more/far.zfl" to zfl("\"far.zdl\"", "FarFlow"),
            "$WS/business-flows/docs/adr/0001.md" to "# One",
            "$WS/use-cases/drafts/use-cases/idea.md" to useCase("x.zdl"),
        )
        val server = server(disk, "file:///elsewhere")
        server.open("$WS/business-flows/more/open.zfl", zfl("\"far.zdl\"", "OpenFlow"))
        server.open("$WS/business-flows/new.zfl", zfl("\"../../orders/orders.zdl\"", "NewFlow"))
        val near = server.ask(uri = "$WS/business-flows/a.dossier.json")
        assertEquals(listOf("../use-cases/buy.md", "buy.zfl", "new.zfl", "../../orders/orders.zdl"), near.paths())
        assertEquals(emptyList(), near.problems)
        val nothing = server.ask()
        assertEquals(emptyList(), nothing.paths())
        assertEquals(listOf("null: the dossier file is outside every workspace folder, so only its own folder was looked at"), nothing.problems.map { it.substringBeforeLast(": open") })
        assertEquals(emptyList(), server(shop().also { it.texts.clear(); it.texts["$WS/readme.txt"] = "" }).ask().problems, "inside a workspace folder")
        assertEquals(listOf("business-flows/buy.zfl", order), server.ask(""","selection":{"files":["business-flows/buy.zfl"]}""").paths())
    }

    @Test
    fun aSearchHasALimitOfFoldersAndOfFilesAndSaysIt() = runTest {
        val folders = shop()
        folders.empty = DossierFinder.MAX_FOLDERS
        folders.texts["$WS/a/flows/deep.zfl"] = zfl("\"deep.zdl\"")
        val first = server(folders).ask()
        assertEquals(listOf("only the first 2000 folders of the workspace folder were looked at"), first.problems.map { it.substringAfter(": ").substringBefore(':') })
        assertEquals(listOf("business-flows/buy.zfl"), first.paths("ZFL"), "the nearest first")
        assertEquals(listOf("business-flows/buy.zfl", "a/flows/deep.zfl"), server(folders).ask(""","selection":{"files":["a/flows/deep.zfl"]}""").paths("ZFL"))

        val files = shop()
        repeat(DossierFinder.MAX_FILES + 5) { files.texts["$WS/docs/adr/$it.md"] = "# $it" }
        files.texts["file:///ws/orders/docs/adr/9.md"] = "# By hand"
        val answer = server(files).ask(""","document":false,"selection":{"files":["../orders/docs/adr/9.md"]}""")
        assertEquals(DossierFinder.MAX_FILES, answer.paths().size)
        assertEquals(listOf("use-cases/buy.md", "business-flows/buy.zfl", order), answer.paths().take(3))
        assertEquals("../orders/docs/adr/9.md", answer.paths().last())
        assertEquals(1, answer.problems.size, answer.problems.toString())
        assertContains(answer.problems.single(), Regex("only 500 files were read and 9 \\(docs/adr/\\d+.md, docs/adr/\\d+.md, docs/adr/\\d+.md, …\\) were left out: "))
        assertEquals(DossierFinder.MAX_FILES - 3, files.reads.count { "/adr/" in it })
    }

    @Test
    fun withTooManyFilesWhatIsAddedByHandAndEachFlowWithItsModelsGoFirst() = runTest {
        val disk = shop()
        for (i in 1..5) disk.texts += mapOf("$WS/a/f$i.zfl" to "f$i.zdl", "$WS/a/f$i.zdl" to "")
        disk.texts["$WS/business-flows/buy.zfl"] = "../../orders/orders.zdl"
        disk.texts["file:///ws/lending/loans.zdl"] = ""
        val found = find(disk, 8, listOf("../lending/loans.zdl"))
        assertEquals(
            listOf("use-cases/buy.md", "a/f1.zfl", "a/f2.zfl", "business-flows/buy.zfl", "a/f1.zdl", "a/f2.zdl", order, "../lending/loans.zdl"),
            found.files.map { it.source.path },
        )
        assertEquals(
            listOf("only 8 files were read and 3 (a/f3.zfl, a/f4.zfl, a/f5.zfl) were left out: put the dossier file in a smaller workspace folder"),
            found.problems.map { it.message },
        )
        assertEquals(emptyList(), find(disk, 14, listOf("../lending/loans.zdl")).problems)
    }

    @Test
    fun aFileHasOneIdWhateverTheCaseOfItsLinksWhereTheFileSystemIgnoresIt() = runTest {
        fun disk() = shop().also {
            it.texts["$WS/business-flows/more (1).zfl"] = zfl("\"../../Orders/ORDERS.zdl\"", "MoreFlow")
            it.texts["$WS/use-cases/buy.md"] = useCase("../Business-Flows/BUY.zfl#BuyFlow", "../business-flows/More%20%281%29.zfl#MoreFlow", "../../ORDERS/orders.zdl#Order")
        }
        val windows = disk().apply { ignoresCase = true }
        val server = server(windows)
        for (step in listOf("closed", "open with another case")) {
            val answer = server.ask(""","selection":{"files":["../orders/Orders.zdl","Business-flows/buy.zfl"]}""")
            assertEquals(listOf("use-cases/buy.md", "business-flows/buy.zfl", "business-flows/more (1).zfl", order), answer.paths(), step)
            assertEquals(emptyList(), answer.problems, step)
            assertEquals(listOf("use-cases/buy.md"), answer.node("business-flows/more (1).zfl#MoreFlow")!!.usedBy)
            assertEquals("file:///ws/orders/orders.zdl", answer.getValue("sources").jsonArray[3].jsonObject.text("uri"))
            assertEquals(step != "closed", answer.node("$order#events.OrderLost") != null)
            server.open("file:///ws/Orders/ORDERS.zdl", zdl("Order") + "\nevent OrderLost { code String }")
        }

        // Only a reference of a `@zdl`, whatever is before it.
        val path = "../../Orders/ORDERS.zdl"
        val odd = disk().apply { ignoresCase = true }
        odd.texts["$WS/business-flows/more (1).zfl"] = "// the shop's flow\n" + zfl("'../../none (1).zdl', \"$path\"", "MoreFlow")
            .replace("flow MoreFlow", "/** It's in \"$path\" and '$path' */\nflow MoreFlow")
        val described = server(odd).ask()
        assertEquals(emptyList(), described.problems)
        assertEquals(listOf(order), described.paths("ZDL"))
        assertContains(described.getValue("document").jsonObject.text("content"), "It's in \"$path\" and '$path'")

        val linux = server(disk()).ask()
        assertEquals(listOf("use-cases/buy.md", "business-flows/buy.zfl", "business-flows/more (1).zfl", order), linux.paths())
        assertEquals(1, linux.problems.count { it.startsWith("business-flows/more (1).zfl: ") && "ORDERS.zdl" in it }, linux.problems.toString())
        assertEquals(3, linux.problems.count { it.startsWith("use-cases/buy.md: ") }, linux.problems.toString())
    }

    @Test
    fun aDossierUriWithAnotherCaseIsInItsWorkspaceFolder() = runTest {
        val disk = shop().apply { ignoresCase = true }
        val answer = server(disk, "file:///WS/architecture").ask(uri = "file:///ws/Architecture/a.dossier.json")
        assertEquals(listOf("use-cases/buy.md", "business-flows/buy.zfl", order), answer.paths())
        assertEquals("$WS/use-cases/buy.md", answer.getValue("sources").jsonArray[0].jsonObject.text("uri"))
        assertEquals(emptyList(), answer.problems)
        disk.ignoresCase = false
        assertEquals(emptyList(), server(disk).ask(""","selection":{}""", "file:///ws/Architecture/a.dossier.json").paths())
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
        assertEquals(listOf("use-cases/buy.md"), answer.node("../orders/old.zdl")!!.usedBy)
        assertEquals(emptyList(), answer.node(order)!!.usedBy)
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
        assertEquals(listOf("use-cases/buy.md"), answer.node("https://example.com/orders.zdl")!!.usedBy)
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
    fun theFilesAddedByHandAreReadOnce() = runTest {
        val disk = shop()
        disk.texts += mapOf(
            "$WS/docs/lend a book.md" to useCase("../../lending/loans.zdl#Loan", title = "Lend"),
            "file:///ws/lending/loans.zdl" to zdl("Loan"),
            "file:///ws/lending/docs/adr/0002.md" to "# Two",
        )
        val files = """["docs/lend a book.md","use-cases/buy.md","../lending/loans.zdl","../lending/docs/adr/0002.md","gone.zdl","api.yml","https://example.com/a.zdl"]"""
        val answer = server(disk).ask(""","selection":{"files":$files}""")
        assertEquals(listOf("use-cases/buy.md", "docs/lend a book.md"), answer.paths("USE_CASE"))
        assertEquals(listOf(order, "../lending/loans.zdl"), answer.paths("ZDL"))
        assertEquals(listOf("../lending/docs/adr/0002.md"), answer.paths("ADR"))
        val unread = "a dossier only reads .zfl, .zdl and .md files, by their relative path"
        assertEquals(listOf("api.yml: $unread", "https://example.com/a.zdl: $unread", "gone.zdl: the file does not exist"), answer.problems)
        assertEquals(Json.parseToJsonElement(files), answer.getValue("selection").jsonObject["files"])
    }

    @Test
    fun noOtherKindOfFileIsEverRead() = runTest {
        val disk = shop()
        val secrets = listOf("file:///ws/secret.pem", "file:///ws/.env", "file:///ws/api.yml")
        secrets.forEach { disk.texts[it] = "secret" }
        disk.texts["$WS/business-flows/buy.zfl"] = zfl("\"../../secret.pem#.zdl\", \"../../.env\"")
        disk.texts["$WS/use-cases/buy.md"] = useCase("../../secret.pem", "../../secret.pem?.zdl", "../../api.yml#x.zdl", "file:///ws/secret.pem")
        val server = server(disk)
        server.ask(""","selection":{"files":["../secret.pem","../.env","../secret.pem#.zdl","../secret.pem%23.zdl"]}""")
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
        server.open("file:///ws/orders/orders.zdl", zdl("Order") + "\nevent OrderLost { code String }")
        server.open("$WS/use-cases/return.md", useCase("../business-flows/buy.zfl#BuyFlow", title = "Return it"))
        server.open("$WS/business-flows/new.zfl", zfl("\"new.zdl\"", "NewFlow"))
        server.open("$WS/build/flows/no.zfl", zfl("\"new.zdl\"", "NoFlow"))
        val answer = server.ask()
        assertTrue(answer.node("$order#events.OrderLost") != null)
        assertEquals(listOf("use-cases/buy.md", "use-cases/return.md"), answer.paths("USE_CASE"), "one that was never saved")
        assertEquals(listOf("business-flows/buy.zfl", "business-flows/new.zfl"), answer.paths("ZFL"))
        assertContains(answer.getValue("document").jsonObject.text("content"), "Return it")

        server.close("$WS/use-cases/return.md")
        assertEquals(listOf("use-cases/buy.md"), server.ask().paths("USE_CASE"))
    }

    @Test
    fun withoutASelectionTheTextOfTheFileIsUsedOpenOrSaved() = runTest {
        val disk = shop()
        val server = server(disk)
        fun preset(answer: JsonObject) = answer.getValue("selection").jsonObject.text("preset")
        assertEquals("stakeholders", preset(server.ask()), "the file does not exist yet")
        disk.texts[DOSSIER] = """{"preset":"architects","version":1}"""
        assertEquals("architects", preset(server.ask()))
        server.open(DOSSIER, """{"preset":"stakeholders"}""")
        assertEquals("stakeholders", preset(server.ask()))
        assertEquals("architects", preset(server.ask(""","selection":{"preset":"architects"}""")))
        server.change(DOSSIER, " \n", 2)
        assertEquals("stakeholders", preset(server.ask()), "an empty file")
    }

    @Test
    fun withoutFoldersToListTheOpenDocumentsAndTheCandidatesAreFound() = runTest {
        val web = "vscode-vfs://github/shop/architecture"
        val server = server(Disk(), web)
        val dossier = "$web/a.dossier.json"
        val unlisted = "null: the folders cannot be listed here, so only the files that are open, added by hand or named by others are found"
        assertEquals(DocumentFailureKind.DOCUMENT_UNREADABLE, assertFailsWith<DocumentRequestException> { server.ask(uri = dossier) }.kind, "it may exist: the default is not taken for it")
        assertEquals(listOf(unlisted), server.ask(""","selection":{}""", dossier).problems)

        server.open("$web/flows/buy.zfl", zfl("\"../orders.zdl\""))
        server.open("$web/orders.zdl", zdl("Order"))
        server.open("$web/use-cases/buy.md", useCase("../flows/buy.zfl#BuyFlow"))
        val answer = server.ask(""","selection":{}""", dossier)
        assertEquals(listOf("use-cases/buy.md", "flows/buy.zfl", "orders.zdl"), answer.paths())
        assertEquals("$web/orders.zdl", answer.getValue("sources").jsonArray[2].jsonObject.text("uri"))
        assertEquals(listOf(unlisted), answer.problems)

        val candidates = """["$web/flows/buy.zfl","$web/use-cases/buy.md","$web/use-cases/closed.md","$web/node_modules/flows/a.zfl","$web/README.md"]"""
        val found = server.ask(""","selection":{},"candidates":$candidates""", dossier)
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

    @Test
    fun eachActionGivesTheSelectionAfterIt() = runTest {
        val server = server(shop())
        val first = server.ask(""","document":false""")
        assertNull(first["document"])
        assertNull(first.getValue("selection").jsonObject["items"], "the one of the preset, as it was sent")

        val unchecked = server.ask(""","document":false,"action":{"check":{"id":"use-cases/buy.md","checked":false}}""")
        assertFalse(unchecked.isChecked("use-cases/buy.md"))
        assertFalse(unchecked.isChecked("business-flows/buy.zfl#BuyFlow"))
        // Nothing is kept: the next request starts from what the client sends.
        assertTrue(server.ask(""","document":false""").isChecked("use-cases/buy.md"))
        assertFalse(server.ask(""","document":false,"selection":${unchecked["selection"]}""").isChecked("use-cases/buy.md"))

        val full = server.ask(""","action":{"full":{"id":"$order","full":true}},"selection":${unchecked["selection"]}""")
        assertTrue(full.node(order)!!.getValue("full").jsonPrimitive.boolean)
        assertTrue(full.isChecked("$order#events.OrderCreated"))
        assertContains(full.getValue("document").jsonObject.text("content"), "OrderCreated")

        val architects = server.ask(""","document":false,"action":{"preset":"architects"}""")
        assertEquals("architects", architects.getValue("selection").jsonObject.text("preset"))
        assertEquals("useCases,flows,blueprints,adrs,glossary", architects.getValue("outline").jsonObject.getValue("parts").jsonArray.joinToString(",") { it.jsonObject.text("id") })
    }

    @Test
    fun anElementThatNoLongerExistsIsAWarning() = runTest {
        val items = """[{"id":"flows","checked":true,"items":[{"id":"business-flows/old.zfl#OldFlow","checked":true}]}]"""
        val answer = server(shop()).ask(""","selection":{"items":$items}""")
        assertTrue(answer.problems.any { "no longer exists" in it }, answer.problems.toString())
        assertTrue(answer.node("business-flows/buy.zfl#BuyFlow")!!.getValue("new").jsonPrimitive.boolean)
    }

    @Test
    fun theMarksOfTheSelectionGoBackAsTheyCame() = runTest {
        val server = server(shop())
        val checked = server.ask(""","document":false,"action":{"check":{"id":"business-flows/buy.zfl#BuyFlow","checked":false}}""").getValue("selection").jsonObject
        assertContains(checked.toString(), """"byHand":true""")
        val useCase = """"id":"use-cases/buy.md""""
        val items = checked.getValue("items").toString().replace(useCase, """"new":true,$useCase""")
        val answer = server.ask(""","document":false,"selection":{"items":$items,"ordered":true}""")
        assertTrue(answer.node("use-cases/buy.md")!!.getValue("new").jsonPrimitive.boolean)
        assertTrue(answer.node("business-flows/buy.zfl#BuyFlow")!!.getValue("byHand").jsonPrimitive.boolean)
        val selection = answer.getValue("selection").jsonObject
        assertTrue(selection.getValue("ordered").jsonPrimitive.boolean)
        assertEquals(Json.parseToJsonElement(items), selection["items"])
    }

    private fun file(path: String, text: String) = buildJsonObject { put("path", path); put("text", text) }

    /** The answer compared with [files], and what its document says of the changes. */
    private suspend fun ZenwaveLanguageServer.since(vararg files: JsonObject, missing: String = "[]"): Pair<JsonObject, String> {
        val answer = ask(""","selection":{"preset":"architects"},"since":{"label":"v1","files":${JsonArray(files.toList())},"missing":$missing}""")
        return answer to answer.getValue("document").jsonObject.text("content").substringAfter("## Changes since `v1`").substringBefore("\n## ").trim()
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

        val (same, nothing) = server.since(useCase, flow, adr, model(zdl("Order")))
        assertEquals("No changes in the use cases, the flows and the models.", nothing)
        assertNull(same.node("$order#events.OrderCreated")!!["change"])
        assertEquals(nothing, server.since(useCase, flow, model("\uFEFF" + zdl("Order").replace("\n", "\r\n"), """./docs\..\../orders/./orders.zdl""")).second, "however it is written")

        val before = zdl("Order").replace("event OrderCreated { code String }", "event OrderCreated { }") + "\nevent OrderLost { code String }"
        val (changed, changes) = server.since(useCase, flow, model(before))
        assertEquals("CHANGED", changed.node("$order#events.OrderCreated")!!.text("change"))
        assertContains(changes, "OrderLost")
        assertEquals("NEW", server.since(flow, model(before)).first.node("use-cases/buy.md")!!.text("change"))
        // The comparison is of what the editor has, and the server keeps nothing of it.
        server.open("file:///ws/orders/orders.zdl", before)
        assertEquals("No changes in the use cases, the flows and the models.", server.since(useCase, flow, model(before)).second)
        assertFalse("Changes since" in server.ask().getValue("document").jsonObject.text("content"))
        server.close("file:///ws/orders/orders.zdl")

        val (unknown, missing) = server.since(useCase, flow, missing = """["../orders/../orders/orders.zdl"]""")
        assertNull(unknown.node("$order#events.OrderCreated")!!["change"])
        assertContains(missing, "Not compared, there is no `v1` for: `$order`")
        assertEquals(1, unknown.problems.count { "there is no v1" in it }, unknown.problems.toString())
    }

    @Test
    fun theOtherVersionHasTheLimitOfTheSources() = runTest {
        val disk = shop().also { it.texts["$WS/business-flows/buy.zfl"] = "../../orders/orders.zdl" }
        fun old(path: String) = DocsSource(SourceKind.ZDL, path, "")
        val since = DossierSince("v1", listOf(old("old/a.zdl"), old("old/b.zdl"), old("old/c.zdl"), old(order)), listOf("./gone.zdl"))
        val found = find(disk, 3, since = since)
        assertEquals(listOf(order, "old/a.zdl", "old/b.zdl"), found.since!!.sources.map { it.path })
        assertEquals(listOf("gone.zdl", "old/c.zdl"), found.since.missing)
        assertEquals(listOf("only 3 files of v1 were compared and 1 (old/c.zdl) was left out"), found.problems.map { it.message })
        assertEquals(emptyList(), find(disk, 4, since = since).problems)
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
        val content = server(shop()).ask(""","title":"The shop","date":"2026-12-24","versions":$versions""").getValue("document").jsonObject.text("content")
        for (text in listOf("The shop", "2026-12-24", "a38d14e", "Draft")) assertContains(content, text)
    }

    @Test
    fun malformedParamsAreRefusedWithAReason() = runTest {
        val server = server(shop())
        val cases = mapOf(
            ""","selection":[]""" to "the selection cannot be read: a dossier file is a JSON object",
            ""","selection":{"version":2}""" to "version 2",
            ""","selection":{"preset":"managers"}""" to "the selection cannot be read",
            ""","action":{}""" to "action must have one of check, full and preset",
            ""","action":{"preset":"architects","full":{"id":"a","full":true}}""" to "action must have one of check, full and preset",
            ""","action":{"remove":{}}""" to "action must have one of check, full and preset",
            ""","action":{"check":{"checked":true}}""" to "action.check.id is required",
            ""","action":{"check":{"id":"a","checked":"true"}}""" to "action.check.checked must be a boolean",
            ""","action":{"full":{"id":"a"}}""" to "action.full.full is required",
            ""","action":{"preset":"managers"}""" to "action.preset cannot be read",
            ""","document":"no"""" to "document must be a boolean",
            ""","title":7""" to "title must be a string",
            ""","versions":[{}]""" to "versions cannot be read",
            ""","selection":${"{\"items\":[".repeat(3000)}${"]}".repeat(3000)}""" to "the params have more than 200 levels",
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
        server.ask(""","selection":null,"action":null,"title":null,"date":null,"versions":null,"document":null,"candidates":null,"since":null""")
    }

    @Test
    fun aDossierFileIsAbsentOnlyWhenItsFolderSaysSo() = runTest {
        val disk = shop()
        val server = server(disk)
        suspend fun failure(uri: String) = assertFailsWith<DocumentRequestException> { server.ask(uri = uri) }.message!!
        assertEquals(listOf("../use-cases/buy.md"), server.ask(uri = "$WS/nowhere/a.dossier.json").paths("USE_CASE"))
        disk.unreadable += "/ws/architecture/business-flows"
        assertEquals("$WS/business-flows/a.dossier.json cannot be read: it is not certain that it does not exist", failure("$WS/business-flows/a.dossier.json"))
        disk.unreadable.clear()
        // A loader that looks for another file, or a link that leads nowhere.
        disk.texts["$WS/A.dossier.json"] = "{}"
        assertContains(failure("$WS/a.dossier.json"), "it is not certain")
        assertEquals(listOf("use-cases/buy.md"), server.ask().paths("USE_CASE"))
    }

    @Test
    fun aByteOrderMarkIsNotPartOfAFile() = runTest {
        val disk = shop()
        disk.texts.keys.toList().forEach { disk.texts[it] = "\uFEFF" + disk.texts[it] }
        disk.texts[DOSSIER] = "\uFEFF" + """{"preset":"architects"}"""
        val answer = server(disk).ask()
        assertEquals("architects", answer.getValue("selection").jsonObject.text("preset"))
        assertEquals(emptyList(), answer.problems)
        disk.texts[DOSSIER] = "\uFEFF"
        assertEquals("stakeholders", server(disk).ask().getValue("selection").jsonObject.text("preset"))
    }

    @Test
    fun aDossierFileThatCannotBeReadIsAnErrorWithTheReason() = runTest {
        val disk = shop()
        val server = server(disk)
        suspend fun failure(uri: String = DOSSIER) = assertFailsWith<DocumentRequestException> { server.ask(uri = uri) }
        for ((text, reason) in listOf("{ not json" to "JSON", "[]" to "a dossier file is a JSON object", """{"version":2}""" to "version 2", "[".repeat(5000) to "more than 200 levels")) {
            disk.texts[DOSSIER] = text
            assertEquals(DocumentFailureKind.DOCUMENT_UNREADABLE, failure().kind)
            assertContains(failure().message!!, reason)
        }
        disk.unreadable += DOSSIER
        assertEquals(DocumentFailureKind.DOCUMENT_UNREADABLE, failure().kind)
        assertEquals(DocumentFailureKind.UNSUPPORTED_DOCUMENT, failure("$WS/package.json").kind)
    }
}
