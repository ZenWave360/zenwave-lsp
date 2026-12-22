package io.zenwave360.lsp.jvm

import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.DocumentSymbolRef
import io.zenwave360.lsp.core.contracts.HierarchyNode
import io.zenwave360.lsp.core.contracts.HoverResult
import io.zenwave360.lsp.core.contracts.LanguageCapabilities
import io.zenwave360.lsp.core.contracts.LanguageModule
import io.zenwave360.lsp.core.contracts.NavigationTarget
import io.zenwave360.lsp.core.contracts.ParseResult
import io.zenwave360.lsp.core.contracts.RelatedDocuments
import io.zenwave360.lsp.core.contracts.SourceLocation
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.FormattingOptions
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.MessageActionItem
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.ShowMessageRequestParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TextDocumentSyncKind
import org.eclipse.lsp4j.services.LanguageClient
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.xref.CrossReferenceContribution
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ZenwaveLspServerTest {

    @Test
    fun initializeExposesCoreCapabilities() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())

        val result = server.initialize(InitializeParams()).get()

        assertEquals(TextDocumentSyncKind.Incremental, result.capabilities.textDocumentSync.left)
        assertTrue(result.capabilities.hoverProvider.left)
        assertTrue(result.capabilities.definitionProvider.left)
        assertTrue(result.capabilities.documentSymbolProvider.left)
        assertTrue(result.capabilities.documentFormattingProvider.left)
        val moduleSelectors = result.capabilities.experimental.let { it as Map<*, *> }["moduleSelectors"] as List<*>
        assertTrue(moduleSelectors.any { selector -> selector.toString().contains("manifest") })
        val customRequests = result.capabilities.experimental.let { it as Map<*, *> }["customRequests"] as List<*>
        assertTrue("zenwave/conceptAt" in customRequests)
        assertTrue("zenwave/workspaceStatus" in customRequests)
        assertEquals(true, result.capabilities.experimental.let { it as Map<*, *> }["organizeModes"])
    }

    @Test
    fun initializeStoresZenwaveInitializationOptions() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        val params = InitializeParams().apply {
            initializationOptions = mapOf(
                "zenwave" to mapOf(
                    "projectManifestUri" to "git://github.com/acme/my-docs?ref=main#zenwave-architecture.yml"
                )
            )
        }

        server.initialize(params).get()

        assertEquals(
            "git://github.com/acme/my-docs?ref=main#zenwave-architecture.yml",
            server.initializationOptions?.projectManifestUri
        )
    }

    @Test
    fun didOpenPublishesDiagnosticsForProblematicZdl() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        val client = RecordingLanguageClient()
        server.connect(client)

        server.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(
                    "file:///workspace/problems.zdl",
                    "zdl",
                    1,
                    readTestResource("problems.zdl")
                )
            )
        )

        val diagnostics = client.publishedDiagnostics.single()
        assertEquals("file:///workspace/problems.zdl", diagnostics.uri)
        assertTrue(diagnostics.diagnostics.isNotEmpty())
        assertTrue(diagnostics.diagnostics.first().range.start.line >= 0)
    }

    @Test
    fun hoverReturnsMarkdownForKnownZdlSymbol() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        server.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(
                    "file:///workspace/complete.zdl",
                    "zdl",
                    1,
                    readTestResource("complete.zdl")
                )
            )
        )

        val hover = server.hover(
            HoverParams(
                TextDocumentIdentifier("file:///workspace/complete.zdl"),
                Position(86, 20)
            )
        ).get()

        assertNotNull(hover)
        assertEquals("markdown", hover.contents.right.kind)
        assertTrue(hover.contents.right.value.contains("customerId") || hover.contents.right.value.contains("String"))
    }

    @Test
    fun completionAndQuickFixForRules() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        val capabilities = server.initialize(InitializeParams()).get().capabilities
        assertNotNull(capabilities.completionProvider)
        assertNotNull(capabilities.codeActionProvider)
        val uri = "file:///workspace/rules.zdl"
        val text = listOf(
            "policies { audit \"Audited\" }",
            "entity Order { name String }",
            "aggregate OrderAggregate(Order) {",
            "}",
            "service OrderService for (OrderAggregate) {",
            "    @rules(au)",
            "    placeOrder(Order) Order",
            "}",
        ).joinToString("\n")
        server.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "zdl", 1, text)))

        val items = server.completion(
            org.eclipse.lsp4j.CompletionParams(TextDocumentIdentifier(uri), Position(5, 12))
        ).get().left
        assertEquals(listOf("audit"), items.map { it.label })
        assertEquals("audit", items.single().insertText)

        val range = org.eclipse.lsp4j.Range(Position(0, 0), Position(0, 8))
        val actions = server.codeAction(
            org.eclipse.lsp4j.CodeActionParams(
                TextDocumentIdentifier(uri), range, org.eclipse.lsp4j.CodeActionContext(emptyList())
            )
        ).get()
        val fix = actions.single().right
        assertEquals("Replace 'policies' with 'rules'", fix.title)
        assertEquals("quickfix", fix.kind)
        val edit = fix.edit.changes.getValue(uri).single()
        assertEquals("rules", edit.newText)
        assertEquals(org.eclipse.lsp4j.Range(Position(0, 0), Position(0, 8)), edit.range)
        assertEquals(org.eclipse.lsp4j.DiagnosticSeverity.Warning, fix.diagnostics.single().severity)
    }

    @Test
    fun codeActionsHonourTheRequestedKindsAndCompletionCarriesItsEdit() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        server.initialize(InitializeParams()).get()
        val uri = "file:///workspace/rules-kinds.zdl"
        val text = listOf(
            "policies { stock-first \"Stock\" }",
            "entity Order { name String }",
            "aggregate OrderAggregate(Order) {",
            "}",
            "service OrderService for (OrderAggregate) {",
            "    @rules(\"stock-fi\")",
            "    placeOrder(Order) Order",
            "}",
        ).joinToString("\n")
        server.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "zdl", 1, text)))

        val item = server.completion(
            org.eclipse.lsp4j.CompletionParams(TextDocumentIdentifier(uri), Position(5, 20))
        ).get().left.single()
        val edit = item.textEdit.left
        assertEquals("\"stock-first\"", edit.newText)
        assertEquals(org.eclipse.lsp4j.Range(Position(5, 11), Position(5, 21)), edit.range)

        fun actions(only: List<String>?): Int {
            val context = org.eclipse.lsp4j.CodeActionContext(emptyList()).also { it.only = only }
            return server.codeAction(
                org.eclipse.lsp4j.CodeActionParams(TextDocumentIdentifier(uri), org.eclipse.lsp4j.Range(Position(0, 0), Position(0, 8)), context)
            ).get().size
        }
        assertEquals(1, actions(null))
        assertEquals(1, actions(listOf("quickfix")))
        assertEquals(1, actions(listOf("refactor", "quickfix")))
        assertEquals(0, actions(listOf("refactor")))
        assertEquals(0, actions(listOf("quickfix.sub")))
    }

    @Test
    fun hierarchyCustomRequestReturnsDocumentTree() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        server.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(
                    "file:///workspace/complete.zdl",
                    "zdl",
                    1,
                    readTestResource("complete.zdl")
                )
            )
        )

        val hierarchy = server.hierarchy(HierarchyRequest("file:///workspace/complete.zdl")).get()

        assertTrue(hierarchy.isNotEmpty())
        assertTrue(hierarchy.any { it.id.contains("#entities.CustomerOrder") || it.children.any { child -> child.id.contains("#entities.CustomerOrder") } })
    }

    @Test
    fun documentSymbolReturnsHierarchyAsStandardLspSymbols() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        server.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(
                    "file:///workspace/complete.zdl",
                    "zdl",
                    1,
                    readTestResource("complete.zdl")
                )
            )
        )

        val symbols = server.documentSymbol(
            DocumentSymbolParams(TextDocumentIdentifier("file:///workspace/complete.zdl"))
        ).get()

        assertTrue(symbols.isNotEmpty())
        val roots = symbols.mapNotNull { it.right }
        assertTrue(roots.any { root ->
            root.name == "CustomerOrder" || root.children.orEmpty().any { child -> child.name == "CustomerOrder" }
        })
    }

    @Test
    fun referencesReturnsReverseReferencesForIndexedTargets() {
        val targetUri = "file:///workspace/target.zdl"
        val sourceUri = "file:///workspace/source.zdl"
        val core = ZenwaveLanguageServer(
            modules = listOf(FakeReferenceModule(targetUri, sourceUri)),
            sessionStore = InMemoryDocumentSessionStore(),
            crossReferenceIndex = InMemoryCrossReferenceIndex()
        )
        val server = ZenwaveLspServer(core)

        server.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(targetUri, "fake", 1, "target")
            )
        )
        server.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(sourceUri, "fake", 1, "source")
            )
        )

        val refs = server.references(
            ReferenceParams(
                TextDocumentIdentifier(targetUri),
                Position(0, 0),
                ReferenceContext(false)
            )
        ).get()

        assertEquals(1, refs.size)
        assertEquals(sourceUri, refs.single().uri)
    }

    @Test
    fun formattingReturnsWholeDocumentEditForZdl() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        server.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(
                    "file:///workspace/format-me.zdl",
                    "zdl",
                    1,
                    "entity   Customer {\nfirstName   String   required\n}\n"
                )
            )
        )

        val edits = server.formatting(
            DocumentFormattingParams(
                TextDocumentIdentifier("file:///workspace/format-me.zdl"),
                FormattingOptions(4, true)
            )
        ).get()

        assertEquals(1, edits.size)
        assertEquals("entity Customer {\n    firstName String required\n}\n", edits.single().newText)
        assertEquals(0, edits.single().range.start.line)
        assertEquals(0, edits.single().range.start.character)
        assertEquals(3, edits.single().range.end.line)
        assertEquals(0, edits.single().range.end.character)
    }

    @Test
    fun formattingReturnsEmptyEditsWhenLanguageDoesNotSupportFormatting() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        server.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(
                    "file:///workspace/schema.avsc",
                    "avro",
                    1,
                    "{ \"type\": \"record\", \"name\": \"Sample\", \"fields\": [] }\n"
                )
            )
        )

        val edits = server.formatting(
            DocumentFormattingParams(
                TextDocumentIdentifier("file:///workspace/schema.avsc"),
                FormattingOptions(4, true)
            )
        ).get()

        assertTrue(edits.isEmpty())
    }

    @Test
    fun organizeZflServicesReturnsWholeDocumentRewrite() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        server.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(
                    "file:///workspace/organize-me.zfl",
                    "zfl",
                    1,
                    """
                    flow CheckoutFlow {
                        when CheckoutStarted do createOrder {
                            service Orders / OrdersService / Order
                            emits OrderCreated
                        }
                    }
                    """.trimIndent()
                )
            )
        )

        val organized = server.organizeZflServices(
            OrganizeZflServicesRequest("file:///workspace/organize-me.zfl")
        ).get()

        assertEquals(
            """
            systems {
                Orders {
                    service OrdersService for (Order) {
                        commands: createOrder
                    }
                }
            }

            flow CheckoutFlow {
                when CheckoutStarted do createOrder {
                    service Orders / OrdersService / Order
                    emits OrderCreated
                }
            }
            """.trimIndent() + "\n",
            organized
        )
    }

    @Test
    fun organizeZflServicesReturnsNullWhenDiagnosticsContainErrors() {
        val server = ZenwaveLspServer(defaultCoreLanguageServer())
        server.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(
                    "file:///workspace/bad-organize.zfl",
                    "zfl",
                    1,
                    """
                    flow CheckoutFlow {
                        when CheckoutStarted do createOrder {
                            service Orders..Order
                            emits OrderCreated
                        }
                    }
                    """.trimIndent()
                )
            )
        )

        val organized = server.organizeZflServices(
            OrganizeZflServicesRequest("file:///workspace/bad-organize.zfl")
        ).get()

        assertNull(organized)
    }

    /** FX-R14: however many flows are open, their checks do not take the threads the requests need. */
    @Test
    fun aRequestIsAnsweredWhileTheChecksOfManyOpenFlowsRun() {
        val finish = CountDownLatch(1)
        val zfl = ZflLanguageModule()
        val blocked = object : LanguageModule by zfl {
            override fun linkDiagnostics(snapshot: DocumentSnapshot, parsedArtifact: Any?, related: RelatedDocuments): List<Diagnostic> {
                finish.await()
                return emptyList()
            }
        }
        val server = ZenwaveLspServer(ZenwaveLanguageServer(listOf(blocked), InMemoryDocumentSessionStore(), InMemoryCrossReferenceIndex()))
        val flows = (0..ForkJoinPool.commonPool().parallelism).map { "file:///workspace/order$it.zfl" }
        try {
            flows.forEach { server.didOpen(DidOpenTextDocumentParams(TextDocumentItem(it, "zfl", 1, "flow F {\n    when A do b { emits C }\n}\n"))) }

            val range = org.eclipse.lsp4j.Range(Position(0, 0), Position(9, 0))
            assertNotNull(server.inlayHint(InlayHintParams(TextDocumentIdentifier(flows.last()), range)).get(10, TimeUnit.SECONDS))
        } finally {
            finish.countDown()
        }
    }

    private fun readTestResource(name: String): String =
        File("../lsp-core/src/commonTest/resources/$name").readText()
}

private class RecordingLanguageClient : LanguageClient {
    val publishedDiagnostics = mutableListOf<PublishDiagnosticsParams>()

    override fun telemetryEvent(`object`: Any?) {
    }

    override fun publishDiagnostics(diagnostics: PublishDiagnosticsParams) {
        publishedDiagnostics += diagnostics
    }

    override fun showMessage(messageParams: MessageParams) {
    }

    override fun showMessageRequest(requestParams: ShowMessageRequestParams): CompletableFuture<MessageActionItem> =
        CompletableFuture.completedFuture(null)

    override fun logMessage(message: MessageParams) {
    }
}

private class FakeReferenceModule(
    private val targetUri: String,
    private val sourceUri: String
) : LanguageModule {
    override val languageId: String = "fake"

    override val capabilities: LanguageCapabilities =
        LanguageCapabilities(
            languageId = languageId,
            extensions = listOf(".zdl"),
            supportsHover = true,
            supportsDefinition = false,
            supportsCompletion = false,
            supportsDiagnostics = false,
            supportsHierarchy = true,
            supportsReferences = true,
            supportsFormatting = false
        )

    override fun parse(snapshot: DocumentSnapshot): ParseResult =
        ParseResult(
            documentSymbol = DocumentSymbolRef(snapshot.ref.uri, "document"),
            model = snapshot.text,
            diagnostics = emptyList()
        )

    override fun diagnostics(snapshot: DocumentSnapshot): List<Diagnostic> =
        emptyList()

    override fun hover(snapshot: DocumentSnapshot, position: io.zenwave360.lsp.core.contracts.Position): HoverResult? =
        HoverResult(
            documentSymbol = DocumentSymbolRef(
                targetUri,
                "entity.Target",
                io.zenwave360.lsp.core.contracts.Range(
                    start = io.zenwave360.lsp.core.contracts.Position(0, 0),
                    end = io.zenwave360.lsp.core.contracts.Position(0, 6)
                ),
            ),
            markdown = "Target",
            range = io.zenwave360.lsp.core.contracts.Range(
                start = io.zenwave360.lsp.core.contracts.Position(0, 0),
                end = io.zenwave360.lsp.core.contracts.Position(0, 6)
            )
        )

    override fun definition(snapshot: DocumentSnapshot, position: io.zenwave360.lsp.core.contracts.Position): List<NavigationTarget> =
        emptyList()

    override fun hierarchy(snapshot: DocumentSnapshot): List<HierarchyNode> =
        listOf(
            HierarchyNode(
                id = "${snapshot.ref.uri}#entity",
                label = snapshot.ref.uri.substringAfterLast('/'),
                kind = "entity",
                language = languageId,
                source = SourceLocation(
                    uri = snapshot.ref.uri,
                    range = io.zenwave360.lsp.core.contracts.Range(
                        start = io.zenwave360.lsp.core.contracts.Position(0, 0),
                        end = io.zenwave360.lsp.core.contracts.Position(0, 6)
                    )
                ),
                children = emptyList()
            )
        )

    override fun format(snapshot: DocumentSnapshot): String? =
        null

    override fun crossReferenceContributions(snapshot: DocumentSnapshot): List<CrossReferenceContribution> =
        if (snapshot.ref.uri == sourceUri) {
            listOf(
                CrossReferenceContribution(
                    sourceUri = sourceUri,
                    sourceSemanticId = "$sourceUri#entity.Source",
                    sourceRange = io.zenwave360.lsp.core.contracts.Range(
                        start = io.zenwave360.lsp.core.contracts.Position(0, 0),
                        end = io.zenwave360.lsp.core.contracts.Position(0, 6)
                    ),
                    sourceLabel = "Source",
                    targetUri = targetUri,
                    targetSemanticId = "$targetUri#entity.Target",
                    targetRange = io.zenwave360.lsp.core.contracts.Range(
                        start = io.zenwave360.lsp.core.contracts.Position(0, 0),
                        end = io.zenwave360.lsp.core.contracts.Position(0, 6)
                    ),
                    targetLabel = "Target",
                    relationType = "references"
                )
            )
        } else {
            emptyList()
        }

    override fun canHandle(uri: String, text: String?): Boolean =
        uri.endsWith(".zdl")
}
