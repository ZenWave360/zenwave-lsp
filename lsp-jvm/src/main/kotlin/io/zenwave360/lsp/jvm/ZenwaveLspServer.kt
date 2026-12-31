package io.zenwave360.lsp.jvm

import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.DocumentSymbolRef
import io.zenwave360.lsp.core.architecture.ArchitectureRequestsJson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import io.zenwave360.lsp.core.index.IndexStatusJson
import io.zenwave360.lsp.core.platform.WatchedFileChange
import io.zenwave360.lsp.core.platform.WatchedFileChangeKind
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.resource.ResourceJson
import io.zenwave360.lsp.core.resource.ResourceRequestException
import io.zenwave360.lsp.core.resource.ZenwaveResourceSettings
import io.zenwave360.lsp.core.visualization.DocumentRequestException
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import io.zenwave360.lsp.core.visualization.VisualizationJson
import io.zenwave360.lsp.core.visualization.ZenwaveErrorCodes
import io.zenwave360.lsp.core.visualization.ZenwaveCustomRequests as CustomRequestMethods
import io.zenwave360.lsp.core.visualization.ZenwaveCustomNotifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.milliseconds
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionOptions
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.CompletionOptions
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DefinitionParams
import com.google.gson.JsonObject
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileSystemWatcher
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Registration
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.ServerInfo
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentSyncKind
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageClientAware
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The ZenWave custom requests. Their methods are advertised in `capabilities.experimental.customRequests` from
 * lsp-core's `ZenwaveCustomRequests.ALL`, the list lsp-js registers its handlers from; a test checks that the
 * annotations below and that list name the same methods.
 */
interface ZenwaveCustomRequests {
    /**
     * The conceptual hierarchy of a document, open or not; a document that is not open is read by the server.
     * A -32803 error with `data.kind` `documentNotFound` when it is neither open nor readable.
     */
    @JsonRequest("zenwave/hierarchy")
    fun hierarchy(request: HierarchyRequest): CompletableFuture<List<HierarchyNodeDto>>

    @JsonRequest("zenwave/forwardReferences")
    fun forwardReferences(request: SemanticReferenceRequest): CompletableFuture<List<io.zenwave360.lsp.core.contracts.NavigationTarget>>

    @JsonRequest("zenwave/reverseReferences")
    fun reverseReferences(request: SemanticReferenceRequest): CompletableFuture<List<io.zenwave360.lsp.core.contracts.NavigationTarget>>

    /** The rewritten ZFL document, or null. `mode` is `full` (default) or `additive`. */
    @JsonRequest("zenwave/organizeZflServices")
    fun organizeZflServices(request: OrganizeZflServicesRequest): CompletableFuture<String?>

    @JsonRequest("zenwave/conceptAt")
    fun conceptAt(request: ConceptAtRequest): CompletableFuture<JsonElement>

    @JsonRequest("zenwave/workspaceStatus")
    fun workspaceStatus(): CompletableFuture<JsonElement>

    /**
     * Whether the background reference index (NAV-R20) is still being built: `{state: "idle" | "indexing" | "ready",
     * files, candidates, partial}`. `partial` is true while some workspace files are beyond the cap of the first pass
     * and not indexed yet; those are indexed when opened or referenced.
     */
    @JsonRequest("zenwave/indexStatus")
    fun indexStatus(): CompletableFuture<JsonElement>

    /** `{flowGraph, serviceGraph, variants, savedPositions?, lanes?}`, or a -32803 error whose `data.kind` says why the document cannot answer. */
    @JsonRequest("zenwave/eventFlowViews")
    fun eventFlowViews(request: TextDocumentRequest): CompletableFuture<JsonElement>

    /**
     * The exploration of a flow of an open ZFL document (FX-R7): `{flow, view?, members, semantics, result, notes?, starts, findings?}`.
     * Params `{textDocument, flow?, semantics?, checks?}`: `flow` is required when the document has several, `semantics` maps
     * switch names to values and `checks` lists the checks to run (all when absent). A -32602 error for an unknown flow, switch,
     * value or check, and a -32803 error whose `data.kind` says why the document cannot answer.
     */
    @JsonRequest("zenwave/flowExploration")
    fun flowExploration(request: FlowExplorationRequest): CompletableFuture<JsonElement>

    /**
     * The explored state graph of one start of a flow (FX-R11): `{flow, start, semantics, complete, cut, checks, nodes, edges}`.
     * Params `{textDocument, flow?, start?, semantics?, checks?}`; `start` is required when the flow has several.
     * Errors as `zenwave/flowExploration`, and -32602 for an unknown or missing start.
     */
    @JsonRequest("zenwave/flowStateGraph")
    fun flowStateGraph(request: FlowStateGraphRequest): CompletableFuture<JsonElement>

    /**
     * A trace of one start as a Mermaid sequence diagram and as steps (FX-R12): `{mermaid, start, trace}`. Params
     * `{textDocument, flow?, start?, finding?: {check, line, subject?}, stateId?, semantics?, checks?}`; exactly one of `finding`
     * (its last step marked with the check) and `stateId` (the shortest trace to it, unmarked). -32602 for an unknown finding or state.
     */
    @JsonRequest("zenwave/flowTrace")
    fun flowTrace(request: FlowTraceRequest): CompletableFuture<JsonElement>

    /**
     * The walk of a flow over the lifecycles of its view (FV-R4, FV-R5) for the variant tree and the `end` line hints (FV-R8, FV-R9):
     * `{flow, variants: [{variantId, title, failing, findings, boundReached}], endLines: [{line, outcome, members}]}`. Params
     * `{textDocument, flow?}`; `flow` is required when the document has several. Errors as `zenwave/flowExploration`.
     */
    @JsonRequest("zenwave/flowWalk")
    fun flowWalk(request: FlowWalkRequest): CompletableFuture<JsonElement>

    /**
     * The dossier of a `*.dossier.json` file, which may not exist yet (spec:flows/dossier#dos-r24): `{selection, outline, document?,
     * sources: [{path, uri, kind}]}`. Params `{textDocument, selection?, action?: {check: {id, checked}} | {full: {id, full}} | {preset},
     * title?, date?, versions?, document?, candidates?}`. A -32602 error for malformed params, with the reason, and a -32803 one when
     * the text of the file, used without `selection`, cannot be read.
     */
    @JsonRequest("zenwave/dossier")
    fun dossier(params: JsonElement?): CompletableFuture<JsonElement>

    /**
     * The navigation map of the event models in the folder of one of them (spec:flows/navigation-map#nav-r13): `{graph, mermaid,
     * problems: [{file, message}]}`. Params `{textDocument, candidates?}`. A -32602 error for malformed params, and a -32803 one when the
     * document is not a file of an event model, or no event model is left in its folder.
     */
    @JsonRequest("zenwave/navigationMap")
    fun navigationMap(params: JsonElement?): CompletableFuture<JsonText>

    /**
     * The files that the `spec` block of a `docs/project.md` names (spec:flows/project-spec#ps-r7): `{hasSpec, title, summary, files,
     * missing, problems}`. Params `{textDocument, candidates?}`. A -32602 error for malformed params, and a -32803 one when the document
     * is not a `docs/project.md` or cannot be read.
     */
    @JsonRequest("zenwave/projectFiles")
    fun projectFiles(params: JsonElement?): CompletableFuture<JsonText>

    /**
     * The Spec Tour of a use case (spec:flows/spec-walkthrough#walk-r14): `{project, folder, tour, sources: [{path, uri}], context?}`. Params
     * `{textDocument, candidates?, context?}`, with the use case or a file of its tour. A -32602 error for malformed params, and a -32803
     * one when the document is neither.
     */
    @JsonRequest("zenwave/specTour")
    fun specTour(params: JsonElement?): CompletableFuture<JsonText>

    /** `{representations: [{id, title, format, content}], defaultRepresentationId}`, or a -32803 error. */
    @JsonRequest("zenwave/preview")
    fun preview(request: PreviewRequest): CompletableFuture<JsonElement>

    /**
     * The symbol at a position, `{uri, semanticId, range?}` or null, in the form `forwardReferences` and
     * `reverseReferences` take. A -32803 `documentNotFound` error when the document is not open.
     */
    @JsonRequest("zenwave/symbolAt")
    fun symbolAt(request: SymbolAtRequest): CompletableFuture<SymbolAtResult?>

    /** `{uri, type: "file", size, readonly, source: {kind, fileUri?}}`, or a -32803 `resourceNotDeclared` or `resourceUnresolved` error. */
    @JsonRequest("zenwave/statResource")
    fun statResource(request: ResourceRequest): CompletableFuture<JsonElement>

    /** `{uri, encoding, content}`, or a -32803 `resourceNotDeclared` or `resourceUnresolved` error. */
    @JsonRequest("zenwave/readResource")
    fun readResource(request: ResourceRequest): CompletableFuture<JsonElement>

    /**
     * Replaces the plugin catalogue `.zw` previews use (MP-R16). Params `{catalogue: <catalogue JSON object>}`; one that is
     * not a catalogue is ignored and logged, and the previous one stays.
     */
    @JsonNotification("zenwave/pluginCatalogue")
    fun pluginCatalogue(params: PluginCatalogueParams)
}

/** The files the reference index follows on disk; the server drops what its own rules skip (dot-directories, node_modules, ...). */
/** How long a ZFL or an event model waits after an edit before its links are checked again, so a burst of edits is checked once. */
private const val LINK_DEBOUNCE_MS = 250L

/** Half of the processors, so that the checks of many open flows leave the others to the requests. The threads end when idle. */
private fun linkCheckThreads(): ExecutorService {
    val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    return ThreadPoolExecutor(threads, threads, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { work ->
        Thread(work, "zenwave-link-checks").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
}

private const val WATCHED_FILES = "**/*.{zdl,zfl,zw,avsc,yml,yaml,json,md,mmd,mermaid}"

class ZenwaveLspServer(
    private val server: ZenwaveLanguageServer
) : LanguageServer, TextDocumentService, WorkspaceService, LanguageClientAware, ZenwaveCustomRequests {

    private val documentTexts = ConcurrentHashMap<String, String>()

    /**
     * Where the links are checked. Not on the common pool, which answers the requests: the checks of many open flows would hold
     * its threads.
     */
    private val linkChecks = CoroutineScope(SupervisorJob() + linkCheckThreads().asCoroutineDispatcher())
    private val gson = com.google.gson.Gson()
    private var client: LanguageClient? = null
    private var shutdownRequested = false
    private var watchesFilesDynamically = false
    private var pendingCredentialRequests: ZenwaveLanguageClient? = null
    internal var initializationOptions: ZenwaveInitializationOptions? = null
        private set

    override fun connect(client: LanguageClient) {
        this.client = client
        pendingCredentialRequests = (client as? ZenwaveLanguageClient)
        server.log = { message -> client.logMessage(MessageParams(MessageType.Warning, message)) }
    }

    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> =
        CompletableFuture.supplyAsync {
            initializationOptions = parseZenwaveInitializationOptions(params.initializationOptions)
            // AR-R7: asked only when the client opted in, and only over a connection that can carry the request.
            if (initializationOptions?.credentialRequest == true) {
                pendingCredentialRequests?.let { server.credentials.delegate = ClientCredentialProvider(it) }
            }
            initializationOptions?.let { options ->
                server.applyResourceSettings(
                    ZenwaveResourceSettings(
                        remoteManifestName = options.remoteManifestName,
                        allowedDomains = options.allowedDomains,
                        manifestSource = options.manifestSource,
                        manifestSourceFallback = options.manifestSourceFallback,
                    )
                )
                options.remoteManifestNameWarning?.let { warning ->
                    client?.logMessage(MessageParams(MessageType.Warning, warning))
                }
            }
            watchesFilesDynamically = params.capabilities?.workspace?.didChangeWatchedFiles?.dynamicRegistration == true
            pluginCatalogueFrom(params.initializationOptions)?.let(::replacePluginCatalogue)
            initializationOptions?.projectManifestUri?.let { manifestUri ->
                val revision = server.expectProjectManifest(manifestUri)
                runBlocking { server.openWorkspace(manifestUri, revision) }
            }
            // Not awaited: the first pass of the reference index runs behind the requests that follow (NAV-R20).
            server.startBackgroundIndex(workspaceFolderUris(params))
            InitializeResult(buildCapabilities()).apply {
                serverInfo = ServerInfo("zenwave-lsp", "0.1.0-SNAPSHOT")
            }
        }

    /** The workspace folders the client sent, or its root when it sent none. */
    private fun workspaceFolderUris(params: InitializeParams): List<String> =
        params.workspaceFolders?.mapNotNull { it.uri }?.takeIf { it.isNotEmpty() }
            ?: listOfNotNull(params.rootUri)

    /** NAV-R20: asks the client to tell the server about files created, changed or deleted on disk, when it can. */
    override fun initialized(params: InitializedParams) {
        if (!watchesFilesDynamically) return
        val watchers = listOf(FileSystemWatcher(Either.forLeft(WATCHED_FILES)))
        val registration = Registration("zenwave-watched-files", "workspace/didChangeWatchedFiles", DidChangeWatchedFilesRegistrationOptions(watchers))
        client?.registerCapability(RegistrationParams(listOf(registration)))?.thenRun { server.watchesFiles = true }
    }

    override fun pluginCatalogue(params: PluginCatalogueParams) {
        replacePluginCatalogue(params.catalogue)
    }

    /** Uses [catalogue] for the next `.zw` previews. Anything that is not a catalogue is logged and ignored. */
    private fun replacePluginCatalogue(catalogue: JsonElement?) {
        try {
            if (catalogue == null || !catalogue.isJsonObject) {
                throw IllegalArgumentException("The plugin catalogue must be a JSON object")
            }
            server.replacePluginCatalogue(catalogue.toString())
        } catch (e: IllegalArgumentException) {
            client?.logMessage(MessageParams(MessageType.Warning, "Ignored the plugin catalogue sent by the client: ${e.message}"))
        }
    }

    /** `initializationOptions.pluginCatalogue`, as JSON, when the client sent one. */
    private fun pluginCatalogueFrom(initializationOptions: Any?): JsonElement? {
        val options = when (initializationOptions) {
            is JsonElement -> initializationOptions
            null -> return null
            else -> gson.toJsonTree(initializationOptions)
        }
        return options.takeIf { it.isJsonObject }?.asJsonObject?.get("pluginCatalogue")?.takeIf { !it.isJsonNull }
    }

    override fun shutdown(): CompletableFuture<Any> {
        shutdownRequested = true
        return CompletableFuture.completedFuture(Any())
    }

    override fun exit() {
        if (!shutdownRequested) {
            throw IllegalStateException("exit called before shutdown")
        }
    }

    override fun getTextDocumentService(): TextDocumentService = this

    override fun getWorkspaceService(): WorkspaceService = this

    override fun didOpen(params: DidOpenTextDocumentParams) {
        val document = params.textDocument
        val snapshot = DocumentSnapshot(
            ref = DocumentRef(
                uri = document.uri,
                languageId = document.languageId ?: "",
                version = document.version
            ),
            text = document.text
        )
        documentTexts[document.uri] = document.text
        server.open(snapshot)
        logProcessingFailure(document.uri)
        publishDiagnosticsIfHandled(snapshot)
        publishImportDiagnostics(document.uri)
        publishLinkDiagnostics(document.uri)
        publishLinkedDiagnostics(document.uri)
    }

    override fun didChange(params: DidChangeTextDocumentParams) {
        val document = params.textDocument
        val current = documentTexts[document.uri] ?: return
        val nextText = applyContentChanges(current, params.contentChanges)
        documentTexts[document.uri] = nextText
        server.change(document.uri, nextText, document.version)
        val snapshot = DocumentSnapshot(
            ref = DocumentRef(
                uri = document.uri,
                languageId = "",
                version = document.version
            ),
            text = nextText
        )
        logProcessingFailure(document.uri)
        publishDiagnosticsIfHandled(snapshot)
        publishImportDiagnostics(document.uri)
        publishLinkDiagnostics(document.uri, LINK_DEBOUNCE_MS)
        publishLinkedDiagnostics(document.uri)
    }

    override fun didClose(params: DidCloseTextDocumentParams) {
        val uri = params.textDocument.uri
        documentTexts.remove(uri)
        server.close(uri)
        // A document an open `zenwave:` document still imports keeps the diagnostics found for it.
        client?.publishDiagnostics(DtoMapper.toPublishDiagnostics(uri, server.importedDiagnosticsFor(uri) ?: emptyList()))
        server.releaseImports(uri).forEach { client?.publishDiagnostics(DtoMapper.toPublishDiagnostics(it, emptyList())) }
        publishLinkedDiagnostics(uri)
    }

    override fun didSave(params: DidSaveTextDocumentParams) {
    }

    override fun hover(params: HoverParams): CompletableFuture<Hover?> {
        val hover = server.hover(
            params.textDocument.uri,
            DtoMapper.toPosition(params.position)
        ) ?: return CompletableFuture.completedFuture(null)

        return CompletableFuture.completedFuture(
            Hover(
                DtoMapper.toHoverContent(hover.markdown),
                DtoMapper.toLspRange(hover.range)
            )
        )
    }

    override fun completion(params: CompletionParams): CompletableFuture<Either<List<CompletionItem>, CompletionList>> =
        CompletableFuture.completedFuture(
            Either.forLeft(
                server.completion(params.textDocument.uri, DtoMapper.toPosition(params.position)).map(DtoMapper::toCompletionItem)
            )
        )

    override fun codeAction(params: CodeActionParams): CompletableFuture<List<Either<org.eclipse.lsp4j.Command, org.eclipse.lsp4j.CodeAction>>> =
        CompletableFuture.completedFuture(
            server.codeActions(params.textDocument.uri, DtoMapper.fromLspRange(params.range))
                .filter { DtoMapper.kindRequested(it.kind, params.context?.only) }
                .map { Either.forRight<org.eclipse.lsp4j.Command, org.eclipse.lsp4j.CodeAction>(DtoMapper.toCodeAction(it)) }
        )

    override fun inlayHint(params: org.eclipse.lsp4j.InlayHintParams): CompletableFuture<List<org.eclipse.lsp4j.InlayHint>> =
        CompletableFuture.supplyAsync {
            runBlocking { server.inlayHints(params.textDocument.uri, params.range?.let { DtoMapper.fromLspRange(it) }) }.map { hint ->
                org.eclipse.lsp4j.InlayHint(org.eclipse.lsp4j.Position(hint.position.line, hint.position.character), Either.forLeft(hint.label)).apply {
                    hint.tooltip?.let { tooltip = Either.forLeft(it) }
                    paddingLeft = hint.paddingLeft
                }
            }
        }

    override fun definition(params: DefinitionParams): CompletableFuture<Either<List<org.eclipse.lsp4j.Location>, List<org.eclipse.lsp4j.LocationLink>>> {
        val locations = runBlocking {
            server.definitionReading(params.textDocument.uri, DtoMapper.toPosition(params.position))
        }.mapNotNull(DtoMapper::toLocation)
        return CompletableFuture.completedFuture(Either.forLeft(locations))
    }

    override fun references(params: ReferenceParams): CompletableFuture<List<org.eclipse.lsp4j.Location>> {
        val uri = params.textDocument.uri
        val position = DtoMapper.toPosition(params.position)
        val documentSymbol = server.hover(uri, position)?.documentSymbol
            ?: return CompletableFuture.completedFuture(emptyList())
        val refs = server.reverseReferences(
            documentSymbol.uri,
            "${documentSymbol.uri}#${documentSymbol.semanticPath}",
        )
        return CompletableFuture.completedFuture(refs.mapNotNull(DtoMapper::toLocation))
    }

    override fun documentSymbol(params: DocumentSymbolParams): CompletableFuture<List<Either<org.eclipse.lsp4j.SymbolInformation, org.eclipse.lsp4j.DocumentSymbol>>> =
        CompletableFuture.completedFuture(
            server.hierarchy(params.textDocument.uri)
                .map { Either.forRight(DtoMapper.toDocumentSymbol(it)) }
        )

    override fun formatting(params: DocumentFormattingParams): CompletableFuture<List<TextEdit>> {
        val uri = params.textDocument.uri
        val current = documentTexts[uri] ?: return CompletableFuture.completedFuture(emptyList())
        val formatted = server.format(uri) ?: return CompletableFuture.completedFuture(emptyList())
        if (formatted == current) {
            return CompletableFuture.completedFuture(emptyList())
        }
        return CompletableFuture.completedFuture(
            listOf(DtoMapper.toFullDocumentEdit(current, formatted))
        )
    }

    override fun hierarchy(request: HierarchyRequest): CompletableFuture<List<HierarchyNodeDto>> =
        answer {
            @Suppress("SENSELESS_COMPARISON") // Gson leaves an absent uri null
            val uri = request.uri.takeIf { it != null } ?: throw InvalidRequestParamsException("uri is required")
            runBlocking { server.conceptualHierarchy(uri) }.map { it.toDto() }
        }

    override fun symbolAt(request: SymbolAtRequest): CompletableFuture<SymbolAtResult?> =
        answer {
            val uri = requireTextDocumentUri(request.textDocument)
            val position = request.position ?: throw InvalidRequestParamsException("position is required")
            server.symbolAt(uri, DtoMapper.toPosition(position))?.let { SymbolAtResult(it.uri, it.semanticId, it.range) }
        }

    override fun statResource(request: ResourceRequest): CompletableFuture<JsonElement> =
        answer {
            val uri = requireResourceUri(request)
            JsonParser.parseString(ResourceJson.stat(runBlocking { server.statResource(uri) }))
        }

    override fun readResource(request: ResourceRequest): CompletableFuture<JsonElement> =
        answer {
            val uri = requireResourceUri(request)
            JsonParser.parseString(ResourceJson.content(runBlocking { server.readResource(uri) }))
        }

    /** The uri must be a JSON string: Gson would otherwise coerce a number to "3". */
    private fun requireResourceUri(request: ResourceRequest?): String {
        val uri = request?.uri
        if (uri == null || !uri.isJsonPrimitive || !uri.asJsonPrimitive.isString) {
            throw InvalidRequestParamsException("uri is required")
        }
        return uri.asString
    }

    override fun forwardReferences(request: SemanticReferenceRequest): CompletableFuture<List<io.zenwave360.lsp.core.contracts.NavigationTarget>> =
        CompletableFuture.completedFuture(
            server.forwardReferences(request.uri, request.semanticId)
        )

    override fun reverseReferences(request: SemanticReferenceRequest): CompletableFuture<List<io.zenwave360.lsp.core.contracts.NavigationTarget>> =
        CompletableFuture.completedFuture(
            server.reverseReferences(request.uri, request.semanticId)
        )

    override fun organizeZflServices(request: OrganizeZflServicesRequest): CompletableFuture<String?> =
        answer {
            server.organizeZflServices(request.uri, modeOrNull(request.mode))
        }

    override fun conceptAt(request: ConceptAtRequest): CompletableFuture<JsonElement> =
        CompletableFuture.supplyAsync {
            runBlocking {
                val position = request.position?.let { DtoMapper.toPosition(it) }
                JsonParser.parseString(ArchitectureRequestsJson.conceptAt(server.conceptAt(request.uri, request.semanticPath, position)))
            }
        }

    override fun workspaceStatus(): CompletableFuture<JsonElement> =
        CompletableFuture.completedFuture(JsonParser.parseString(ArchitectureRequestsJson.workspaceStatus(server.workspaceStatus())))

    override fun eventFlowViews(request: TextDocumentRequest): CompletableFuture<JsonElement> =
        answer {
            val uri = requireTextDocumentUri(request.textDocument)
            val views = runBlocking { server.eventFlowViews(uri, variantOrNull(request.variant), positionsOrNull(request.positions), lanesOrNull(request.lanes)) }
            JsonParser.parseString(VisualizationJson.eventFlowViews(views))
        }

    override fun flowExploration(request: FlowExplorationRequest): CompletableFuture<JsonElement> =
        answer {
            val uri = requireTextDocumentUri(request.textDocument)
            val flow = flowNameOrNull(request.flow)
            val semantics = semanticsOrNull(request.semantics)
            val checks = checksOrNull(request.checks)
            JsonParser.parseString(runBlocking { server.flowExploration(uri, flow, semantics, checks) })
        }

    override fun flowStateGraph(request: FlowStateGraphRequest): CompletableFuture<JsonElement> =
        answer {
            val uri = requireTextDocumentUri(request.textDocument)
            val flow = flowNameOrNull(request.flow)
            val start = startNameOrNull(request.start)
            val semantics = semanticsOrNull(request.semantics)
            val checks = checksOrNull(request.checks)
            JsonParser.parseString(runBlocking { server.flowStateGraph(uri, flow, start, semantics, checks) })
        }

    override fun flowTrace(request: FlowTraceRequest): CompletableFuture<JsonElement> =
        answer {
            val uri = requireTextDocumentUri(request.textDocument)
            val flow = flowNameOrNull(request.flow)
            val start = startNameOrNull(request.start)
            val finding = findingOrNull(request.finding)
            val stateId = stateIdOrNull(request.stateId)
            val semantics = semanticsOrNull(request.semantics)
            val checks = checksOrNull(request.checks)
            JsonParser.parseString(runBlocking { server.flowTrace(uri, flow, start, finding, stateId, semantics, checks) })
        }

    override fun flowWalk(request: FlowWalkRequest): CompletableFuture<JsonElement> =
        answer {
            val uri = requireTextDocumentUri(request.textDocument)
            val flow = flowNameOrNull(request.flow)
            JsonParser.parseString(runBlocking { server.flowWalk(uri, flow) })
        }

    override fun dossier(params: JsonElement?): CompletableFuture<JsonElement> =
        answer { JsonParser.parseString(runBlocking { server.dossier(params.toString()) }) }

    override fun specTour(params: JsonElement?): CompletableFuture<JsonText> =
        answer { JsonText(runBlocking { server.specTour(params.toString()) }) }

    override fun navigationMap(params: JsonElement?): CompletableFuture<JsonText> =
        answer { JsonText(runBlocking { server.navigationMap(params.toString()) }) }

    override fun projectFiles(params: JsonElement?): CompletableFuture<JsonText> =
        answer { JsonText(runBlocking { server.projectFiles(params.toString()) }) }

    override fun preview(request: PreviewRequest): CompletableFuture<JsonElement> =
        answer {
            val uri = requireTextDocumentUri(request.textDocument)
            JsonParser.parseString(VisualizationJson.preview(server.preview(uri, request.sequenceRenderMode, modeOrNull(request.mode), sequenceTreeOrFalse(request.sequenceTree), representationIdOrNull(request.representationId))))
        }

    /**
     * Runs a visualisation request off the message-reading thread (layout can take a while) and turns the
     * lsp-core failures into JSON-RPC errors carrying their code and `data`.
     */
    private fun <T> answer(block: () -> T): CompletableFuture<T> =
        CompletableFuture.supplyAsync {
            try {
                block()
            } catch (failure: DocumentRequestException) {
                throw ResponseErrorException(
                    ResponseError(
                        ZenwaveErrorCodes.REQUEST_FAILED,
                        failure.message ?: failure.kind.wireName,
                        JsonParser.parseString(VisualizationJson.failureData(failure))
                    )
                )
            } catch (failure: ResourceRequestException) {
                throw ResponseErrorException(
                    ResponseError(
                        ZenwaveErrorCodes.REQUEST_FAILED,
                        failure.message ?: failure.kind.wireName,
                        JsonParser.parseString(ResourceJson.failureData(failure))
                    )
                )
            } catch (invalid: InvalidRequestParamsException) {
                throw ResponseErrorException(
                    ResponseError(ZenwaveErrorCodes.INVALID_PARAMS, invalid.message ?: "invalid params", null)
                )
            }
        }

    private fun requireTextDocumentUri(textDocument: TextDocumentIdentifier?): String =
        textDocument?.uri ?: throw InvalidRequestParamsException("textDocument.uri is required")

    /** A settings change that carries a new `zenwave.projectManifestUri` switches to it; anything else is ignored. */
    override fun didChangeConfiguration(params: DidChangeConfigurationParams) {
        val settings = params.settings as? JsonObject ?: return
        val wanted = settings.getAsJsonObject("zenwave")?.get("projectManifestUri")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        server.manifestSwitchedBy(wanted)?.let(::reloadWorkspace)
    }

    /** Builds the architecture again, then publishes the diagnostics of the open documents again. */
    private fun reloadWorkspace(manifestUri: String) {
        val revision = server.expectProjectManifest(manifestUri)
        // One reload at a time, in the order asked. A reload that a newer one overtook is dropped by the revision.
        synchronized(reloadLock) {
            reloadChain = reloadChain.thenRunAsync {
                try {
                    runBlocking { server.reloadWorkspace(manifestUri, revision) }.forEach {
                        publishDiagnosticsIfHandled(it)
                        // FX-R9: a `zenwave:` link may reach another ZDL now, or none
                        publishLinkDiagnostics(it.ref.uri)
                    }
                } catch (failure: Exception) {
                    client?.logMessage(MessageParams(MessageType.Warning, "Could not reload the workspace manifest: ${failure.message}"))
                }
            }
        }
    }

    private val reloadLock = Any()
    private var reloadChain: CompletableFuture<Void?> = CompletableFuture.completedFuture(null)

    override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {
        val changes = params.changes.map { change ->
            WatchedFileChange(
                change.uri,
                when (change.type) {
                    FileChangeType.Created -> WatchedFileChangeKind.CREATED
                    FileChangeType.Deleted -> WatchedFileChangeKind.DELETED
                    else -> WatchedFileChangeKind.CHANGED
                },
            )
        }
        server.manifestTouchedBy(changes)?.let(::reloadWorkspace)
        val linking = server.workspaceFilesChanged(changes)
        // FV-R2: a ZDL changed on disk is read again by the open flows that link it
        linking.forEach { publishLinkDiagnostics(it, LINK_DEBOUNCE_MS) }
    }

    override fun indexStatus(): CompletableFuture<JsonElement> =
        CompletableFuture.completedFuture(JsonParser.parseString(IndexStatusJson.status(server.indexStatus())))

    fun diagnostics(uri: String): List<org.eclipse.lsp4j.Diagnostic> =
        DtoMapper.toPublishDiagnostics(uri, server.diagnostics(uri)).diagnostics

    private fun buildCapabilities(): ServerCapabilities {
        val moduleCapabilities = server.capabilities()
        return ServerCapabilities().apply {
            setTextDocumentSync(TextDocumentSyncKind.Incremental)
            setHoverProvider(moduleCapabilities.any { it.supportsHover })
            if (moduleCapabilities.any { it.supportsCompletion }) {
                completionProvider = CompletionOptions(false, listOf("(", ",", "\"", " "))
            }
            if (moduleCapabilities.any { it.supportsCodeActions }) {
                codeActionProvider = Either.forRight(CodeActionOptions(listOf(CodeActionKind.QuickFix)))
            }
            if (moduleCapabilities.any { it.languageId == "zfl" }) {
                inlayHintProvider = Either.forLeft(true)
            }
            setDefinitionProvider(moduleCapabilities.any { it.supportsDefinition })
            setReferencesProvider(moduleCapabilities.any { it.supportsReferences })
            setDocumentSymbolProvider(moduleCapabilities.any { it.supportsHierarchy })
            documentFormattingProvider = Either.forLeft(moduleCapabilities.any { it.supportsFormatting })
            experimental = mapOf(
                "moduleSelectors" to moduleCapabilities.map {
                    ModuleSelector(
                        languageId = it.languageId,
                        extensions = it.extensions
                    )
                },
                "customRequests" to CustomRequestMethods.ALL,
                "customNotifications" to ZenwaveCustomNotifications.ALL,
                "previewModes" to true,
                "organizeModes" to true,
                "flowVariants" to true,
                "savedPositions" to true,
                "flowLanes" to listOf("none", "systems", "services"),
            )
        }
    }

    /**
     * AR-R9: the server reads what a `zenwave:` document imports itself, then publishes the document's diagnostics with
     * the import problems, and the imported documents' own. Off the message thread; a failure is logged.
     */
    private fun publishImportDiagnostics(uri: String) {
        if (!uri.startsWith("zenwave:")) return
        CompletableFuture.runAsync {
            try {
                // Published only while this is the latest reading of the document; a superseded one publishes nothing.
                runBlocking {
                    server.publishImportDiagnostics(uri) { result ->
                        result.documents.forEach { (documentUri, diagnostics) ->
                            client?.publishDiagnostics(
                                org.eclipse.lsp4j.PublishDiagnosticsParams(documentUri, DtoMapper.toPublishDiagnostics(documentUri, diagnostics).diagnostics)
                            )
                        }
                        result.cleared.forEach {
                            client?.publishDiagnostics(org.eclipse.lsp4j.PublishDiagnosticsParams(it, emptyList()))
                        }
                    }
                }
            } catch (failure: Exception) {
                client?.logMessage(MessageParams(MessageType.Warning, "Could not read the imports of $uri: ${failure.message}"))
            }
        }
    }

    /**
     * NAV-R7: a link to a document that cannot be reached (a ZFL `@zdl`) gets a diagnostic once the server has tried to read it,
     * and FV-R1, FX-R9: what the reachable ZDLs say about the flows; EM-R12: the findings of an event model, and NAV-R17: what the event models say of a ZDL. With a [debounceMs],
     * the check runs after it and only when nothing superseded it meanwhile, so a burst of edits is checked once per document.
     */
    private fun publishLinkDiagnostics(uri: String, debounceMs: Long = 0) {
        if (!server.hasLinkCheck(uri)) return
        // Numbered now, not when it runs: a later check of the same document, from its own edit or from a ZDL's, supersedes this one.
        val check = server.beginLinkCheck(uri)
        linkChecks.launch {
            try {
                server.publishDiagnosticsWithLinks(uri, check, debounceMs.milliseconds) { client?.publishDiagnostics(DtoMapper.toPublishDiagnostics(uri, it)) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                client?.logMessage(MessageParams(MessageType.Warning, "Could not check the links of $uri: ${failure.message}"))
            }
        }
    }

    /** FV-R2, EM-R12: the open ZFLs that link [uri], and the open event models, are checked again when it opens, changes or closes. */
    private fun publishLinkedDiagnostics(uri: String) {
        server.openDocumentsLinking(uri).forEach { publishLinkDiagnostics(it, LINK_DEBOUNCE_MS) }
    }

    private fun publishDiagnosticsIfHandled(snapshot: DocumentSnapshot) {
        val diagnostics = server.diagnosticsAtOnce(snapshot.ref.uri) ?: return
        client?.publishDiagnostics(DtoMapper.toPublishDiagnostics(snapshot.ref.uri, diagnostics))
    }

    private fun logProcessingFailure(uri: String) {
        val failure = server.processingFailure(uri) ?: return
        client?.logMessage(MessageParams(MessageType.Warning, "Could not process $uri: $failure"))
    }

    private fun applyContentChanges(current: String, changes: List<TextDocumentContentChangeEvent>): String =
        changes.fold(current) { text, change ->
            applyContentChange(text, change)
        }

    private fun applyContentChange(current: String, change: TextDocumentContentChangeEvent): String {
        val range = change.range ?: return change.text
        val startOffset = offsetAt(current, range.start)
        val endOffset = offsetAt(current, range.end)
        return buildString(current.length - (endOffset - startOffset) + change.text.length) {
            append(current, 0, startOffset)
            append(change.text)
            append(current, endOffset, current.length)
        }
    }

    private fun offsetAt(text: String, position: Position): Int {
        var line = 0
        var index = 0
        while (line < position.line && index < text.length) {
            if (text[index] == '\n') {
                line += 1
            }
            index += 1
        }
        return (index + position.character).coerceAtMost(text.length)
    }
}
